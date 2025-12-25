package superscalar.backend

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.frontend._
import superscalar.backend.BackendBundles._
import superscalar.backend.decode._
import superscalar.backend.rename._
import superscalar.backend.dispatch._
import superscalar.backend.issue._
import superscalar.backend.regfile._
import superscalar.backend.datapath._
import superscalar.backend.exu._
import superscalar.backend.rob._
import superscalar.backend.csr._
import superscalar.{FTQtoBackendIO, BackendtoFrontendIO}

/**
 * Backend - 后端顶层模块
 * 
 * 整合所有后端子模块，实现完整的乱序执行流水线：
 * Frontend → Decode → Rename → Dispatch → Issue → RegRead → Execute → WriteBack → ROB → Commit
 * 
 * 主要功能：
 * 1. 指令译码 (Decode)
 * 2. 寄存器重命名 (Rename)
 * 3. 指令分发 (Dispatch)
 * 4. 发射调度 (Issue Queues)
 * 5. 寄存器读取和数据前递 (DataPath)
 * 6. 指令执行 (Execution Units)
 * 7. 结果写回 (WriteBack)
 * 8. 顺序提交 (ROB)
 */
class Backend(implicit p: Parameters) extends SSModule {
  val backendParams = BackendParams()

  val io = IO(new Bundle {
    // ========== 前端接口 ==========
    val fromFrontend = Flipped(new FTQtoBackendIO)  // 从前端接收指令
    val toFrontend = new BackendtoFrontendIO        // 向前端发送重定向信号
    
    // ========== 内存接口 ==========
    // TODO: 添加 LSU 的内存接口
    

  })

  def generatePipeControl(lastFire: Bool, thisFire: Bool, thisFlush: Bool, lastFlush: Bool): Bool = {
    val valid = RegInit(false.B)
    when(thisFlush)(valid := false.B)
      .elsewhen(lastFire && !lastFlush)(valid := true.B)
      .elsewhen(thisFire)(valid := false.B)
    valid
  }


  // ========== 1. 指令译码模块 (Decode) ==========
  val decode = Module(new Decode)
  val rename = Module(new Rename)

  // 连接前端到译码
  // 这里不用插入寄存器，因为已经有队列插在里面了
  decode.io.fromFrontend <> io.fromFrontend


  // 打拍操作
  // 这个stall 应该是给 decode , ibuffer ready用的 ， 

  // 这个其实写里面也行，后面再看
  val decode2rename_stalls = decode.io.toRename.zip(rename.io.fromDecode).map 
                           {case (d,r) => d.valid && !r.ready}.scanLeft(false.B)(_ || _)

  val decode2rename_stall = decode2rename_stalls.last


  // 给ibuf 的 ready 加一个条件
  (0 until ssParams.decodeWidth).map { i =>
    io.fromFrontend.ibuf(i).ready := decode.io.fromFrontend.ibuf(i).ready && !decode2rename_stall
  }

  
  // 因为有可以存在有valid 已经握手了，握手了的下一个cycle 就mask掉
  val decode2rename_masks = RegInit(VecInit(Seq.fill(ssParams.decodeWidth)(false.B)))

  decode2rename_masks.zipWithIndex.map{ case (mask, i) => 
    when(decode.io.toRename(i).fire && !decode2rename_stalls(i)) {mask := true.B}
    .elsewhen(decode.io.fromFrontend.ibuf(i).fire) {mask := false.B} // 或者也可以通过没有stall了
  }

  (0 until ssParams.decodeWidth).map { i => 
    val fire0 = decode.io.toRename(i).fire && !decode2rename_masks(i) && !decode2rename_stalls(i)
    // t1_ready := t1_fire || !t1_valid , 如果t1_valid 为 false 的话,那没影响，下一拍还是false,
    // 所以在清零的时候，可以使用t1_ready 来代替 t1_fire
    val fire1 = rename.io.fromDecode(i).ready
    val valid1 = generatePipeControl(fire0,fire1,false.B,false.B)
    rename.io.fromDecode(i).valid := valid1
    rename.io.fromDecode(i).bits := RegEnable(decode.io.toRename(i).bits, fire0)
    decode.io.toRename(i).ready := rename.io.fromDecode(i).ready
  }

  // BUG :先不管
  rename.io.commit <> DontCare
  rename.io.writeback <> DontCare

  // ========== 3. 指令分发模块 (Dispatch) ==========
  val dispatch = Module(new Dispatch)
  
  // 连接重命名到分发
  // dispatch 和 rename 的 第二个cycle 之间我是没有pipeline的
  dispatch.io.FromRename <> rename.io.toDispatch

  // ========== 4. 发射队列 (Issue Queues) ==========
  // 根据 issueParams 创建多个发射队列
  val issueQueues = ssParams.issueParams.map { iqParam =>
    Module(new IssueQueue(iqParam))
  }
  
  // 连接分发到发射队列
  for (i <- 0 until ssParams.issueParams.length) {
    issueQueues(i).io.FromDispatch <> dispatch.io.toIssue(i)
  }

  // ========== 5. 数据通路模块 (DataPath) ==========
  // DataPath 包含寄存器文件、寄存器读取控制和 Bypass 网络
  val dataPath = Module(new DataPath)
  
  // 连接发射队列到 DataPath
  for (i <- 0 until ssParams.issueParams.length) {
    val iqParam = ssParams.issueParams(i)
    for (j <- 0 until iqParam.issueWidth) {
      // 从发射队列到 DataPath 的连接
      dataPath.io.fromIssueQueues(i)(j).valid := issueQueues(i).io.toIssue(j).valid
      dataPath.io.fromIssueQueues(i)(j).bits := issueQueues(i).io.toIssue(j).bits
      issueQueues(i).io.toIssue(j).ready := dataPath.io.fromIssueQueues(i)(j).ready
    }
  }


  // ========== 6. 执行单元 (Execution Units) ==========
  // 根据 BackendParams 创建执行单元
  val aluUnits = Seq.fill(backendParams.numAluExu)(Module(new AluUnit))
  val bruUnits = Seq.fill(backendParams.numBruExu)(Module(new BruUnit))
  val aguUnits = Seq.fill(backendParams.numLsuExu)(Module(new AguUnit))  // 使用 numLsuExu
  
  // 连接 DataPath 到执行单元
  // ALU 执行单元连接
  val aluIqIdx = ssParams.issueParams.indexWhere(_.iqType == IQ_ALU)
  for (i <- 0 until backendParams.numAluExu) {
    val fire0 = dataPath.io.toExeUnits(aluIqIdx)(i).fire
    val fire1 = dataPath.io.toExeUnits(aluIqIdx)(i).ready
    val valid1 = generatePipeControl(fire0,fire1,false.B,false.B)
    aluUnits(i).io.req.valid := valid1
    aluUnits(i).io.req.bits := RegEnable(dataPath.io.toExeUnits(aluIqIdx)(i).bits, fire0)
    dataPath.io.toExeUnits(aluIqIdx)(i).ready := aluUnits(i).io.req.ready
    aluUnits(i).io.flush := false.B  // TODO: 连接 flush 信号
  }
  
  // BRU 执行单元连接
  val bruIqIdx = ssParams.issueParams.indexWhere(_.iqType == IQ_UNQ)
  for (i <- 0 until backendParams.numBruExu) {
    val fire0 = dataPath.io.toExeUnits(bruIqIdx)(i).fire
    val fire1 = dataPath.io.toExeUnits(bruIqIdx)(i).ready
    val valid1 = generatePipeControl(fire0,fire1,false.B,false.B)
    bruUnits(i).io.req.valid := valid1
    bruUnits(i).io.req.bits := RegEnable(dataPath.io.toExeUnits(bruIqIdx)(i).bits, fire0)
    dataPath.io.toExeUnits(bruIqIdx)(i).ready := bruUnits(i).io.req.ready
    // bruUnits(i).io.req <> dataPath.io.toExeUnits(bruIqIdx)(i)
    bruUnits(i).io.flush := false.B  // TODO: 连接 flush 信号
  }
  
  // AGU 执行单元连接
  val aguIqIdx = ssParams.issueParams.indexWhere(_.iqType == IQ_MEM)
  for (i <- 0 until backendParams.numLsuExu) {
    val fire0 = dataPath.io.toExeUnits(aguIqIdx)(i).fire
    val fire1 = dataPath.io.toExeUnits(aguIqIdx)(i).ready
    val valid1 = generatePipeControl(fire0,fire1,false.B,false.B)
    aguUnits(i).io.req.valid := valid1
    aguUnits(i).io.req.bits := RegEnable(dataPath.io.toExeUnits(aguIqIdx)(i).bits, fire0)
    dataPath.io.toExeUnits(aguIqIdx)(i).ready := aguUnits(i).io.req.ready
    // aguUnits(i).io.req <> dataPath.io.toExeUnits(aguIqIdx)(i)
    aguUnits(i).io.flush := false.B  // TODO: 连接 flush 信号
    aguUnits(i).io.memReq.ready := false.B // TODO : 需要调整
    // TODO: 连接 AGU 的访存请求到 LSU
  }

  // ========== 7. 写回网络 (WriteBack) ==========
  // 聚合所有执行单元的写回请求
  val writeBackReqs = Wire(Vec(backendParams.numExu, Valid(new datapath.WriteBackReq)))
  
  // ALU 写回
  for (i <- 0 until backendParams.numAluExu) {
    writeBackReqs(i).valid := aluUnits(i).io.writeBack.valid
    writeBackReqs(i).bits.pdest := aluUnits(i).io.writeBack.bits.uop.pdst
    writeBackReqs(i).bits.data := aluUnits(i).io.writeBack.bits.data
  }
  
  // BRU 写回
  val bruOffset = backendParams.numAluExu
  for (i <- 0 until backendParams.numBruExu) {
    writeBackReqs(bruOffset + i).valid := bruUnits(i).io.writeBack.valid
    writeBackReqs(bruOffset + i).bits.pdest := bruUnits(i).io.writeBack.bits.uop.pdst
    writeBackReqs(bruOffset + i).bits.data := bruUnits(i).io.writeBack.bits.data
  }
  
  // AGU 写回
  val aguOffset = backendParams.numAluExu + backendParams.numBruExu
  for (i <- 0 until backendParams.numLsuExu) {
    writeBackReqs(aguOffset + i).valid := aguUnits(i).io.writeBack.valid
    writeBackReqs(aguOffset + i).bits.pdest := aguUnits(i).io.writeBack.bits.uop.pdst
    writeBackReqs(aguOffset + i).bits.data := aguUnits(i).io.writeBack.bits.data
  }
  
  // 连接写回到 DataPath
  dataPath.io.writeBack <> writeBackReqs

  // ========== 8. CSR 文件 (CSRFile) ==========
  val csrFile = Module(new CSRFile)
  
  // CSR read ports - currently not connected to decode/execute
  // TODO: Connect when CSR instructions are implemented
  csrFile.io.read(0).addr := 0.U
  csrFile.io.read(1).addr := 0.U
  
  // CSR write port - currently not connected
  // TODO: Connect when CSR instructions are implemented
  csrFile.io.write.valid := false.B
  csrFile.io.write.bits.addr := 0.U
  csrFile.io.write.bits.data := 0.U
  
  // Trap handling - currently not connected
  // TODO: Connect when exception/interrupt handling is implemented
  csrFile.io.trap.valid := false.B
  csrFile.io.trap.bits.exception := false.B
  csrFile.io.trap.bits.interrupt := false.B
  csrFile.io.trap.bits.cause := 0.U
  csrFile.io.trap.bits.trapPC := 0.U
  csrFile.io.trap.bits.trapInst := 0.U
  
  // Trap return - currently not connected
  // TODO: Connect when mret/sret instructions are implemented
  csrFile.io.trapReturn := false.B
  csrFile.io.trapReturnMode := 0.U
  
  // ========== 9. 重排序缓冲 (ROB) ==========
  val rob = Module(new Rob)
  
  // 连接分发到 ROB
  rob.io.fromDispatch <> dispatch.io.toRob
  
  // Connect architectural register map from rename to ROB
  rob.io.archRegMap := rename.io.archRegMap
  
  // Connect ROB to DataPath for reading architectural register state
  // DataPath will handle the register file reads
  dataPath.io.archRegRead <> rob.io.archRegRead
  
  // Connect commit signal to CSRFile for Difftest export
  val anyCommit = rob.io.commit.map(_.valid).reduce(_ || _)
  csrFile.io.commitValid := anyCommit
  
  // 连接执行单元到 ROB（用于标记指令完成）
  val robWbReqs = Wire(Vec(ssParams.writebackWidth, Valid(new ExuOutputBundle)))
  
  // 聚合所有执行单元的 ROB 写回请求
  // 初始化所有写回请求为无效
  for (i <- 0 until ssParams.writebackWidth) {
    robWbReqs(i).valid := false.B
    robWbReqs(i).bits := DontCare
  }
  
  // ALU 写回到 ROB
  for (i <- 0 until backendParams.numAluExu) {
    if (i < ssParams.writebackWidth) {
      robWbReqs(i).valid := aluUnits(i).io.writeBack.valid
      robWbReqs(i).bits.robIdx := 0.U  // TODO: 需要在 MicroOp 中添加 robIdx 字段
      robWbReqs(i).bits.pdest := aluUnits(i).io.writeBack.bits.uop.pdst
      robWbReqs(i).bits.data := aluUnits(i).io.writeBack.bits.data
      robWbReqs(i).bits.redirect := aluUnits(i).io.writeBack.bits.redirect
      robWbReqs(i).bits.exception := false.B  // ALU 不产生异常
      robWbReqs(i).bits.redirectTarget := aluUnits(i).io.writeBack.bits.redirect_pc
      robWbReqs(i).bits.mispredicted := aluUnits(i).io.writeBack.bits.redirect
      robWbReqs(i).bits.rfWen := true.B
      robWbReqs(i).bits.exceptionVec := 0.U
      robWbReqs(i).bits.memAddr := 0.U
    }
  }
  
  rob.io.wb_res <> robWbReqs

  // ========== 10. 提交阶段 (Commit) ==========
  // ROB 提交信号连接到 Rename（用于释放物理寄存器）
  for (i <- 0 until ssParams.commitWidth) {
    rename.io.commit(i).valid := rob.io.commit(i).valid
    rename.io.commit(i).bits.ldst := 0.U  // TODO: 需要从 ROB 传递 ldst
    rename.io.commit(i).bits.pdst := rob.io.commit(i).oldPdest
  }

  // ========== 11. 控制信号连接 ==========
  // flush 信号
  val flush = rob.io.flush
  rename.io.flush := flush
  dataPath.io.flush := flush
  
  // redirect 信号
  val redirect = rob.io.flush  // 简化：flush 即为 redirect
  rename.io.redirect := redirect
  
  // 连接 ROB 的重定向信号到前端
  io.toFrontend.redirect.valid := rob.io.flush
  io.toFrontend.redirect.bits.ftqPtr := 0.U.asTypeOf(new FtqPtr)  // TODO: 连接正确的 FTQ 指针
  io.toFrontend.redirect.bits.target := rob.io.redirect_target
  io.toFrontend.redirect.bits.mispredict := true.B
  io.toFrontend.redirect.bits.taken := true.B
  io.toFrontend.redirect.bits.cfi_type := CFI_BR
  io.toFrontend.redirect.bits.uop := DontCare
  io.toFrontend.redirect.bits.cfi_idx := 0.U


  // BUG: 先不管
  io.toFrontend.commit <> DontCare



  // ========== 12. 发射队列控制信号 ==========
  // 连接写回信号到发射队列（用于唤醒等待的指令）
  val issueQueueWbReqs = Wire(Vec(ssParams.writebackWidth, Valid(new ExuOutputBundle)))
  issueQueueWbReqs := robWbReqs
  
  for (i <- 0 until ssParams.issueParams.length) {
    issueQueues(i).io.FromWriteBack <> issueQueueWbReqs
    issueQueues(i).io.flush := flush
    
    // 连接功能单元类型信息到发射队列
    for (j <- 0 until ssParams.issueParams(i).issueWidth) {
      issueQueues(i).io.FromIssue(j) := VecInit(Seq.fill(FC_SZ)(false.B))
      // TODO: 根据执行单元类型设置正确的功能单元掩码
    }
  }


}

/**
 * Backend 工厂方法
 */
object Backend {
  def apply()(implicit p: Parameters): Backend = new Backend()
}
