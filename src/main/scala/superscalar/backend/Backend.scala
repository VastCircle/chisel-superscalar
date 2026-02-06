package superscalar.backend

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import bus.simplebus._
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
import superscalar.lsu._
import superscalar.{FTQtoBackendIO, BackendtoFrontendIO}
import superscalar.backend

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
    // TLB 接口（连接到 LSU）
    val tlb = Vec(backendParams.numLsuExu * 2, new TLBReq)
    
    // DCache 接口（连接到 LSU）
    val dmem = new SimpleBusUC(idBits = ssParams.idBits)

  })


  // ========== 1. 指令译码模块 (Decode) ==========
  val decode = Module(new Decode)

  val rename = Module(new Rename)

  val dispatch = Module(new Dispatch)

  val issueQueues = ssParams.issueParams.map { iqParam =>
    Module(new IssueQueue(iqParam))
  }


  val dataPath = Module(new DataPath)

  val aluUnits = Seq.fill(backendParams.numAluExu)(Module(new AluUnit))
  val bruUnits = Seq.fill(backendParams.numBruExu)(Module(new BruUnit))
  val aguUnits = Seq.fill(backendParams.numLsuExu)(Module(new AguUnit))  // 使用 numLsuExu

  val csrFile = Module(new CSRFile)

  val rob = Module(new Rob)
  
  // ========== LSU 模块 ==========
  val lsuModule = Module(new LSU)

  io.dmem <> lsuModule.io.dmem

  // 连接前端到译码
  // 这里不用插入寄存器，因为已经有队列插在里面了
  decode.io.fromFrontend <> io.fromFrontend

  // 打拍操作
  // 这个stall 应该是给 decode , ibuffer ready用的 ， 

  // 这个其实写里面也行，后面再看
 
  // 因为有可以存在有valid 已经握手了，握手了的下一个cycle 就mask掉
  val decode2rename_masks = RegInit(VecInit(Seq.fill(ssParams.decodeWidth)(false.B)))


  val decode2rename_stalls = decode.io.toRename.zipWithIndex.map { case (t, idx) => !t.fire && ! (t.valid && decode2rename_masks(idx))}.scanLeft(false.B)(_ || _).tail

  val decode2rename_stall = decode2rename_stalls.last

  decode2rename_masks.zipWithIndex.map{ case (mask, i) => 
    when(io.fromFrontend.ibuf(i).fire) {mask := false.B} // 或者也可以通过没有stall了
    .elsewhen(decode.io.toRename(i).fire) {mask := true.B}
  }
  // 给ibuf 的 ready 加一个条件
  (0 until ssParams.decodeWidth).map { i =>
    io.fromFrontend.ibuf(i).ready := decode.io.fromFrontend.ibuf(i).ready && !decode2rename_stall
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

  val writeBackReqs = Wire(Vec(backendParams.numExu, Valid(new datapath.WriteBackReq)))

  val writeback_busytable = Wire(Vec(backendParams.numExu,Valid(new BusyTableWbReq)))

  writeback_busytable.zipWithIndex.map{ case (wb, i) =>
    wb.valid := writeBackReqs(i).valid
    wb.bits.pdest := writeBackReqs(i).bits.pdest
  }

  rename.io.commit <> DontCare 
  rename.io.writeback <> writeback_busytable

  // ==========  指令分发模块 (Dispatch) ==========
  
  // 连接重命名到分发
  // dispatch 和 rename 的 第二个cycle 之间我是没有pipeline的
  dispatch.io.FromRename <> rename.io.toDispatch

  // ==========  发射队列 (Issue Queues) ==========
  // 根据 issueParams 创建多个发射队列
  
  
  // 连接分发到发射队列
  for (i <- 0 until ssParams.issueParams.length) {
    issueQueues(i).io.FromDispatch <> dispatch.io.toIssue(i)
    dispatch.io.fromIssue(i) <> issueQueues(i).io.toDispatch
  }

  dispatch.io.toLsu <> lsuModule.io.allocate
  dispatch.io.fromLsu <> lsuModule.io.todispatch


  // ==========  数据通路模块 (DataPath) ==========
  // DataPath 包含寄存器文件、寄存器读取控制和 Bypass 网络
  
  // 连接发射队列到 DataPath
  for (i <- 0 until ssParams.issueParams.length) {
    val iqParam = ssParams.issueParams(i)
    for (j <- 0 until iqParam.issueWidth) {
      // 从发射队列到 DataPath 的连接
      dataPath.io.fromIssueQueues(i)(j).valid := issueQueues(i).io.toDataPath(j).valid
      dataPath.io.fromIssueQueues(i)(j).bits := issueQueues(i).io.toDataPath(j).bits
      issueQueues(i).io.toDataPath(j).ready := dataPath.io.fromIssueQueues(i)(j).ready
    }
  }


  // ==========  执行单元 (Execution Units) ==========
  // 根据 BackendParams 创建执行单元



 
  // 连接 DataPath 到执行单元
  // ALU 执行单元连接
  val intIqIdx = ssParams.issueParams.indexWhere(_.iqType == IQ_INT)
  val intQueueIssueWidth = ssParams.issueParams(intIqIdx).issueWidth


  require(intQueueIssueWidth >= backendParams.numAluExu + backendParams.numBruExu,
  s"INT Queue issueWidth ($intQueueIssueWidth) must be >= numAluExu + numBruExu (${backendParams.numAluExu + backendParams.numBruExu})")
 
  for (i <- 0 until backendParams.numAluExu) {
    val fire0 = dataPath.io.toExeUnits(intIqIdx)(i).fire
    val fire1 = dataPath.io.toExeUnits(intIqIdx)(i).ready
    val valid1 = generatePipeControl(fire0,fire1,false.B,false.B)
    aluUnits(i).io.req.valid := valid1
    aluUnits(i).io.req.bits := RegEnable(dataPath.io.toExeUnits(intIqIdx)(i).bits, fire0)
    dataPath.io.toExeUnits(intIqIdx)(i).ready := aluUnits(i).io.req.ready
    issueQueues(1).io.FromDataPath(i) := aluUnits(i).io.fu_type
    aluUnits(i).io.flush := false.B  // TODO: 连接 flush 信号
  }
  
  // BRU 执行单元连接 - 使用 INT 队列的后 numBruExu 个端口
  val bruPortOffset = backendParams.numAluExu
  for (i <- 0 until backendParams.numBruExu) {
    val portIdx = bruPortOffset + i
    val fire0 = dataPath.io.toExeUnits(intIqIdx)(portIdx).fire
    val fire1 = dataPath.io.toExeUnits(intIqIdx)(portIdx).ready
    val valid1 = generatePipeControl(fire0,fire1,false.B,false.B)
    bruUnits(i).io.req.valid := valid1
    bruUnits(i).io.req.bits := RegEnable(dataPath.io.toExeUnits(intIqIdx)(portIdx).bits, fire0)
    dataPath.io.toExeUnits(intIqIdx)(portIdx).ready := bruUnits(i).io.req.ready
    issueQueues(1).io.FromDataPath(portIdx) := bruUnits(i).io.fu_type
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
    issueQueues(0).io.FromDataPath(i) := aguUnits(i).io.fu_type
    aguUnits(i).io.flush := false.B  // TODO: 连接 flush 信号
    
    // ========== Task 9: 连接 AGU 到 LSU ==========
    // 根据访存类型（Load/Store）将请求路由到 LSU
    val isLoad = aguUnits(i).io.memReq.bits.uop.uses_ldq
    val isStore = aguUnits(i).io.memReq.bits.uop.uses_stq
    
    // 连接 Load 请求
    lsuModule.io.memReq(i).valid := aguUnits(i).io.memReq.valid
    lsuModule.io.memReq(i).bits := aguUnits(i).io.memReq.bits

    // AGU 的 memReq.ready 信号：Load 或 Store 任一准备好即可
    aguUnits(i).io.memReq.ready := lsuModule.io.memReq(i).ready

  }

  // TODO: 先这样写
  lsuModule.io.writeBack.map(_.ready := true.B)

  // ==========  写回网络 (WriteBack) ==========
  // 聚合所有执行单元的写回请求
  
  // ALU 写回
  for (i <- 0 until backendParams.numAluExu) {
    writeBackReqs(i).valid := aluUnits(i).io.writeBack.valid
    writeBackReqs(i).bits.pdest := aluUnits(i).io.writeBack.bits.uop.pdst
    writeBackReqs(i).bits.data := aluUnits(i).io.writeBack.bits.data
    writeBackReqs(i).bits.debug_pc := aluUnits(i).io.writeBack.bits.debug_pc
  }
  
  // BRU 写回
  val bruOffset = backendParams.numAluExu
  for (i <- 0 until backendParams.numBruExu) {
    writeBackReqs(bruOffset + i).valid := bruUnits(i).io.writeBack.valid
    writeBackReqs(bruOffset + i).bits.pdest := bruUnits(i).io.writeBack.bits.uop.pdst
    writeBackReqs(bruOffset + i).bits.data := bruUnits(i).io.writeBack.bits.data
    writeBackReqs(bruOffset + i).bits.debug_pc := bruUnits(i).io.writeBack.bits.debug_pc
  }
  
  // AGU 写回（Store 指令的地址计算完成）
  // val aguOffset = backendParams.numAluExu + backendParams.numBruExu
  // for (i <- 0 until backendParams.numLsuExu) {
  //   writeBackReqs(aguOffset + i).valid := aguUnits(i).io.writeBack.valid
  //   writeBackReqs(aguOffset + i).bits.pdest := aguUnits(i).io.writeBack.bits.uop.pdst
  //   writeBackReqs(aguOffset + i).bits.data := aguUnits(i).io.writeBack.bits.data
  //   writeBackReqs(aguOffset + i).bits.debug_pc := aguUnits(i).io.writeBack.bits.debug_pc
  // }
  
  // ==========  LSU Load 写回 ==========
  // LSU Load 写回到 DataPath（Load 指令的数据返回）
  val lsuLoadOffset = backendParams.numAluExu + backendParams.numBruExu 
  for (i <- 0 until backendParams.numLsuExu) {
    // 检查是否有足够的写回端口
    if (lsuLoadOffset + i < ssParams.writebackWidth) {
      writeBackReqs(lsuLoadOffset + i).valid := lsuModule.io.writeBack(i).valid && lsuModule.io.writeBack(i).bits.uop.uses_ldq
      writeBackReqs(lsuLoadOffset + i).bits.pdest := lsuModule.io.writeBack(i).bits.uop.pdst
      writeBackReqs(lsuLoadOffset + i).bits.data := lsuModule.io.writeBack(i).bits.data
      writeBackReqs(lsuLoadOffset + i).bits.debug_pc := lsuModule.io.writeBack(i).bits.debug_pc
    }
  }
  
  // 连接写回到 DataPath
  dataPath.io.writeBack <> writeBackReqs

  // ========== 8. CSR 文件 (CSRFile) ==========
  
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

  dispatch.io.robptr := rob.io.robptr
  
  // 连接分发到 ROB
  rob.io.fromDispatch <> dispatch.io.toRob

  rob.io.toDispatch <> dispatch.io.fromRob
  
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
      robWbReqs(i).valid := aluUnits(i).io.writeBack.valid
      robWbReqs(i).bits.robIdx := aluUnits(i).io.writeBack.bits.uop.rob_idx
      robWbReqs(i).bits.pdest := aluUnits(i).io.writeBack.bits.uop.pdst
      robWbReqs(i).bits.data := aluUnits(i).io.writeBack.bits.data
      robWbReqs(i).bits.redirect := aluUnits(i).io.writeBack.bits.redirect
      robWbReqs(i).bits.exception := false.B  // ALU 不产生异常
      robWbReqs(i).bits.redirectTarget := aluUnits(i).io.writeBack.bits.redirect_pc
      robWbReqs(i).bits.mispredicted := aluUnits(i).io.writeBack.bits.redirect
      robWbReqs(i).bits.rfWen := aluUnits(i).io.writeBack.bits.uop.dst_rtype =/= RT_X
      robWbReqs(i).bits.exceptionVec := 0.U
      robWbReqs(i).bits.memAddr := 0.U
      robWbReqs(i).bits.debug_pc := aluUnits(i).io.writeBack.bits.debug_pc
  }

  for (i <- 0 until  backendParams.numBruExu) {
      val wb_idx = i + backendParams.numAluExu
      robWbReqs(wb_idx).valid := bruUnits(i).io.writeBack.valid
      robWbReqs(wb_idx).bits.robIdx := bruUnits(i).io.writeBack.bits.uop.rob_idx
      robWbReqs(wb_idx).bits.pdest := bruUnits(i).io.writeBack.bits.uop.pdst
      robWbReqs(wb_idx).bits.data := bruUnits(i).io.writeBack.bits.data
      robWbReqs(wb_idx).bits.redirect := bruUnits(i).io.writeBack.bits.redirect
      robWbReqs(wb_idx).bits.exception := false.B  // ALU 不产生异常
      robWbReqs(wb_idx).bits.redirectTarget := bruUnits(i).io.writeBack.bits.redirect_pc
      robWbReqs(wb_idx).bits.mispredicted := bruUnits(i).io.writeBack.bits.redirect
      robWbReqs(wb_idx).bits.rfWen := bruUnits(i).io.writeBack.bits.uop.dst_rtype =/= RT_X
      robWbReqs(wb_idx).bits.exceptionVec := 0.U
      robWbReqs(wb_idx).bits.memAddr := 0.U
      robWbReqs(wb_idx).bits.debug_pc := bruUnits(i).io.writeBack.bits.debug_pc
  }
  
  // ========== Task 9: LSU 写回到 ROB ==========
  val lsuLoadWbOffset = backendParams.numAluExu + backendParams.numBruExu 
  for (i <- 0 until backendParams.numLsuExu) {
    if (lsuLoadWbOffset + i < ssParams.writebackWidth) {
      val wb_idx = lsuLoadWbOffset + i
      robWbReqs(wb_idx).valid := lsuModule.io.writeBack(i).valid
      robWbReqs(wb_idx).bits.robIdx := lsuModule.io.writeBack(i).bits.uop.rob_idx
      robWbReqs(wb_idx).bits.pdest := lsuModule.io.writeBack(i).bits.uop.pdst
      robWbReqs(wb_idx).bits.data := lsuModule.io.writeBack(i).bits.data
      robWbReqs(wb_idx).bits.redirect := false.B  // Load 不产生重定向
      robWbReqs(wb_idx).bits.exception := false.B  // TODO: 连接 LSU 的异常信号
      robWbReqs(wb_idx).bits.redirectTarget := 0.U
      robWbReqs(wb_idx).bits.mispredicted := false.B
      robWbReqs(wb_idx).bits.rfWen := lsuModule.io.writeBack(i).bits.uop.dst_rtype =/= RT_X
      robWbReqs(wb_idx).bits.exceptionVec := 0.U  // TODO: 连接 LSU 的异常向量
      robWbReqs(wb_idx).bits.memAddr := 0.U  // TODO: 连接 LSU 的访存地址
      robWbReqs(wb_idx).bits.debug_pc := lsuModule.io.writeBack(i).bits.debug_pc
    }
  }

  
  rob.io.wb_res <> robWbReqs

  dontTouch(rob.io.wb_res)

  // ========== 10. 提交阶段 (Commit) ==========
  // ROB 提交信号连接到 Rename（用于释放物理寄存器）
  for (i <- 0 until ssParams.commitWidth) {
    rename.io.commit(i).valid := rob.io.commit(i).valid && rob.io.commit(i).rfWen
    rename.io.commit(i).bits.ldst := rob.io.commit(i).ldest
    rename.io.commit(i).bits.old_pdst := rob.io.commit(i).oldPdest
    rename.io.commit(i).bits.pdst := rob.io.commit(i).pdest
  }
  
  // ========== Task 9: ROB 提交信号连接到 LSU ==========
  lsuModule.io.commit <> rob.io.commit

  // ========== 11. 控制信号连接 ==========
  // flush 信号
  val flush = rob.io.flush
  rename.io.flush := flush
  dataPath.io.flush := flush
  
  // ========== Task 9: 连接 LSU 的 flush 信号 ==========
  lsuModule.io.flush := flush
  
  // redirect 信号
  val redirect = rob.io.flush  // 简化：flush 即为 redirect
  rename.io.redirect := redirect
  
  // ========== Task 9: 处理 LSU 的重定向信号 ==========
  // LSU 可能因为 RAW 违例产生重定向
  // 优先级：ROB flush > LSU redirect
  val lsuRedirect = lsuModule.io.redirect.valid && !flush
  
  // 连接 ROB 的重定向信号到前端
  io.toFrontend.redirect.valid := rob.io.flush || lsuRedirect
  io.toFrontend.redirect.bits.ftqPtr := Mux(rob.io.flush, 
    0.U.asTypeOf(new FtqPtr),  // TODO: 连接正确的 FTQ 指针
    lsuModule.io.redirect.bits.ftqPtr)
  io.toFrontend.redirect.bits.target := Mux(rob.io.flush,
    rob.io.redirect_target,
    0.U)  // TODO: 连接 LSU 重定向目标
  io.toFrontend.redirect.bits.mispredict := true.B
  io.toFrontend.redirect.bits.taken := true.B
  io.toFrontend.redirect.bits.cfi_type := CFI_BR
  io.toFrontend.redirect.bits.uop := DontCare
  io.toFrontend.redirect.bits.cfi_idx := 0.U


  // BUG: 先不管
  // 一个ftq 块会包含多条指令，需要等那些指令都提交了之后才能够把ftq块清除
  io.toFrontend.commit <> rob.io.commit

  dontTouch(lsuModule.io.dmem)



  // ========== 12. 发射队列控制信号 ==========
  // 连接写回信号到发射队列（用于唤醒等待的指令）
  val issueQueueWbReqs = Wire(Vec(ssParams.writebackWidth, Valid(new ExuOutputBundle)))

  issueQueueWbReqs := robWbReqs
  issueQueueWbReqs.zip(robWbReqs).map{case (a,b) => a.valid := b.valid && b.bits.rfWen}
  
  for (i <- 0 until ssParams.issueParams.length) {
    issueQueues(i).io.FromWriteBack <> issueQueueWbReqs
    issueQueues(i).io.flush := flush
  }
  
  // ========== Task 9: 连接 LSU 的外部接口 ==========
  
  // 连接 TLB 接口
  io.tlb <> lsuModule.io.tlb
  


}

/**
 * Backend 工厂方法
 */
object Backend {
  def apply()(implicit p: Parameters): Backend = new Backend()
}
