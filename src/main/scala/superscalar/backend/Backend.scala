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
import superscalar.{BranchPredictionPerfEvents, FtqToBackendIO, BackendToFrontendIO}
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
    val from_frontend = Flipped(new FtqToBackendIO)  // 从前端接收指令
    val to_frontend = new BackendToFrontendIO        // 向前端发送重定向信号

    // ========== 内存接口 ==========
    // TLB 接口（连接到 LSU）
    val tlb = Vec(backendParams.numLsuExu * 2 + 1, new TLBReq)

    // DCache 接口（连接到 LSU）
    val dmem = new TLBundle(SSTileLink.dmemBundleParams(ssParams.idBits))
    val uncache_mem = new TLBundle(SSTileLink.uncacheBundleParams(1))
    val hart_id = Input(UInt(ssParams.xlen.W))
    val interrupts = Input(new freechips.rocketchip.tile.TileInterrupts)
    val time = Input(Valid(UInt(ssParams.xlen.W)))
    val mmu_csr = Output(new MmuCsrContext)
    val sfence = Output(Valid(new SfenceReq))
    val fencei = Output(Bool())
    val tlb_wakeup = Input(Valid(new TLBWakeup))
    val branch_prediction_perf = Output(new BranchPredictionPerfEvents)
    val debug = Output(new BackendDebugSignals)
  })


  // ========== 1. 指令译码模块 (Decode) ==========
  val decode = Module(new Decode)

  val rename = Module(new Rename)

  val dispatch = Module(new Dispatch)

  val issue_queues = ssParams.issueParams.map { iqParam =>
    Module(new StaticIssueQueue(iqParam))
  }


  val data_path = Module(new DataPath)

  val alu_units = Seq.fill(backendParams.numAluExu)(Module(new AluUnit))
  val bru_units = Seq.fill(backendParams.numBruExu)(Module(new BruUnit))
  val bru_writebacks = bru_units.map(_.io.write_back)
  val agu_units = Seq.fill(backendParams.numLsuExu)(Module(new AguUnit))  // 使用 numLsuExu
  val csr_units = Seq.fill(backendParams.numCsrExu)(Module(new CsrUnit))
  val mgu_units = Seq.fill(backendParams.numMguExu)(Module(new MguUnit))

  val branch_prediction_perf = WireInit(BranchPredictionPerfEvents.zero)
  branch_prediction_perf.cfi_resolved := PopCount(bru_units.map(_.io.branch_prediction_perf.cfi_resolved =/= 0.U))
  branch_prediction_perf.conditional_resolved := PopCount(bru_units.map(_.io.branch_prediction_perf.conditional_resolved =/= 0.U))
  branch_prediction_perf.direction_mispredicts := PopCount(bru_units.map(_.io.branch_prediction_perf.direction_mispredicts =/= 0.U))
  branch_prediction_perf.target_mispredicts := PopCount(bru_units.map(_.io.branch_prediction_perf.target_mispredicts =/= 0.U))
  branch_prediction_perf.total_mispredicts := PopCount(bru_units.map(_.io.branch_prediction_perf.total_mispredicts =/= 0.U))
  branch_prediction_perf.correct_predictions := PopCount(bru_units.map(_.io.branch_prediction_perf.correct_predictions =/= 0.U))
  branch_prediction_perf.conditional_direction_correct :=
    PopCount(bru_units.map(_.io.branch_prediction_perf.conditional_direction_correct =/= 0.U))
  io.branch_prediction_perf := branch_prediction_perf

  require(backendParams.numCsrExu == 1, "CSRFile is now embedded in CsrUnit and currently requires exactly one CSR execution unit")

  val rob = Module(new Rob)

  // ========== LSU 模块 ==========
  val lsu_module = Module(new LSU)

  // ========== flush 信号（提前定义以供后续使用） ==========
  val flush = rob.io.flush
  val fence_req_reg = RegInit(0.U.asTypeOf(new FenceReq))
  val fence_active = RegInit(false.B)
  val fence_drained = RegInit(false.B)
  val fence_done = WireInit(false.B)

  val rob_wb_reqs = Wire(Vec(ssParams.writebackWidth, Valid(new ExuOutBundle)))
  val completed_wb_reqs = Wire(Vec(ssParams.writebackWidth, Valid(new ExuOutBundle)))

  // 检测是否有分支预测错误
  val redirects = WireInit(VecInit(Seq.fill(backendParams.numBruExu + backendParams.numStorePipe)(0.U.asTypeOf(Valid(new RedirectBundle())))))


  // 扫描所有写回数据，找到分支预测错误
  // BRU 的 redirect 已经包含了完整信息（ftqPtr、cfi_idx 等）
  for (w <- 0 until backendParams.numBruExu) {
    redirects(w) := bru_units(w).io.redirect_candidate
  }

  for (w <- 0 until backendParams.numStorePipe) {
    redirects(backendParams.numBruExu + w).valid := lsu_module.io.lsu_redirect(w).valid
    redirects(backendParams.numBruExu + w).bits := lsu_module.io.lsu_redirect(w).bits
  }

  // 找到最早的分支预测错误（rob_idx 最小的，即最老的）
  val has_external_redirect = redirects.map(_.valid).reduce(_ || _)
  val oldest_redirect_oh = RedirectBundle.selectOldestRedirect(redirects)
  val oldest_external_redirect = WireInit(0.U.asTypeOf(Valid(new RedirectBundle)))
  when (has_external_redirect) {
    oldest_external_redirect := Mux1H(oldest_redirect_oh, redirects)
  }

  val backend_redirect = WireInit(0.U.asTypeOf(Valid(new RedirectBundle)))
  backend_redirect := oldest_external_redirect

  when (rob.io.local_redirect.valid) {
    backend_redirect := rob.io.local_redirect
  }

  bru_units.foreach(_.io.redirect := backend_redirect)

  dontTouch(oldest_external_redirect)


  io.dmem <> lsu_module.io.dmem
  io.uncache_mem <> lsu_module.io.uncache_mem
  lsu_module.io.tlb_wakeup := io.tlb_wakeup

  lsu_module.io.redirect <> RegNext(backend_redirect, 0.U.asTypeOf(backend_redirect))
  lsu_module.io.maintenance.req.valid := false.B
  lsu_module.io.maintenance.req.bits.clean_invalidate := false.B


  // 连接前端到译码
  // 这里不用插入寄存器，因为已经有队列插在里面了
  decode.io.from_frontend <> io.from_frontend


  // 打拍操作
  // 这个stall 应该是给 decode , ibuffer ready用的 ，

  // 这个其实写里面也行，后面再看

  // 因为有可以存在有valid 已经握手了，握手了的下一个cycle 就mask掉
  val decode2rename_masks = RegInit(VecInit(Seq.fill(ssParams.decodeWidth)(false.B)))

  val decode2rename_stalls = decode.io.to_rename.zipWithIndex.map { case (t, idx) => (t.valid && decode2rename_masks(idx)) && !t.ready}.scanLeft(false.B)(_ || _).tail

  val decode2rename_stall = decode2rename_stalls.last

  decode2rename_masks.zipWithIndex.map{ case (mask, i) =>
    when(!decode2rename_stall) {mask := false.B} // 或者也可以通过没有stall了
    .elsewhen(decode.io.to_rename(i).fire) {mask := true.B}
  }
  // 给ibuf 的 ready 加一个条件
  (0 until ssParams.decodeWidth).map { i =>
    io.from_frontend.ibuf(i).ready := decode.io.from_frontend.ibuf(i).ready && !decode2rename_stall
  }

  (0 until ssParams.decodeWidth).map { i =>
    val fire0 = decode.io.to_rename(i).fire && !decode2rename_masks(i) && !decode2rename_stalls(i)
    // t1_ready := t1_fire || !t1_valid , 如果t1_valid 为 false 的话,那没影响，下一拍还是false,
    // 所以在清零的时候，可以使用t1_ready 来代替 t1_fire
    // val fire1 = rename.io.fromDecode(i).ready
    val fire1 = rename.io.t0_fires(i) // TODO: 先这样应付一下
    val valid1 = generatePipeControl(fire0, fire1, backend_redirect.valid, backend_redirect.valid)
    rename.io.from_decode(i).valid := valid1
    rename.io.from_decode(i).bits := RegEnable(decode.io.to_rename(i).bits, fire0)
    decode.io.to_rename(i).ready := rename.io.from_decode(i).ready
  }

  val write_back_reqs = Wire(Vec(backendParams.numExu, Valid(new datapath.WriteBackReqBundle)))

  val writeback_busytable = Wire(Vec(backendParams.numExu,Valid(new BusyTableWbReq)))

  writeback_busytable.zipWithIndex.map{ case (wb, i) =>
    // Match DataPath's final RF write-port stage. A new redirect may cancel
    // notification of a pending speculative write without gating the RF port.
    val source = write_back_reqs(i)
    val accepted = source.valid && !source.bits.rob_ptr.needFlush(backend_redirect)
    val pending_valid = RegNext(accepted, false.B)
    val pending_bits = RegEnable(source.bits, accepted)
    wb.valid := pending_valid && !pending_bits.rob_ptr.needFlush(backend_redirect)
    wb.bits.pdest := pending_bits.pdest
  }

  rename.io.commit <> DontCare
  rename.io.writeback <> writeback_busytable
  rename.io.from_dispatch <> dispatch.io.to_rename

  // ==========  指令分发模块 (Dispatch) ==========

  // 连接重命名到分发
  // dispatch 和 rename 的 第二个cycle 之间我是没有pipeline的
  dispatch.io.from_rename <> rename.io.to_dispatch

  // ==========  发射队列 (Issue Queues) ==========
  // 根据 issueParams 创建多个发射队列


  // 连接分发到发射队列
  for (i <- 0 until ssParams.issueParams.length) {
    issue_queues(i).io.dis_uops <> dispatch.io.to_issue(i)
    dispatch.io.from_issue(i) <> issue_queues(i).io.free_entries
  }

  dispatch.io.to_lsu <> lsu_module.io.allocate
  dispatch.io.from_lsu <> lsu_module.io.todispatch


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
    issue_port: DecoupledIO[MicroOp],
    data_path_port: DecoupledIO[MicroOp],
    oldest_redirect: ValidIO[RedirectBundle],
    flush_feedback: Valid[MicroOp]
  ): Unit = {
    val flush0 = issue_port.bits.rob_ptr.needFlush(oldest_redirect)
    val flush1 = data_path_port.bits.rob_ptr.needFlush(oldest_redirect)

    val fire0 = issue_port.fire && !flush0
    val fire1 = data_path_port.ready && !flush1
    val valid1 = generatePipeControl(fire0, fire1, flush1)

    issue_port.ready := data_path_port.ready || !valid1
    data_path_port.valid := valid1
    data_path_port.bits := RegEnable(issue_port.bits, fire0)
    flush_feedback.valid := valid1 && flush1
    flush_feedback.bits := data_path_port.bits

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
        issue_port = issue_queues(i).io.iss_uops(j),
        data_path_port = data_path.io.from_issue_queues(i)(j),
        oldest_redirect = backend_redirect,
        flush_feedback = issue_queues(i).io.issue_kill(j)
      )
    }
  }


  // 连接 DataPath 到执行单元
  // ALU 执行单元连接
  val intIqIdx = ssParams.issueParams.indexWhere(_.iqType == IQ_INT)
  val intQueueIssueWidth = ssParams.issueParams(intIqIdx).issueWidth
  val fast_alu_wakeups = Wire(Vec(backendParams.numAluExu, Valid(new FastWakeupMeta)))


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
    exu_req_io: DecoupledIO[exu.RegisterReadResp],
    exu_fu_type_io: Vec[Bool],
    // exuFlushIO: Bool,
    data_path_port: DecoupledIO[regfile.RegisterReadResp],
    issueQueueIdx: Int,
    issueQueuePortIdx: Int,
    oldest_redirect: ValidIO[RedirectBundle],
    fast_wakeup: Option[Valid[FastWakeupMeta]] = None,
    fastWakeupProducerId: Int = 0
  ): Unit = {
    if (ssParams.issueParams(issueQueueIdx).iqType == IQ_MEM) {
      MemRegisterReadStage.connect(data_path_port, exu_req_io, oldest_redirect)
    } else {
      val flush0 = data_path_port.bits.uop.rob_ptr.needFlush(oldest_redirect)
      val flush1 = exu_req_io.bits.uop.rob_ptr.needFlush(oldest_redirect)

      val fire0 = data_path_port.fire && !flush0
      val fire1 = data_path_port.ready && !flush1

      val valid1 = generatePipeControl(fire0, fire1, flush1)

      fast_wakeup.foreach { wakeup =>
        val uop = data_path_port.bits.uop
        wakeup.valid := fire0 && uop.dst_rtype =/= RT_X && uop.ldst =/= 0.U
        wakeup.bits.pdest := uop.pdst
        wakeup.bits.producer_id := fastWakeupProducerId.U
        wakeup.bits.rob_ptr := uop.rob_ptr
      }

      dontTouch(flush0)
      dontTouch(flush1)
      dontTouch(valid1)
      dontTouch(fire0)
      dontTouch(fire1)

      exu_req_io.valid := valid1
      exu_req_io.bits := RegEnable(data_path_port.bits, fire0)
      data_path_port.ready := exu_req_io.ready || !valid1
    }
    issue_queues(issueQueueIdx).io.fu_types(issueQueuePortIdx) := exu_fu_type_io
    // exuFlushIO := flush1
  }


  // ALU 执行单元连接
  for (i <- 0 until backendParams.numAluExu) {
    connectExeUnit(
      exu_req_io = alu_units(i).io.req,
      exu_fu_type_io = alu_units(i).io.fu_type,
      // exuFlushIO = aluUnits(i).io.flush,
      data_path_port = data_path.io.to_exe_units(intIqIdx)(i),
      issueQueueIdx = intIqIdx,
      issueQueuePortIdx = i,
      oldest_redirect = backend_redirect,
      fast_wakeup = Some(fast_alu_wakeups(i)),
      fastWakeupProducerId = i
    )
  }

  // BRU 执行单元连接 - 使用 INT 队列的后 numBruExu 个端口
  val bruPortOffset = backendParams.numAluExu
  for (i <- 0 until backendParams.numBruExu) {
    val portIdx = bruPortOffset + i
    connectExeUnit(
      exu_req_io = bru_units(i).io.req,
      exu_fu_type_io = bru_units(i).io.fu_type,
      // exuFlushIO = bruUnits(i).io.flush,
      data_path_port = data_path.io.to_exe_units(intIqIdx)(portIdx),
      issueQueueIdx = intIqIdx,
      issueQueuePortIdx = portIdx,
      oldest_redirect = backend_redirect
    )
  }

  // CSR 执行单元连接 - 复用 INT 队列的额外端口
  val csrPortOffset = bruPortOffset + backendParams.numBruExu
  for (i <- 0 until backendParams.numCsrExu) {
    val portIdx = csrPortOffset + i
    connectExeUnit(
      exu_req_io = csr_units(i).io.req,
      exu_fu_type_io = csr_units(i).io.fu_type,
      data_path_port = data_path.io.to_exe_units(intIqIdx)(portIdx),
      issueQueueIdx = intIqIdx,
      issueQueuePortIdx = portIdx,
      oldest_redirect = backend_redirect
    )
  }

  val mguPortOffset = csrPortOffset + backendParams.numCsrExu
  for (i <- 0 until backendParams.numMguExu) {
    val portIdx = mguPortOffset + i
    connectExeUnit(
      exu_req_io = mgu_units(i).io.req,
      exu_fu_type_io = mgu_units(i).io.fu_type,
      data_path_port = data_path.io.to_exe_units(intIqIdx)(portIdx),
      issueQueueIdx = intIqIdx,
      issueQueuePortIdx = portIdx,
      oldest_redirect = backend_redirect
    )
    mgu_units(i).io.redirect <> backend_redirect
  }


  // AGU 执行单元连接
  val aguIqIdx = ssParams.issueParams.indexWhere(_.iqType == IQ_MEM)
  for (i <- 0 until backendParams.numLsuExu) {
    connectExeUnit(
      exu_req_io = agu_units(i).io.req,
      exu_fu_type_io = agu_units(i).io.fu_type,
      // exuFlushIO = aguUnits(i).io.flush,
      data_path_port = data_path.io.to_exe_units(aguIqIdx)(i),
      issueQueueIdx = aguIqIdx,
      issueQueuePortIdx = i,
      oldest_redirect = backend_redirect
    )

    // ========== Task 9: 连接 AGU 到 LSU ==========
    // 根据访存类型（Load/Store）将请求路由到 LSU
    lsu_module.io.mem_req(i).valid := agu_units(i).io.mem_req.valid
    lsu_module.io.mem_req(i).bits := agu_units(i).io.mem_req.bits
    agu_units(i).io.mem_req.ready := lsu_module.io.mem_req(i).ready
  }


  // TODO: 先这样写
  // lsuModule.io.writeBack.map(_.ready := true.B)

  // ==========  写回网络 (WriteBack) ==========
  // 聚合所有执行单元的写回请求

  // ALU 写回
  for (i <- 0 until backendParams.numAluExu) {
    write_back_reqs(i).valid := alu_units(i).io.write_back.valid  && alu_units(i).io.write_back.bits.uop.dst_rtype =/= RT_X && alu_units(i).io.write_back.bits.uop.ldst =/= 0.U
    write_back_reqs(i).bits.pdest := alu_units(i).io.write_back.bits.uop.pdst
    write_back_reqs(i).bits.data := alu_units(i).io.write_back.bits.data
    write_back_reqs(i).bits.debug_pc := alu_units(i).io.write_back.bits.debug_pc
    write_back_reqs(i).bits.rob_ptr := alu_units(i).io.write_back.bits.rob_ptr
  }

  // BRU 写回
  val bruOffset = backendParams.numAluExu
  for (i <- 0 until backendParams.numBruExu) {
    write_back_reqs(bruOffset + i).valid := bru_writebacks(i).valid && bru_writebacks(i).bits.uop.dst_rtype =/= RT_X && bru_writebacks(i).bits.uop.ldst =/= 0.U
    write_back_reqs(bruOffset + i).bits.pdest := bru_writebacks(i).bits.uop.pdst
    write_back_reqs(bruOffset + i).bits.data := bru_writebacks(i).bits.data
    write_back_reqs(bruOffset + i).bits.debug_pc := bru_writebacks(i).bits.debug_pc
    write_back_reqs(bruOffset + i).bits.rob_ptr := bru_writebacks(i).bits.rob_ptr
  }

  // ==========  LSU Load 写回 ==========
  // LSU Load 写回到 DataPath（Load 指令的数据返回）
  val lsuLoadOffset = backendParams.numAluExu + backendParams.numBruExu
  for (i <- 0 until backendParams.numLsuExu) {
    // 检查是否有足够的写回端口
    if (lsuLoadOffset + i < ssParams.writebackWidth) {
      write_back_reqs(lsuLoadOffset + i).valid := lsu_module.io.write_back(i).valid &&
        (lsu_module.io.write_back(i).bits.uop.uses_ldq || lsu_module.io.write_back(i).bits.uop.is_atomic) &&
        lsu_module.io.write_back(i).bits.uop.ldst =/= 0.U
      write_back_reqs(lsuLoadOffset + i).bits.pdest := lsu_module.io.write_back(i).bits.uop.pdst
      write_back_reqs(lsuLoadOffset + i).bits.data := lsu_module.io.write_back(i).bits.data
      write_back_reqs(lsuLoadOffset + i).bits.debug_pc := lsu_module.io.write_back(i).bits.debug_pc
      write_back_reqs(lsuLoadOffset + i).bits.rob_ptr := lsu_module.io.write_back(i).bits.rob_ptr
    }
  }

  // CSR 写回到 DataPath
  val csrOffset = lsuLoadOffset + backendParams.numLsuExu
  for (i <- 0 until backendParams.numCsrExu) {
    write_back_reqs(csrOffset + i).valid := csr_units(i).io.write_back.valid && csr_units(i).io.write_back.bits.uop.dst_rtype =/= RT_X&& csr_units(i).io.write_back.bits.uop.ldst =/= 0.U
    write_back_reqs(csrOffset + i).bits.pdest := csr_units(i).io.write_back.bits.uop.pdst
    write_back_reqs(csrOffset + i).bits.data := csr_units(i).io.write_back.bits.data
    write_back_reqs(csrOffset + i).bits.debug_pc := csr_units(i).io.write_back.bits.debug_pc
    write_back_reqs(csrOffset + i).bits.rob_ptr := csr_units(i).io.write_back.bits.rob_ptr
  }

  val mguOffset = csrOffset + backendParams.numCsrExu
  for (i <- 0 until backendParams.numMguExu) {
    write_back_reqs(mguOffset + i).valid := mgu_units(i).io.write_back.valid && mgu_units(i).io.write_back.bits.uop.dst_rtype =/= RT_X && mgu_units(i).io.write_back.bits.uop.ldst =/= 0.U
    write_back_reqs(mguOffset + i).bits.pdest := mgu_units(i).io.write_back.bits.uop.pdst
    write_back_reqs(mguOffset + i).bits.data := mgu_units(i).io.write_back.bits.data
    write_back_reqs(mguOffset + i).bits.debug_pc := mgu_units(i).io.write_back.bits.debug_pc
    write_back_reqs(mguOffset + i).bits.rob_ptr := mgu_units(i).io.write_back.bits.rob_ptr
  }



  // 连接写回到 DataPath
  data_path.io.write_back <> write_back_reqs

  // ========== 8. CSR 执行单元 ==========
  // CSRFile 已下沉到 CsrUnit 内部，后端只保留 ROB 与 CsrUnit 的精确异常接口。
  csr_units.head.io.trap := rob.io.trap
  csr_units.head.io.trap_return := rob.io.trap_return
  csr_units.head.io.trap_return_mode := rob.io.trap_return_mode
  csr_units.head.io.hart_id := io.hart_id
  csr_units.head.io.interrupts := io.interrupts
  csr_units.head.io.time := io.time

  // ========== 9. 重排序缓冲 (ROB) ==========

  dispatch.io.robptr := rob.io.robptr

  // 连接分发到 ROB
  rob.io.from_dispatch <> dispatch.io.to_rob

  rob.io.to_dispatch <> dispatch.io.from_rob
  rename.io.from_rob.can_alloc := rob.io.to_dispatch.can_alloc

  rob.io.arch_reg_map := rename.io.arch_reg_map

  rob.io.redirect <> oldest_external_redirect
  rob.io.trap_target := csr_units.head.io.trap_target
  rob.io.trap_return_target := csr_units.head.io.trap_return_target
  rob.io.interrupt := csr_units.head.io.interrupt
  rob.io.wfi_wake := csr_units.head.io.wfi_wake
  rob.io.fence_done := fence_done

  // TODO: 目前有快照就是选择快照，没快照就是选择deqptr
  rob.io.snapshot_resp <> rename.io.snapshot_resp

  data_path.io.arch_reg_read <> rob.io.arch_reg_read
  if (ssParams.enableDifftest) {
    data_path.io.commit_reg_read.get <> rob.io.commit_reg_read.get
  }

  val commit_count = PopCount(rob.io.commit.map(i => i.valid && !i.is_walk))
  csr_units.head.io.commit_count := commit_count
  superscalar.perf.PerformanceAnalysis.observe("core", Seq(
    "cycles" -> 1.U(1.W),
    "retired_instructions" -> commit_count,
    "retire_idle_cycles" -> (commit_count === 0.U).asUInt,
    "retire_full_cycles" -> (commit_count === ssParams.commitWidth.U).asUInt,
    "frontend_empty_cycles" -> (!io.from_frontend.ibuf.map(_.valid).reduce(_ || _)).asUInt,
    "frontend_backpressured_cycles" -> io.from_frontend.ibuf.map(x => x.valid && !x.ready).reduce(_ || _).asUInt,
    "frontend_accepted_slots" -> PopCount(io.from_frontend.ibuf.map(_.fire))
  ))
  io.mmu_csr := csr_units.head.io.mmu_csr
  io.sfence.valid := false.B
  io.sfence.bits := 0.U.asTypeOf(new SfenceReq)
  io.fencei := false.B

  // 连接执行单元到 ROB（用于标记指令完成）


  // 聚合所有执行单元的 ROB 写回请求
  // 初始化所有写回请求为无效
  for (i <- 0 until ssParams.writebackWidth) {
    rob_wb_reqs(i).valid := false.B
    rob_wb_reqs(i).bits := DontCare
  }

  // ALU 写回到 ROB
  for (i <- 0 until backendParams.numAluExu) {
    rob_wb_reqs(i) <> alu_units(i).io.write_back
  }

  // BRU 写回到 ROB
  for (i <- 0 until backendParams.numBruExu) {
    val wbIdx = i + backendParams.numAluExu
    rob_wb_reqs(wbIdx) <> bru_writebacks(i)
  }

  // LSU Load 写回到 ROB
  val lsuLoadWbOffset = backendParams.numAluExu + backendParams.numBruExu
  for (i <- 0 until backendParams.numLsuExu) {
    val wbIdx = lsuLoadWbOffset + i
    if (wbIdx < ssParams.writebackWidth) {
      rob_wb_reqs(wbIdx) <> lsu_module.io.write_back(i)
    }
  }

  // CSR 写回到 ROB（如果还有剩余写回端口）
  val csrRobWbOffset = lsuLoadWbOffset + backendParams.numLsuExu
  for (i <- 0 until backendParams.numCsrExu) {
    val wbIdx = csrRobWbOffset + i
    if (wbIdx < ssParams.writebackWidth) {
      rob_wb_reqs(wbIdx) <> csr_units(i).io.write_back
    }
  }
  val mguRobWbOffset = csrRobWbOffset + backendParams.numCsrExu
  for (i <- 0 until backendParams.numMguExu) {
    val wbIdx = mguRobWbOffset + i
    if (wbIdx < ssParams.writebackWidth) {
      rob_wb_reqs(wbIdx) <> mgu_units(i).io.write_back
    }
  }


  // RF writes now take one extra cycle. Publish completion and IQ wakeup in
  // that same stage, so commit and dependent reads cannot outrun the RF write.
  // Check both capture-time and resident-time redirects on the control path.
  for (i <- 0 until ssParams.writebackWidth) {
    val source = rob_wb_reqs(i)
    val accepted = source.valid && !source.bits.rob_ptr.needFlush(backend_redirect)
    val pending_valid = RegNext(accepted, false.B)
    val pending_bits = RegEnable(source.bits, accepted)
    completed_wb_reqs(i).valid := pending_valid && !pending_bits.rob_ptr.needFlush(backend_redirect)
    completed_wb_reqs(i).bits := pending_bits
  }

  rob.io.wb_res <> completed_wb_reqs

  if (p(superscalar.perf.PerformanceAnalysisEnabledKey)) {
    import superscalar.perf._
    val iq_ready = ssParams.issueParams.map { params =>
      val events = WireDefault(0.U.asTypeOf(Vec(params.numEntries, Valid(new PipelineObservation))))
      chisel3.util.experimental.BoringUtils.addSink(events, PipelinePerformance.readyName + params.iqType,
        disableDedup = true)
      events.toSeq
    }.flatten
    def observation(valid: Bool, ptr: RobPtr): Valid[PipelineObservation] = {
      val event = Wire(Valid(new PipelineObservation))
      event.valid := valid && !ptr.needFlush(backend_redirect)
      event.bits.rob_ptr := ptr
      event
    }
    val selected = issue_queues.flatMap(_.io.iss_uops.map(port => observation(port.valid, port.bits.rob_ptr)))
    val iq_accepted = issue_queues.flatMap(_.io.iss_uops.map(port => observation(port.fire, port.bits.rob_ptr)))
    // DataPath's output handshake is the RF/bypass-response acceptance boundary.
    val rf_accepted = data_path.io.to_exe_units.flatMap(_.map(port => observation(port.fire, port.bits.uop.rob_ptr)))
    val exu_requests = alu_units.map(_.io.req) ++ bru_units.map(_.io.req) ++
      agu_units.map(_.io.req) ++ csr_units.map(_.io.req) ++ mgu_units.map(_.io.req)
    val exu_accepted = exu_requests.map(port => observation(port.fire, port.bits.uop.rob_ptr))
    val results = rob_wb_reqs.map(port => observation(port.valid, port.bits.rob_ptr))
    val completions = completed_wb_reqs.map(port => observation(port.valid, port.bits.rob_ptr))
    val stages = Seq(iq_ready, selected, iq_accepted, rf_accepted, exu_accepted, results, completions)
    val timeline = Module(new PipelineTimeline(stages.map(_.size)))
    val control = WireDefault(0.U.asTypeOf(new PerformanceWindowControl))
    chisel3.util.experimental.BoringUtils.addSink(control, PerformanceAnalysis.controlName, disableDedup = true)
    timeline.io.control := control
    timeline.io.redirect := backend_redirect
    timeline.io.head := rob.io.head_ptr
    timeline.io.head_waiting := rob.io.debug.flags(3) && !rob.io.debug.flags(2) &&
      !rob.io.debug.flags(6, 4).orR
    for ((port, index) <- dispatch.io.to_rob.zipWithIndex) {
      timeline.io.allocate(index).valid := port.valid
      timeline.io.allocate(index).bits.rob_ptr := port.bits.rob_ptr
      timeline.io.allocate(index).bits.fu_class := PipelinePerformance.fuClass(port.bits)
    }
    stages.zipWithIndex.foreach { case (events, index) =>
      timeline.io.stages(index).zip(events).foreach { case (port, event) => port := event }
    }
    for ((port, index) <- rob.io.commit.zipWithIndex) {
      timeline.io.retire(index).valid := port.valid && !port.is_walk
      timeline.io.retire(index).bits.rob_ptr := port.rob_ptr
    }
    PerformanceAnalysis.observeWide("pipeline_integrity", Seq(
      "retired" -> PopCount(rob.io.commit.map(c => c.valid && !c.is_walk)),
      "observed_retired" -> PopCount(timeline.io.samples.map(_.observed)),
      "complete_retired" -> PopCount(timeline.io.samples.map(_.valid)),
      "unmatched_events" -> timeline.io.unmatched_events,
      "cancelled_late_events" -> timeline.io.cancelled_late_events,
      "retired_late_events" -> timeline.io.retired_late_events,
      "allocation_overlaps" -> timeline.io.allocation_overlaps
    ) ++ PipelinePerformance.stageNames.zipWithIndex.flatMap { case (name, stage) => Seq(
      s"unmatched_$name" -> timeline.io.unmatched_by_stage(stage),
      s"cancelled_late_$name" -> timeline.io.cancelled_by_stage(stage),
      s"retired_late_$name" -> timeline.io.retired_by_stage(stage))
    } ++ PipelinePerformance.classes.zipWithIndex.map { case (name, cls) =>
      s"retired_late_class_$name" -> timeline.io.retired_by_class(cls)
    })
    for (cls <- Seq(0, 1, 2)) {
      val samples = timeline.io.samples.zip(timeline.io.retire).map { case (sample, retire) =>
        sample.valid && retire.valid && sample.fu_class === cls.U
      }
      val prefix = PipelinePerformance.classes(cls)
      PerformanceAnalysis.observe(s"pipeline_$prefix", Seq(
        "retired" -> PopCount(timeline.io.samples.zip(timeline.io.retire).map { case (s, r) =>
          s.observed && r.valid && s.fu_class === cls.U }),
        "complete" -> PopCount(samples),
        "born_in_window" -> PopCount(timeline.io.samples.zip(samples).map { case (s, valid) => valid && s.born_in_window })
      ) ++ (0 to 8).map(state => s"head_state_${state}_cycles" ->
        (timeline.io.head_waiting && timeline.io.head_class === cls.U && timeline.io.head_state === state.U).asUInt))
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
    rename.io.commit(i).bits.old_pdst := rob.io.commit(i).old_pdest
    rename.io.commit(i).bits.pdst := rob.io.commit(i).pdest
    rename.io.commit(i).bits.is_branch := rob.io.commit(i).is_br
    rename.io.commit(i).bits.rf_wen := rob.io.commit(i).rf_wen
    rename.io.commit(i).bits.is_walk := rob.io.commit(i).is_walk
    rename.io.commit(i).bits.has_snapshot := rob.io.commit(i).has_snapshot
  }

  // ========== Task 9: ROB 提交信号连接到 LSU ==========
  lsu_module.io.commit <> rob.io.commit
  lsu_module.io.commit.zip(rob.io.commit).map{case (a,b) => a.valid := b.valid && !b.is_walk}
  lsu_module.io.rob_head := rob.io.head_ptr

  // ========== 11. 控制信号连接 ==========
  // flush 信号
  rename.io.flush := backend_redirect.valid

  io.to_frontend.hold_fetch := fence_active
  io.to_frontend.fencei := false.B

  // Fence-like ops must actively drain the store buffer; otherwise a quiet
  // sbuffer can stay non-empty forever and block storeDrainEmpty.
  lsu_module.io.flush_sb := fence_active && (fence_req_reg.is_fence || fence_req_reg.is_fence_i || fence_req_reg.is_sfence)

  when (!fence_active && rob.io.fence_req.valid) {
    fence_active := true.B
    fence_drained := false.B
    fence_req_reg := rob.io.fence_req.bits
  }

  // Record drain completion before publishing fenceDone/invalidations.
  // This separates SBuffer empty from ROB redirect and frontend controls.
  // The fence remains at the ROB head and holdFetch stays asserted until
  // the following cycle issues the action and completes this fence.
  when (fence_active && !fence_drained && lsu_module.io.store_drain_empty) {
    fence_drained := true.B
  }

  when (fence_active && fence_drained) {
    when (fence_req_reg.is_sfence) {
      io.sfence.valid := true.B
      io.sfence.bits := fence_req_reg.sfence
      fence_done := true.B
    }
    when (fence_req_reg.is_fence) {
      fence_done := true.B
    }
    when (fence_req_reg.is_fence_i) {
      io.to_frontend.fencei := true.B
      io.fencei := true.B
      fence_done := true.B
    }
  }

  when (fence_done) {
    fence_active := false.B
    fence_drained := false.B
    fence_req_reg := 0.U.asTypeOf(new FenceReq)
  }
  data_path.io.redirect := backend_redirect

  // ========== Task 9: 连接 LSU 的 flush 信号 ==========


  // redirect 信号
  // val redirect = rob.io.flush  // 简化：flush 即为 redirect
  rename.io.redirect := backend_redirect
  io.to_frontend.redirect := backend_redirect

  // 一个ftq 块会包含多条指令，需要等那些指令都提交了之后才能够把ftq块清除
  io.to_frontend.commit <> rob.io.commit

for (i <- 0 until ssParams.commitWidth) {
  io.to_frontend.commit(i).valid := rob.io.commit(i).valid && !rob.io.commit(i).is_walk
}

  dontTouch(lsu_module.io.dmem)



  // ========== 12. 发射队列控制信号 ==========
  // 连接写回信号到发射队列（用于唤醒等待的指令）
  val issue_queue_wb_reqs = Wire(Vec(ssParams.writebackWidth, Valid(new ExuOutBundle)))

  issue_queue_wb_reqs := completed_wb_reqs
  issue_queue_wb_reqs.zip(completed_wb_reqs).map{case (a,b) => a.valid := b.valid && b.bits.rf_wen && b.bits.uop.ldst =/= 0.U}

  for (i <- 0 until ssParams.issueParams.length) {
    issue_queues(i).io.wb_results <> issue_queue_wb_reqs
    issue_queues(i).io.fast_wakeup <> fast_alu_wakeups
    issue_queues(i).io.redirect := backend_redirect
    dontTouch(issue_queues(i).io.redirect)
  }

  // ========== Task 9: 连接 LSU 的外部接口 ==========

  // 连接 TLB 接口
  io.tlb <> lsu_module.io.tlb

  val debug_commit_valid = rob.io.commit.map(c => c.valid && !c.is_walk).reduce(_ || _)
  val debug_commit_pc = WireDefault(0.U(64.W))
  for (i <- 0 until ssParams.commitWidth) {
    when (rob.io.commit(i).valid && !rob.io.commit(i).is_walk) {
      debug_commit_pc := Cat(
        Fill(64 - ssParams.vaddrBitsExtended, rob.io.commit(i).pc(ssParams.vaddrBitsExtended - 1)),
        rob.io.commit(i).pc
      )
    }
  }
  io.debug.commit_valid := debug_commit_valid
  io.debug.commit_pc := debug_commit_pc
  io.debug.load := lsu_module.debug
  io.debug.rob_head := rob.io.debug
  io.debug.store := lsu_module.store_debug
  io.debug.issue := issue_queues(intIqIdx).io.debug
  if (mgu_units.nonEmpty) {
    io.debug.mgu := mgu_units.head.debug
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
