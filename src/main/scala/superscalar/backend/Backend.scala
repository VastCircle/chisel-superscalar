package superscalar.backend

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import freechips.rocketchip.tilelink._
import bus.tilelink._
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
import superscalar.{BranchPredictionPerfEvents, FTQtoBackendIO, BackendtoFrontendIO}
import superscalar.backend
import superscalar.RedirectBundle
import superscalar.FenceReq
import superscalar.mmu.{MmuCsrContext, SfenceReq, TLBWakeup}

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
    val tlb = Vec(backendParams.numLsuExu * 2 + 1, new TLBReq)
    
    // DCache 接口（连接到 LSU）
    val dmem = new TLBundle(SSTileLink.dmemBundleParams(ssParams.idBits))
    val uncacheMem = new TLBundle(SSTileLink.uncacheBundleParams(1))
    val hartId = Input(UInt(ssParams.xlen.W))
    val interrupts = Input(new freechips.rocketchip.tile.TileInterrupts)
    val time = Input(Valid(UInt(ssParams.xlen.W)))
    val mmuCsr = Output(new MmuCsrContext)
    val sfence = Output(Valid(new SfenceReq))
    val fencei = Output(Bool())
    val tlbWakeup = Input(Valid(new TLBWakeup))
    val branchPredictionPerf = Output(new BranchPredictionPerfEvents)
    val debug = Output(new BackendDebugSignals)
  })


  // ========== 1. 指令译码模块 (Decode) ==========
  val decode = Module(new Decode)

  val rename = Module(new Rename)

  val dispatch = Module(new Dispatch)

  val issueQueues = ssParams.issueParams.map { iqParam =>
    Module(new StaticIssueQueue(iqParam))
  }


  val dataPath = Module(new DataPath)

  val aluUnits = Seq.fill(backendParams.numAluExu)(Module(new AluUnit))
  val bruUnits = Seq.fill(backendParams.numBruExu)(Module(new BruUnit))
  val bruWritebacks = bruUnits.map(_.io.writeBack)
  val aguUnits = Seq.fill(backendParams.numLsuExu)(Module(new AguUnit))  // 使用 numLsuExu
  val csrUnits = Seq.fill(backendParams.numCsrExu)(Module(new CsrUnit))
  val mguUnits = Seq.fill(backendParams.numMguExu)(Module(new MguUnit))

  val branchPredictionPerf = WireInit(BranchPredictionPerfEvents.zero)
  branchPredictionPerf.cfiResolved := PopCount(bruUnits.map(_.io.branchPredictionPerf.cfiResolved =/= 0.U))
  branchPredictionPerf.conditionalResolved := PopCount(bruUnits.map(_.io.branchPredictionPerf.conditionalResolved =/= 0.U))
  branchPredictionPerf.directionMispredicts := PopCount(bruUnits.map(_.io.branchPredictionPerf.directionMispredicts =/= 0.U))
  branchPredictionPerf.targetMispredicts := PopCount(bruUnits.map(_.io.branchPredictionPerf.targetMispredicts =/= 0.U))
  branchPredictionPerf.totalMispredicts := PopCount(bruUnits.map(_.io.branchPredictionPerf.totalMispredicts =/= 0.U))
  branchPredictionPerf.correctPredictions := PopCount(bruUnits.map(_.io.branchPredictionPerf.correctPredictions =/= 0.U))
  branchPredictionPerf.conditionalDirectionCorrect :=
    PopCount(bruUnits.map(_.io.branchPredictionPerf.conditionalDirectionCorrect =/= 0.U))
  io.branchPredictionPerf := branchPredictionPerf

  require(backendParams.numCsrExu == 1, "CSRFile is now embedded in CsrUnit and currently requires exactly one CSR execution unit")

  val rob = Module(new Rob)
  
  // ========== LSU 模块 ==========
  val lsuModule = Module(new LSU)

  // ========== flush 信号（提前定义以供后续使用） ==========
  val flush = rob.io.flush
  val fenceReqReg = RegInit(0.U.asTypeOf(new FenceReq))
  val fenceActive = RegInit(false.B)
  val fenceDrained = RegInit(false.B)
  val fenceDone = WireInit(false.B)

  val robWbReqs = Wire(Vec(ssParams.writebackWidth, Valid(new ExuOutBundle)))
  val completedWbReqs = Wire(Vec(ssParams.writebackWidth, Valid(new ExuOutBundle)))

  // 检测是否有分支预测错误
  val redirects = WireInit(VecInit(Seq.fill(backendParams.numBruExu + backendParams.numStorePipe)(0.U.asTypeOf(Valid(new RedirectBundle())))))


  // 扫描所有写回数据，找到分支预测错误
  // BRU 的 redirect 已经包含了完整信息（ftqPtr、cfi_idx 等）
  for (w <- 0 until backendParams.numBruExu) {
    redirects(w) := bruUnits(w).io.redirectCandidate
  }

  for (w <- 0 until backendParams.numStorePipe) {
    redirects(backendParams.numBruExu + w).valid := lsuModule.io.lsu_redirect(w).valid
    redirects(backendParams.numBruExu + w).bits := lsuModule.io.lsu_redirect(w).bits
  }

  // 找到最早的分支预测错误（rob_idx 最小的，即最老的）
  val has_external_redirect = redirects.map(_.valid).reduce(_ || _)
  val oldest_redirect_oh = RedirectBundle.selectOldestRedirect(redirects)
  val oldest_external_redirect = WireInit(0.U.asTypeOf(Valid(new RedirectBundle)))
  when (has_external_redirect) {
    oldest_external_redirect := Mux1H(oldest_redirect_oh, redirects)
  }

  val backendRedirect = WireInit(0.U.asTypeOf(Valid(new RedirectBundle)))
  backendRedirect := oldest_external_redirect

  when (rob.io.localRedirect.valid) {
    backendRedirect := rob.io.localRedirect
  }

  bruUnits.foreach(_.io.redirect := backendRedirect)

  dontTouch(oldest_external_redirect)


  io.dmem <> lsuModule.io.dmem
  io.uncacheMem <> lsuModule.io.uncacheMem
  lsuModule.io.tlbWakeup := io.tlbWakeup

  lsuModule.io.redirect <> RegNext(backendRedirect, 0.U.asTypeOf(backendRedirect))
  lsuModule.io.maintenance.req.valid := false.B
  lsuModule.io.maintenance.req.bits.cleanInvalidate := false.B


  // 连接前端到译码
  // 这里不用插入寄存器，因为已经有队列插在里面了
  decode.io.fromFrontend <> io.fromFrontend


  // 打拍操作
  // 这个stall 应该是给 decode , ibuffer ready用的 ， 

  // 这个其实写里面也行，后面再看
 
  // 因为有可以存在有valid 已经握手了，握手了的下一个cycle 就mask掉
  val decode2rename_masks = RegInit(VecInit(Seq.fill(ssParams.decodeWidth)(false.B)))

  val decode2rename_stalls = decode.io.toRename.zipWithIndex.map { case (t, idx) => (t.valid && decode2rename_masks(idx)) && !t.ready}.scanLeft(false.B)(_ || _).tail

  val decode2rename_stall = decode2rename_stalls.last

  decode2rename_masks.zipWithIndex.map{ case (mask, i) => 
    when(!decode2rename_stall) {mask := false.B} // 或者也可以通过没有stall了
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
    // val fire1 = rename.io.fromDecode(i).ready
    val fire1 = rename.io.t0_fires(i) // TODO: 先这样应付一下
    val valid1 = generatePipeControl(fire0, fire1, backendRedirect.valid, backendRedirect.valid)
    rename.io.fromDecode(i).valid := valid1
    rename.io.fromDecode(i).bits := RegEnable(decode.io.toRename(i).bits, fire0)
    decode.io.toRename(i).ready := rename.io.fromDecode(i).ready
  }

  val writeBackReqs = Wire(Vec(backendParams.numExu, Valid(new datapath.WriteBackReqBundle)))

  val writeback_busytable = Wire(Vec(backendParams.numExu,Valid(new BusyTableWbReq)))

  writeback_busytable.zipWithIndex.map{ case (wb, i) =>
    // Match DataPath's final RF write-port stage. A new redirect may cancel
    // notification of a pending speculative write without gating the RF port.
    val source = writeBackReqs(i)
    val accepted = source.valid && !source.bits.rob_ptr.needFlush(backendRedirect)
    val pendingValid = RegNext(accepted, false.B)
    val pendingBits = RegEnable(source.bits, accepted)
    wb.valid := pendingValid && !pendingBits.rob_ptr.needFlush(backendRedirect)
    wb.bits.pdest := pendingBits.pdest
  }

  rename.io.commit <> DontCare 
  rename.io.writeback <> writeback_busytable
  rename.io.FromDispatch <> dispatch.io.toRename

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

  /**
   * 在 IssueQueue 和 DataPath 之间放置一个带 backpressure 的一级寄存器。
   *
   * IssueQueue 的选择结果先进入寄存器，DataPath 只看到寄存器输出，从而把
   * IssueQueue 的选择/Mux 与 RegFile 的读地址隔开。下游阻塞时保持当前 uop，
   * 下游消费当前 uop 的同一拍允许输入端替换寄存器内容。
   */
  def connectIssueToDataPath(
    issuePort: DecoupledIO[MicroOp],
    dataPathPort: DecoupledIO[MicroOp],
    oldestRedirect: ValidIO[RedirectBundle],
    flushFeedback: Valid[MicroOp]
  ): Unit = {
    val flush0 = issuePort.bits.rob_ptr.needFlush(oldestRedirect)
    val flush1 = dataPathPort.bits.rob_ptr.needFlush(oldestRedirect)

    val fire0 = issuePort.fire && !flush0
    val fire1 = dataPathPort.ready && !flush1
    val valid1 = generatePipeControl(fire0, fire1, flush1)

    issuePort.ready := dataPathPort.ready || !valid1
    dataPathPort.valid := valid1
    dataPathPort.bits := RegEnable(issuePort.bits, fire0)
    flushFeedback.valid := valid1 && flush1
    flushFeedback.bits := dataPathPort.bits

    dontTouch(flush0)
    dontTouch(flush1)
    dontTouch(valid1)
    dontTouch(fire0)
    dontTouch(fire1)
  }
  
  // 连接发射队列到 DataPath
  for (i <- 0 until ssParams.issueParams.length) {
    val iqParam = ssParams.issueParams(i)
    for (j <- 0 until iqParam.issueWidth) {
      connectIssueToDataPath(
        issuePort = issueQueues(i).io.toDataPath(j),
        dataPathPort = dataPath.io.fromIssueQueues(i)(j),
        oldestRedirect = backendRedirect,
        flushFeedback = issueQueues(i).io.FromDataPathFlush(j)
      )
    }
  }


  // 连接 DataPath 到执行单元
  // ALU 执行单元连接
  val intIqIdx = ssParams.issueParams.indexWhere(_.iqType == IQ_INT)
  val intQueueIssueWidth = ssParams.issueParams(intIqIdx).issueWidth
  val fastAluWakeups = Wire(Vec(backendParams.numAluExu, Valid(new FastWakeupMeta)))


  require(intQueueIssueWidth >= backendParams.numAluExu + backendParams.numBruExu,
  s"INT Queue issueWidth ($intQueueIssueWidth) must be >= numAluExu + numBruExu (${backendParams.numAluExu + backendParams.numBruExu})")
 
  /**
   * 辅助函数：连接 DataPath 到执行单元
   * 
   * @param exuReqIO 执行单元的 req IO（DecoupledIO[RegisterReadResp]）
   * @param exuFuTypeIO 执行单元的 fu_type IO
   * @param exuFlushIO 执行单元的 flush IO（Input[Bool]）
   * @param dataPathPort DataPath 的输出端口
   * @param issueQueueIdx IssueQueue 索引
   * @param issueQueuePortIdx IssueQueue 端口索引（可能与执行单元索引不同，如 BRU）
   * @param oldestRedirect 最老的重定向信号（用于计算 flush）
   */
  def connectExeUnit(
    exuReqIO: DecoupledIO[exu.RegisterReadResp],
    exuFuTypeIO: Vec[Bool],
    // exuFlushIO: Bool,
    dataPathPort: DecoupledIO[regfile.RegisterReadResp],
    issueQueueIdx: Int,
    issueQueuePortIdx: Int,
    oldestRedirect: ValidIO[RedirectBundle],
    fastWakeup: Option[Valid[FastWakeupMeta]] = None,
    fastWakeupProducerId: Int = 0
  ): Unit = {
    if (ssParams.issueParams(issueQueueIdx).iqType == IQ_MEM) {
      MemRegisterReadStage.connect(dataPathPort, exuReqIO, oldestRedirect)
    } else {
      val flush0 = dataPathPort.bits.uop.rob_ptr.needFlush(oldestRedirect)
      val flush1 = exuReqIO.bits.uop.rob_ptr.needFlush(oldestRedirect)

      val fire0 = dataPathPort.fire && !flush0
      val fire1 = dataPathPort.ready && !flush1

      val valid1 = generatePipeControl(fire0, fire1, flush1)

      fastWakeup.foreach { wakeup =>
        val uop = dataPathPort.bits.uop
        wakeup.valid := fire0 && uop.dst_rtype =/= RT_X && uop.ldst =/= 0.U
        wakeup.bits.pdest := uop.pdst
        wakeup.bits.producerId := fastWakeupProducerId.U
        wakeup.bits.robPtr := uop.rob_ptr
      }

      dontTouch(flush0)
      dontTouch(flush1)
      dontTouch(valid1)
      dontTouch(fire0)
      dontTouch(fire1)

      exuReqIO.valid := valid1
      exuReqIO.bits := RegEnable(dataPathPort.bits, fire0)
      dataPathPort.ready := exuReqIO.ready || !valid1
    }
    issueQueues(issueQueueIdx).io.FromDataPath(issueQueuePortIdx) := exuFuTypeIO
    // exuFlushIO := flush1
  }


  // ALU 执行单元连接
  for (i <- 0 until backendParams.numAluExu) {
    connectExeUnit(
      exuReqIO = aluUnits(i).io.req,
      exuFuTypeIO = aluUnits(i).io.fu_type,
      // exuFlushIO = aluUnits(i).io.flush,
      dataPathPort = dataPath.io.toExeUnits(intIqIdx)(i),
      issueQueueIdx = intIqIdx,
      issueQueuePortIdx = i,
      oldestRedirect = backendRedirect,
      fastWakeup = Some(fastAluWakeups(i)),
      fastWakeupProducerId = i
    )
  }
  
  // BRU 执行单元连接 - 使用 INT 队列的后 numBruExu 个端口
  val bruPortOffset = backendParams.numAluExu
  for (i <- 0 until backendParams.numBruExu) {
    val portIdx = bruPortOffset + i
    connectExeUnit(
      exuReqIO = bruUnits(i).io.req,
      exuFuTypeIO = bruUnits(i).io.fu_type,
      // exuFlushIO = bruUnits(i).io.flush,
      dataPathPort = dataPath.io.toExeUnits(intIqIdx)(portIdx),
      issueQueueIdx = intIqIdx,
      issueQueuePortIdx = portIdx,
      oldestRedirect = backendRedirect
    )
  }

  // CSR 执行单元连接 - 复用 INT 队列的额外端口
  val csrPortOffset = bruPortOffset + backendParams.numBruExu
  for (i <- 0 until backendParams.numCsrExu) {
    val portIdx = csrPortOffset + i
    connectExeUnit(
      exuReqIO = csrUnits(i).io.req,
      exuFuTypeIO = csrUnits(i).io.fu_type,
      dataPathPort = dataPath.io.toExeUnits(intIqIdx)(portIdx),
      issueQueueIdx = intIqIdx,
      issueQueuePortIdx = portIdx,
      oldestRedirect = backendRedirect
    )
  }

  val mguPortOffset = csrPortOffset + backendParams.numCsrExu
  for (i <- 0 until backendParams.numMguExu) {
    val portIdx = mguPortOffset + i
    connectExeUnit(
      exuReqIO = mguUnits(i).io.req,
      exuFuTypeIO = mguUnits(i).io.fu_type,
      dataPathPort = dataPath.io.toExeUnits(intIqIdx)(portIdx),
      issueQueueIdx = intIqIdx,
      issueQueuePortIdx = portIdx,
      oldestRedirect = backendRedirect
    )
    mguUnits(i).io.redirect <> backendRedirect
  }

  
  // AGU 执行单元连接
  val aguIqIdx = ssParams.issueParams.indexWhere(_.iqType == IQ_MEM)
  for (i <- 0 until backendParams.numLsuExu) {
    connectExeUnit(
      exuReqIO = aguUnits(i).io.req,
      exuFuTypeIO = aguUnits(i).io.fu_type,
      // exuFlushIO = aguUnits(i).io.flush,
      dataPathPort = dataPath.io.toExeUnits(aguIqIdx)(i),
      issueQueueIdx = aguIqIdx,
      issueQueuePortIdx = i,
      oldestRedirect = backendRedirect
    )
    
    // ========== Task 9: 连接 AGU 到 LSU ==========
    // 根据访存类型（Load/Store）将请求路由到 LSU
    lsuModule.io.memReq(i).valid := aguUnits(i).io.memReq.valid
    lsuModule.io.memReq(i).bits := aguUnits(i).io.memReq.bits
    aguUnits(i).io.memReq.ready := lsuModule.io.memReq(i).ready
  }


  // TODO: 先这样写
  // lsuModule.io.writeBack.map(_.ready := true.B)

  // ==========  写回网络 (WriteBack) ==========
  // 聚合所有执行单元的写回请求
  
  // ALU 写回
  for (i <- 0 until backendParams.numAluExu) {
    writeBackReqs(i).valid := aluUnits(i).io.writeBack.valid  && aluUnits(i).io.writeBack.bits.uop.dst_rtype =/= RT_X && aluUnits(i).io.writeBack.bits.uop.ldst =/= 0.U
    writeBackReqs(i).bits.pdest := aluUnits(i).io.writeBack.bits.uop.pdst
    writeBackReqs(i).bits.data := aluUnits(i).io.writeBack.bits.data
    writeBackReqs(i).bits.debug_pc := aluUnits(i).io.writeBack.bits.debug_pc
    writeBackReqs(i).bits.rob_ptr := aluUnits(i).io.writeBack.bits.robPtr
  }
  
  // BRU 写回
  val bruOffset = backendParams.numAluExu
  for (i <- 0 until backendParams.numBruExu) {
    writeBackReqs(bruOffset + i).valid := bruWritebacks(i).valid && bruWritebacks(i).bits.uop.dst_rtype =/= RT_X && bruWritebacks(i).bits.uop.ldst =/= 0.U
    writeBackReqs(bruOffset + i).bits.pdest := bruWritebacks(i).bits.uop.pdst
    writeBackReqs(bruOffset + i).bits.data := bruWritebacks(i).bits.data
    writeBackReqs(bruOffset + i).bits.debug_pc := bruWritebacks(i).bits.debug_pc
    writeBackReqs(bruOffset + i).bits.rob_ptr := bruWritebacks(i).bits.robPtr
  }
  
  // ==========  LSU Load 写回 ==========
  // LSU Load 写回到 DataPath（Load 指令的数据返回）
  val lsuLoadOffset = backendParams.numAluExu + backendParams.numBruExu 
  for (i <- 0 until backendParams.numLsuExu) {
    // 检查是否有足够的写回端口
    if (lsuLoadOffset + i < ssParams.writebackWidth) {
      writeBackReqs(lsuLoadOffset + i).valid := lsuModule.io.writeBack(i).valid &&
        (lsuModule.io.writeBack(i).bits.uop.uses_ldq || lsuModule.io.writeBack(i).bits.uop.isAtomic) &&
        lsuModule.io.writeBack(i).bits.uop.ldst =/= 0.U
      writeBackReqs(lsuLoadOffset + i).bits.pdest := lsuModule.io.writeBack(i).bits.uop.pdst
      writeBackReqs(lsuLoadOffset + i).bits.data := lsuModule.io.writeBack(i).bits.data
      writeBackReqs(lsuLoadOffset + i).bits.debug_pc := lsuModule.io.writeBack(i).bits.debug_pc
      writeBackReqs(lsuLoadOffset + i).bits.rob_ptr := lsuModule.io.writeBack(i).bits.robPtr
    }
  }
  
  // CSR 写回到 DataPath
  val csrOffset = lsuLoadOffset + backendParams.numLsuExu
  for (i <- 0 until backendParams.numCsrExu) {
    writeBackReqs(csrOffset + i).valid := csrUnits(i).io.writeBack.valid && csrUnits(i).io.writeBack.bits.uop.dst_rtype =/= RT_X&& csrUnits(i).io.writeBack.bits.uop.ldst =/= 0.U
    writeBackReqs(csrOffset + i).bits.pdest := csrUnits(i).io.writeBack.bits.uop.pdst
    writeBackReqs(csrOffset + i).bits.data := csrUnits(i).io.writeBack.bits.data
    writeBackReqs(csrOffset + i).bits.debug_pc := csrUnits(i).io.writeBack.bits.debug_pc
    writeBackReqs(csrOffset + i).bits.rob_ptr := csrUnits(i).io.writeBack.bits.robPtr
  }

  val mguOffset = csrOffset + backendParams.numCsrExu
  for (i <- 0 until backendParams.numMguExu) {
    writeBackReqs(mguOffset + i).valid := mguUnits(i).io.writeBack.valid && mguUnits(i).io.writeBack.bits.uop.dst_rtype =/= RT_X && mguUnits(i).io.writeBack.bits.uop.ldst =/= 0.U
    writeBackReqs(mguOffset + i).bits.pdest := mguUnits(i).io.writeBack.bits.uop.pdst
    writeBackReqs(mguOffset + i).bits.data := mguUnits(i).io.writeBack.bits.data
    writeBackReqs(mguOffset + i).bits.debug_pc := mguUnits(i).io.writeBack.bits.debug_pc
    writeBackReqs(mguOffset + i).bits.rob_ptr := mguUnits(i).io.writeBack.bits.robPtr
  }


  
  // 连接写回到 DataPath
  dataPath.io.writeBack <> writeBackReqs

  // ========== 8. CSR 执行单元 ==========
  // CSRFile 已下沉到 CsrUnit 内部，后端只保留 ROB 与 CsrUnit 的精确异常接口。
  csrUnits.head.io.trap := rob.io.trap
  csrUnits.head.io.trapReturn := rob.io.trapReturn
  csrUnits.head.io.trapReturnMode := rob.io.trapReturnMode
  csrUnits.head.io.hartId := io.hartId
  csrUnits.head.io.interrupts := io.interrupts
  csrUnits.head.io.time := io.time

  // ========== 9. 重排序缓冲 (ROB) ==========

  dispatch.io.robptr := rob.io.robptr
  
  // 连接分发到 ROB
  rob.io.fromDispatch <> dispatch.io.toRob

  rob.io.toDispatch <> dispatch.io.fromRob
  rename.io.fromRob.can_alloc := rob.io.toDispatch.can_alloc 
  
  rob.io.archRegMap := rename.io.archRegMap

  rob.io.redirect <> oldest_external_redirect
  rob.io.trapTarget := csrUnits.head.io.trapTarget
  rob.io.trapReturnTarget := csrUnits.head.io.trapReturnTarget
  rob.io.interrupt := csrUnits.head.io.interrupt
  rob.io.wfiWake := csrUnits.head.io.wfiWake
  rob.io.fenceDone := fenceDone

  // TODO: 目前有快照就是选择快照，没快照就是选择deqptr
  rob.io.snapshot_resp <> rename.io.snapshot_resp
  
  dataPath.io.archRegRead <> rob.io.archRegRead
  if (ssParams.enableDifftest) {
    dataPath.io.commitRegRead.get <> rob.io.commitRegRead.get
  }
  
  val commitCount = PopCount(rob.io.commit.map(i => i.valid && !i.is_walk))
  csrUnits.head.io.commitCount := commitCount
  superscalar.perf.PerformanceAnalysis.observe("core", Seq(
    "cycles" -> 1.U(1.W),
    "retired_instructions" -> commitCount,
    "retire_idle_cycles" -> (commitCount === 0.U).asUInt,
    "retire_full_cycles" -> (commitCount === ssParams.commitWidth.U).asUInt,
    "frontend_empty_cycles" -> (!io.fromFrontend.ibuf.map(_.valid).reduce(_ || _)).asUInt,
    "frontend_backpressured_cycles" -> io.fromFrontend.ibuf.map(x => x.valid && !x.ready).reduce(_ || _).asUInt,
    "frontend_accepted_slots" -> PopCount(io.fromFrontend.ibuf.map(_.fire))
  ))
  io.mmuCsr := csrUnits.head.io.mmuCsr
  io.sfence.valid := false.B
  io.sfence.bits := 0.U.asTypeOf(new SfenceReq)
  io.fencei := false.B
  
  // 连接执行单元到 ROB（用于标记指令完成）

  
  // 聚合所有执行单元的 ROB 写回请求
  // 初始化所有写回请求为无效
  for (i <- 0 until ssParams.writebackWidth) {
    robWbReqs(i).valid := false.B
    robWbReqs(i).bits := DontCare
  }
  
  // ALU 写回到 ROB
  for (i <- 0 until backendParams.numAluExu) {
    robWbReqs(i) <> aluUnits(i).io.writeBack
  }
  
  // BRU 写回到 ROB
  for (i <- 0 until backendParams.numBruExu) {
    val wb_idx = i + backendParams.numAluExu
    robWbReqs(wb_idx) <> bruWritebacks(i)
  }
  
  // LSU Load 写回到 ROB
  val lsuLoadWbOffset = backendParams.numAluExu + backendParams.numBruExu 
  for (i <- 0 until backendParams.numLsuExu) {
    val wb_idx = lsuLoadWbOffset + i
    if (wb_idx < ssParams.writebackWidth) {
      robWbReqs(wb_idx) <> lsuModule.io.writeBack(i)
    }
  }
  
  // CSR 写回到 ROB（如果还有剩余写回端口）
  val csrRobWbOffset = lsuLoadWbOffset + backendParams.numLsuExu
  for (i <- 0 until backendParams.numCsrExu) {
    val wb_idx = csrRobWbOffset + i
    if (wb_idx < ssParams.writebackWidth) {
      robWbReqs(wb_idx) <> csrUnits(i).io.writeBack
    }
  }
  val mguRobWbOffset = csrRobWbOffset + backendParams.numCsrExu
  for (i <- 0 until backendParams.numMguExu) {
    val wb_idx = mguRobWbOffset + i
    if (wb_idx < ssParams.writebackWidth) {
      robWbReqs(wb_idx) <> mguUnits(i).io.writeBack
    }
  }

  
  // RF writes now take one extra cycle. Publish completion and IQ wakeup in
  // that same stage, so commit and dependent reads cannot outrun the RF write.
  // Check both capture-time and resident-time redirects on the control path.
  for (i <- 0 until ssParams.writebackWidth) {
    val source = robWbReqs(i)
    val accepted = source.valid && !source.bits.robPtr.needFlush(backendRedirect)
    val pendingValid = RegNext(accepted, false.B)
    val pendingBits = RegEnable(source.bits, accepted)
    completedWbReqs(i).valid := pendingValid && !pendingBits.robPtr.needFlush(backendRedirect)
    completedWbReqs(i).bits := pendingBits
  }

  rob.io.wb_res <> completedWbReqs

  if (p(superscalar.perf.PerformanceAnalysisEnabledKey)) {
    import superscalar.perf._
    val iqReady = ssParams.issueParams.map { params =>
      val events = WireDefault(0.U.asTypeOf(Vec(params.numEntries, Valid(new PipelineObservation))))
      chisel3.util.experimental.BoringUtils.addSink(events, PipelinePerformance.readyName + params.iqType,
        disableDedup = true)
      events.toSeq
    }.flatten
    def observation(valid: Bool, ptr: RobPtr): Valid[PipelineObservation] = {
      val event = Wire(Valid(new PipelineObservation))
      event.valid := valid && !ptr.needFlush(backendRedirect)
      event.bits.robPtr := ptr
      event
    }
    val selected = issueQueues.flatMap(_.io.toDataPath.map(port => observation(port.valid, port.bits.rob_ptr)))
    val iqAccepted = issueQueues.flatMap(_.io.toDataPath.map(port => observation(port.fire, port.bits.rob_ptr)))
    // DataPath's output handshake is the RF/bypass-response acceptance boundary.
    val rfAccepted = dataPath.io.toExeUnits.flatMap(_.map(port => observation(port.fire, port.bits.uop.rob_ptr)))
    val exuRequests = aluUnits.map(_.io.req) ++ bruUnits.map(_.io.req) ++
      aguUnits.map(_.io.req) ++ csrUnits.map(_.io.req) ++ mguUnits.map(_.io.req)
    val exuAccepted = exuRequests.map(port => observation(port.fire, port.bits.uop.rob_ptr))
    val results = robWbReqs.map(port => observation(port.valid, port.bits.robPtr))
    val completions = completedWbReqs.map(port => observation(port.valid, port.bits.robPtr))
    val stages = Seq(iqReady, selected, iqAccepted, rfAccepted, exuAccepted, results, completions)
    val timeline = Module(new PipelineTimeline(stages.map(_.size)))
    val control = WireDefault(0.U.asTypeOf(new PerformanceWindowControl))
    chisel3.util.experimental.BoringUtils.addSink(control, PerformanceAnalysis.controlName, disableDedup = true)
    timeline.io.control := control
    timeline.io.redirect := backendRedirect
    timeline.io.head := rob.io.headPtr
    timeline.io.headWaiting := rob.io.debug.flags(3) && !rob.io.debug.flags(2) &&
      !rob.io.debug.flags(6, 4).orR
    for ((port, index) <- dispatch.io.toRob.zipWithIndex) {
      timeline.io.allocate(index).valid := port.valid
      timeline.io.allocate(index).bits.robPtr := port.bits.rob_ptr
      timeline.io.allocate(index).bits.fuClass := PipelinePerformance.fuClass(port.bits)
    }
    stages.zipWithIndex.foreach { case (events, index) =>
      timeline.io.stages(index).zip(events).foreach { case (port, event) => port := event }
    }
    for ((port, index) <- rob.io.commit.zipWithIndex) {
      timeline.io.retire(index).valid := port.valid && !port.is_walk
      timeline.io.retire(index).bits.robPtr := port.robPtr
    }
    PerformanceAnalysis.observeWide("pipeline_integrity", Seq(
      "retired" -> PopCount(rob.io.commit.map(c => c.valid && !c.is_walk)),
      "observed_retired" -> PopCount(timeline.io.samples.map(_.observed)),
      "complete_retired" -> PopCount(timeline.io.samples.map(_.valid)),
      "unmatched_events" -> timeline.io.unmatchedEvents,
      "cancelled_late_events" -> timeline.io.cancelledLateEvents,
      "retired_late_events" -> timeline.io.retiredLateEvents,
      "allocation_overlaps" -> timeline.io.allocationOverlaps
    ) ++ PipelinePerformance.stageNames.zipWithIndex.flatMap { case (name, stage) => Seq(
      s"unmatched_$name" -> timeline.io.unmatchedByStage(stage),
      s"cancelled_late_$name" -> timeline.io.cancelledByStage(stage),
      s"retired_late_$name" -> timeline.io.retiredByStage(stage))
    } ++ PipelinePerformance.classes.zipWithIndex.map { case (name, cls) =>
      s"retired_late_class_$name" -> timeline.io.retiredByClass(cls)
    })
    for (cls <- Seq(0, 1, 2)) {
      val samples = timeline.io.samples.zip(timeline.io.retire).map { case (sample, retire) =>
        sample.valid && retire.valid && sample.fuClass === cls.U
      }
      val prefix = PipelinePerformance.classes(cls)
      PerformanceAnalysis.observe(s"pipeline_$prefix", Seq(
        "retired" -> PopCount(timeline.io.samples.zip(timeline.io.retire).map { case (s, r) =>
          s.observed && r.valid && s.fuClass === cls.U }),
        "complete" -> PopCount(samples),
        "born_in_window" -> PopCount(timeline.io.samples.zip(samples).map { case (s, valid) => valid && s.bornInWindow })
      ) ++ (0 to 8).map(state => s"head_state_${state}_cycles" ->
        (timeline.io.headWaiting && timeline.io.headClass === cls.U && timeline.io.headState === state.U).asUInt))
      for ((name, index) <- PipelinePerformance.latencyNames.zipWithIndex) {
        val values = timeline.io.samples.zip(samples).map { case (sample, valid) =>
          val value = Wire(Valid(UInt(32.W)))
          value.valid := valid
          value.bits := sample.latencies(index)
          value
        }
        PerformanceAnalysis.histogram(s"hist_pipeline_${prefix}_$name", values, PipelinePerformance.latencyBins)
      }
    }
  }

  dontTouch(rob.io.wb_res)

  // ========== 10. 提交阶段 (Commit) ==========
  // ROB 提交信号连接到 Rename（用于释放物理寄存器）
  for (i <- 0 until ssParams.commitWidth) {
    rename.io.commit(i).valid := rob.io.commit(i).valid 
    rename.io.commit(i).bits.ldst := rob.io.commit(i).ldest
    rename.io.commit(i).bits.old_pdst := rob.io.commit(i).oldPdest
    rename.io.commit(i).bits.pdst := rob.io.commit(i).pdest
    rename.io.commit(i).bits.is_branch := rob.io.commit(i).is_br
    rename.io.commit(i).bits.rfWen := rob.io.commit(i).rfWen
    rename.io.commit(i).bits.is_walk := rob.io.commit(i).is_walk
    rename.io.commit(i).bits.has_snapshot := rob.io.commit(i).has_snapshot
  }
  
  // ========== Task 9: ROB 提交信号连接到 LSU ==========
  lsuModule.io.commit <> rob.io.commit
  lsuModule.io.commit.zip(rob.io.commit).map{case (a,b) => a.valid := b.valid && !b.is_walk}
  lsuModule.io.robHead := rob.io.headPtr

  // ========== 11. 控制信号连接 ==========
  // flush 信号
  rename.io.flush := backendRedirect.valid

  io.toFrontend.holdFetch := fenceActive
  io.toFrontend.fencei := false.B

  // Fence-like ops must actively drain the store buffer; otherwise a quiet
  // sbuffer can stay non-empty forever and block storeDrainEmpty.
  lsuModule.io.flushSb := fenceActive && (fenceReqReg.isFence || fenceReqReg.isFenceI || fenceReqReg.isSfence)

  when (!fenceActive && rob.io.fenceReq.valid) {
    fenceActive := true.B
    fenceDrained := false.B
    fenceReqReg := rob.io.fenceReq.bits
  }

  // Record drain completion before publishing fenceDone/invalidations.
  // This separates SBuffer empty from ROB redirect and frontend controls.
  // The fence remains at the ROB head and holdFetch stays asserted until
  // the following cycle issues the action and completes this fence.
  when (fenceActive && !fenceDrained && lsuModule.io.storeDrainEmpty) {
    fenceDrained := true.B
  }

  when (fenceActive && fenceDrained) {
    when (fenceReqReg.isSfence) {
      io.sfence.valid := true.B
      io.sfence.bits := fenceReqReg.sfence
      fenceDone := true.B
    }
    when (fenceReqReg.isFence) {
      fenceDone := true.B
    }
    when (fenceReqReg.isFenceI) {
      io.toFrontend.fencei := true.B
      io.fencei := true.B
      fenceDone := true.B
    }
  }

  when (fenceDone) {
    fenceActive := false.B
    fenceDrained := false.B
    fenceReqReg := 0.U.asTypeOf(new FenceReq)
  }
  dataPath.io.redirect := backendRedirect
  
  // ========== Task 9: 连接 LSU 的 flush 信号 ==========

  
  // redirect 信号
  // val redirect = rob.io.flush  // 简化：flush 即为 redirect
  rename.io.redirect := backendRedirect
  io.toFrontend.redirect := backendRedirect

  // 一个ftq 块会包含多条指令，需要等那些指令都提交了之后才能够把ftq块清除
  io.toFrontend.commit <> rob.io.commit

for (i <- 0 until ssParams.commitWidth) {
  io.toFrontend.commit(i).valid := rob.io.commit(i).valid && !rob.io.commit(i).is_walk
}

  dontTouch(lsuModule.io.dmem)



  // ========== 12. 发射队列控制信号 ==========
  // 连接写回信号到发射队列（用于唤醒等待的指令）
  val issueQueueWbReqs = Wire(Vec(ssParams.writebackWidth, Valid(new ExuOutBundle)))

  issueQueueWbReqs := completedWbReqs
  issueQueueWbReqs.zip(completedWbReqs).map{case (a,b) => a.valid := b.valid && b.bits.rfWen && b.bits.uop.ldst =/= 0.U}
  
  for (i <- 0 until ssParams.issueParams.length) {
    issueQueues(i).io.FromWriteBack <> issueQueueWbReqs
    issueQueues(i).io.FromFastWakeup <> fastAluWakeups
    issueQueues(i).io.redirect := backendRedirect
    dontTouch(issueQueues(i).io.redirect)
  }
  
  // ========== Task 9: 连接 LSU 的外部接口 ==========
  
  // 连接 TLB 接口
  io.tlb <> lsuModule.io.tlb

  val debugCommitValid = rob.io.commit.map(c => c.valid && !c.is_walk).reduce(_ || _)
  val debugCommitPc = WireDefault(0.U(64.W))
  for (i <- 0 until ssParams.commitWidth) {
    when (rob.io.commit(i).valid && !rob.io.commit(i).is_walk) {
      debugCommitPc := Cat(
        Fill(64 - ssParams.vaddrBitsExtended, rob.io.commit(i).pc(ssParams.vaddrBitsExtended - 1)),
        rob.io.commit(i).pc
      )
    }
  }
  io.debug.commitValid := debugCommitValid
  io.debug.commitPc := debugCommitPc
  io.debug.load := lsuModule.debug
  io.debug.robHead := rob.io.debug
  io.debug.store := lsuModule.storeDebug
  io.debug.issue := issueQueues(intIqIdx).io.debug
  if (mguUnits.nonEmpty) {
    io.debug.mgu := mguUnits.head.debug
  } else {
    io.debug.mgu := 0.U.asTypeOf(new MguDebugSignals)
  }
  


}

/**
 * Backend 工厂方法
 */
object Backend {
  def apply()(implicit p: Parameters): Backend = new Backend()
}
