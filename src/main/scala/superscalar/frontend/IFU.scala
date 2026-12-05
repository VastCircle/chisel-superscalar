package superscalar.frontend

import chisel3._
import chisel3.util._
import freechips.rocketchip.rocket.Causes
import org.chipsalliance.cde.config.Parameters
import superscalar._
import superscalar.common._
import superscalar.frontend.icache._

class IFUJalCorrection(implicit p: Parameters) extends SSBundle {
  val ftqPtr = new FtqPtr
  val cfiIdx = UInt(log2Ceil(ssParams.fetchWidth).W)
  val target = UInt(ssParams.vaddrBitsExtended.W)
  val cfiType = UInt(CFI_SZ.W)
}

class ftqRespBundle(implicit p: Parameters) extends SSBundle {
  val pcs = Vec(ssParams.fetchWidth, UInt(ssParams.vaddrBitsExtended.W))
  val ftqPtr = Vec(ssParams.fetchWidth, new FtqPtr)
  val ftqOffset = Vec(ssParams.fetchWidth, UInt(log2Ceil(ssParams.fetchWidth).W))
  val brInfo = Vec(ssParams.fetchWidth, new BranchDecodeSignals())
  val predTaken = Vec(ssParams.fetchWidth, Bool())
  val target = UInt(ssParams.vaddrBitsExtended.W)
  val jalTarget = UInt(ssParams.vaddrBitsExtended.W)
  val inst_mask = Vec(ssParams.fetchWidth, Bool())
  val correction = Valid(new IFUJalCorrection)
  // A low parcel is not yet an instruction that can retire this FTQ entry.
  val trailingHalf = Valid(new FtqPtr)
}

class toIBufferBundle(implicit p: Parameters) extends SSBundle {
  val ftqPtr = Vec(ssParams.fetchWidth, new FtqPtr)
  val pc = Vec(ssParams.fetchWidth, UInt(ssParams.xlen.W))
  val insts = Vec(ssParams.fetchWidth, UInt(32.W))
  // Instruction positions remain fetch-block halfword offsets even though
  // IBuffer compacts sparse valid slots into a FIFO.
  val isRVC = Vec(ssParams.fetchWidth, Bool())
  val ftqOffset = Vec(ssParams.fetchWidth, UInt(log2Ceil(ssParams.fetchWidth).W))
  val validMask = UInt(ssParams.fetchWidth.W)
  val predTaken = Vec(ssParams.fetchWidth, Bool())
  val predTarget = Vec(ssParams.fetchWidth, UInt(ssParams.xlen.W))
  val exception = Vec(ssParams.fetchWidth, Bool())
  val exceptionCause = Vec(ssParams.fetchWidth, UInt(16.W))
  val exceptionVaddr = Vec(ssParams.fetchWidth, UInt(ssParams.vaddrBitsExtended.W))
  val mmio = Vec(ssParams.fetchWidth, Bool())
  val crossPageIPFFix = Bool()
  val flush = Bool()
}

class IFuDebugBundle(implicit p: Parameters) extends SSBundle {
  val fetchCount = UInt(32.W)
  val cacheHits = UInt(32.W)
  val cacheMisses = UInt(32.W)
  val f0_fire = Bool()
  val f1_fire = Bool()
  val f2_fire = Bool()
  val f3_fire = Bool()
}

class IFU(implicit p: Parameters) extends SSModule()(p) {
  val io = IO(new Bundle {
    val fromFtq = Flipped(new FtqToIfuIO())
    val ftqResp = ValidIO(new ftqRespBundle)
    val fromIcache = Flipped(Decoupled(new ICacheFetchResp(ICacheConfig.fromCore(ssParams))))
    val toIcache = Decoupled(new ICacheFetchReq)
    val toIBuffer = Decoupled(new toIBufferBundle)
    val debug = Output(new IFuDebugBundle)
    val holdFetch = Input(Bool())
    val fencei = Input(Bool())
    val idle = Output(Bool())
  })

  val blockOffBits = 6
  val instBytes = 2

  def addrAlign(addr: UInt, bytes: Int): UInt = {
    Cat(addr(ssParams.vaddrBitsExtended - 1, log2Ceil(bytes)), 0.U(log2Ceil(bytes).W))
  }

  def fetchMask(addr: UInt): UInt = {
    val idx = addr(
      log2Ceil(ssParams.fetchWidth) + log2Ceil(ssParams.coreInstBytes) - 1,
      log2Ceil(ssParams.coreInstBytes)
    )
    (((1 << ssParams.fetchWidth) - 1).U << idx)(ssParams.fetchWidth - 1, 0)
  }

  def fetchAlign(addr: UInt): UInt = addrAlign(addr, ssParams.fetchBytes)

  val f0_valid, f1_valid, f2_valid, f3_valid = WireInit(false.B)
  val f0_ready, f1_ready, f2_ready, f3_ready = WireInit(false.B)
  val f0_fire, f1_fire, f2_fire, f3_fire = WireInit(false.B)
  val f0_flush, f1_flush, f2_flush, f3_flush = WireInit(false.B)

  dontTouch(f0_flush)
  dontTouch(f1_flush)
  dontTouch(f2_flush)
  dontTouch(f3_flush)
  dontTouch(f0_ready)
  dontTouch(f1_ready)
  dontTouch(f2_ready)
  dontTouch(f3_ready)
  dontTouch(f0_fire)
  dontTouch(f1_fire)
  dontTouch(f2_fire)
  dontTouch(f3_fire)

  val redirectFlush = io.fromFtq.redirect.valid || io.fencei
  val jalCorrection = WireDefault(false.B)
  val youngerFlush = redirectFlush || jalCorrection

  val currentEpoch = RegInit(0.U(8.W))
  when (youngerFlush) {
    currentEpoch := currentEpoch + 1.U
  }

  val f1_req = Reg(new ICacheFetchReq)

  /**
   * ******************************************************************************
   * IFU Stage 0 (F0): FTQ request accept + ICache request launch
   * ******************************************************************************
   */
  val f0_ftq_req = io.fromFtq.req.bits
  val f0_ptr = io.fromFtq.ftqPtr
  f0_valid := io.fromFtq.req.valid
  val f0_flush_from_bpu = io.fromFtq.flushFromBpu.shouldFlushByStage2(f0_ptr) ||
    io.fromFtq.flushFromBpu.shouldFlushByStage3(f0_ptr)

  val f1_flush_from_bpu = f1_valid && (
    io.fromFtq.flushFromBpu.shouldFlushByStage2(f1_req.ftqPtr) ||
      io.fromFtq.flushFromBpu.shouldFlushByStage3(f1_req.ftqPtr)
  )
  when (!redirectFlush) {
    assert(!f1_flush_from_bpu, "BPU correction reached an accepted IFU F1 request")
  }
  // S2 completion is independent of FTQ allocation backpressure. A newly
  // allocated block can reach F0 in its S2 cycle, but not F1. Enforce that
  // contract above instead of propagating BPU corrections through the pipe.
  f1_flush := youngerFlush

  f0_flush := youngerFlush || f0_flush_from_bpu
  f1_fire := f1_valid && !f1_flush && io.toIcache.ready
  f1_ready := !f1_valid || f1_fire || f1_flush

  // F1 owns an accepted FTQ request until the ICache accepts it. Like
  // XiangShan, FTQ advances only when F1 can advance and the ICache can launch.
  f0_ready := f1_ready && io.toIcache.ready && !io.holdFetch && !f0_flush
  io.fromFtq.req.ready := f0_ready
  f0_fire := io.fromFtq.req.fire
  val f0_accept = f0_fire && !f0_flush

  val f0_req = Wire(new ICacheFetchReq)
  f0_req.ftqPtr := f0_ptr
  f0_req.epoch := currentEpoch
  f0_req.startPC := f0_ftq_req.startPC
  f0_req.fallThroughPC := f0_ftq_req.fallThroughPC
  f0_req.fetchMask := f0_ftq_req.fetchMask
  f0_req.cfi_idx := f0_ftq_req.cfi_idx
  f0_req.predTarget := f0_ftq_req.predTarget
  f0_req.rawPredValid := f0_ftq_req.rawPredValid
  f0_req.rawPredTaken := f0_ftq_req.rawPredTaken

  io.toIcache.valid := f1_valid && !f1_flush
  io.toIcache.bits := f1_req
  assert(io.toIcache.fire === f1_fire)

  // Backend redirects cancel both stages. BPU overrides cancel only F0;
  // the FTQ rewrites and reissues the corrected entry on the next cycle.
  f1_valid := generatePipeControl(f0_fire, f1_fire, f1_flush, f0_flush)
  when (f0_accept) {
    f1_req := f0_req
  }

  /**
   * ******************************************************************************
   * IFU response stage (F2): ICache response buffer
   * ******************************************************************************
   */
  val f2_resp = Reg(new ICacheFetchResp(ICacheConfig.fromCore(ssParams)))
  val pendingHalfValid = RegInit(false.B)
  val pendingHalf = Reg(UInt(16.W))
  val pendingPC = Reg(UInt(ssParams.vaddrBitsExtended.W))
  val pendingFtqPtr = Reg(new FtqPtr)
  val pendingFtqOffset = Reg(UInt(log2Ceil(ssParams.fetchWidth).W))
  val pendingPredTaken = RegInit(false.B)
  val pendingPredTarget = Reg(UInt(ssParams.vaddrBitsExtended.W))
  val pendingRawValid = RegInit(false.B)
  val pendingRawTaken = RegInit(false.B)

  def flushedByBpu(ptr: FtqPtr): Bool =
    io.fromFtq.flushFromBpu.shouldFlushByStage2(ptr) ||
      io.fromFtq.flushFromBpu.shouldFlushByStage3(ptr)

  val f2_current_flushed = flushedByBpu(f2_resp.ftqPtr)
  val pendingHalfFlushed = pendingHalfValid && flushedByBpu(pendingFtqPtr)
  when (!redirectFlush) {
    assert(!(f2_valid && f2_current_flushed), "BPU correction reached IFU F2")
    assert(!pendingHalfFlushed, "BPU correction reached a saved RVC half")
  }
  val icacheRespData = f2_resp.data
  val f2_base_exception = f2_resp.ae || f2_resp.pf
  val f2_parcels = Wire(Vec(ssParams.fetchWidth, UInt(16.W)))
  for (i <- 0 until ssParams.fetchWidth) {
    f2_parcels(i) := icacheRespData((i + 1) * 16 - 1, i * 16)
  }

  val f2_predecode = Module(new RVCPreDecode)
  f2_predecode.io.basePC := fetchAlign(f2_resp.startPC)
  f2_predecode.io.fetchMask := f2_resp.fetchMask
  f2_predecode.io.cfiIdx := f2_resp.cfi_idx
  f2_predecode.io.parcels := f2_parcels
  f2_predecode.io.hasPrevHalf := pendingHalfValid
  f2_predecode.io.prevHalf := pendingHalf
  f2_predecode.io.prevPC := pendingPC

  val f2_first_current_valid = PriorityEncoder(f2_predecode.io.out.instMask.asUInt)
  val f2_base_exception_mask = VecInit((0 until ssParams.fetchWidth).map { i =>
    if (i == 0) {
      Mux(pendingHalfValid, true.B,
        f2_predecode.io.out.instMask(i) && f2_first_current_valid === i.U)
    } else {
      !pendingHalfValid && f2_predecode.io.out.instMask(i) && f2_first_current_valid === i.U
    }
  })
  val f2_save_trailing_half = f2_valid && !f2_base_exception &&
    f2_predecode.io.out.trailingRVI
  val f2_inst_mask = VecInit((0 until ssParams.fetchWidth).map { i =>
    val decoded = Mux(f2_base_exception, f2_base_exception_mask(i), f2_predecode.io.out.instMask(i))
    if (i == ssParams.fetchWidth - 1) decoded && !f2_save_trailing_half else decoded
  })
  val f2_inst_exception = VecInit((0 until ssParams.fetchWidth).map(i =>
    f2_base_exception && f2_base_exception_mask(i)
  ))
  val f2_exception_cause = Mux(
    f2_resp.pf,
    Causes.fetch_page_fault.U(16.W),
    Causes.fetch_access.U(16.W)
  )
  val f2_inst_exception_cause = VecInit((0 until ssParams.fetchWidth).map(i =>
    Mux(f2_inst_exception(i), f2_exception_cause, 0.U(16.W))
  ))
  val f2_pcs = f2_predecode.io.out.pc
  val f2_inst = f2_predecode.io.out.rawInst
  val f2_isRVC = f2_predecode.io.out.isRVC
  val f2_ftq_ptrs = VecInit((0 until ssParams.fetchWidth).map { i =>
    if (i == 0) Mux(pendingHalfValid, pendingFtqPtr, f2_resp.ftqPtr)
    else f2_resp.ftqPtr
  })
  val f2_ftq_offsets = VecInit((0 until ssParams.fetchWidth).map { i =>
    if (i == 0) Mux(pendingHalfValid, pendingFtqOffset, 0.U)
    else i.U(log2Ceil(ssParams.fetchWidth).W)
  })
  val f2_pred_taken = VecInit((0 until ssParams.fetchWidth).map { i =>
    if (i == 0) Mux(pendingHalfValid, pendingPredTaken,
      f2_resp.cfi_idx.valid && f2_resp.cfi_idx.bits === 0.U)
    else f2_resp.cfi_idx.valid && f2_resp.cfi_idx.bits === i.U
  })
  val f2_pred_target = VecInit((0 until ssParams.fetchWidth).map { i =>
    if (i == 0) Mux(pendingHalfValid, pendingPredTarget, f2_resp.predTarget)
    else f2_resp.predTarget
  })
  val f2_raw_valid = VecInit((0 until ssParams.fetchWidth).map { i =>
    if (i == 0) Mux(pendingHalfValid, pendingRawValid, f2_resp.rawPredValid(i))
    else f2_resp.rawPredValid(i)
  })
  val f2_raw_taken = VecInit((0 until ssParams.fetchWidth).map { i =>
    if (i == 0) Mux(pendingHalfValid, pendingRawTaken, f2_resp.rawPredTaken(i))
    else f2_resp.rawPredTaken(i)
  })
  // Saving a final low parcel is a state transition, not an empty packet to
  // discard. Let it fire once so the pending record is committed; F3 sees the
  // masked-off bubble and drops it without reaching IBuffer.
  f2_flush := youngerFlush ||
    (f2_valid && !f2_inst_mask.asUInt.orR && !f2_save_trailing_half)

  val f3_ftq_ptrs = Reg(Vec(ssParams.fetchWidth, new FtqPtr))
  val f3_ftq_offsets = Reg(Vec(ssParams.fetchWidth, UInt(log2Ceil(ssParams.fetchWidth).W)))
  val f3_pred_taken = Reg(Vec(ssParams.fetchWidth, Bool()))
  val f3_pred_target = Reg(Vec(ssParams.fetchWidth, UInt(ssParams.vaddrBitsExtended.W)))
  val f3_raw_valid = Reg(Vec(ssParams.fetchWidth, Bool()))
  val f3_raw_taken = Reg(Vec(ssParams.fetchWidth, Bool()))
  val f3_inst_mask = Reg(Vec(ssParams.fetchWidth, Bool()))
  val f3_pcs = Reg(Vec(ssParams.fetchWidth, UInt(ssParams.vaddrBitsExtended.W)))
  val f3_inst = Reg(Vec(ssParams.fetchWidth, UInt(32.W)))
  val f3_isRVC = Reg(Vec(ssParams.fetchWidth, Bool()))
  val f3_instException = Reg(Vec(ssParams.fetchWidth, Bool()))
  val f3_instExceptionCause = Reg(Vec(ssParams.fetchWidth, UInt(16.W)))
  val f3_exceptionVaddr = Reg(Vec(ssParams.fetchWidth, UInt(ssParams.vaddrBitsExtended.W)))
  val f3_trailingHalf = RegEnable(f2_save_trailing_half, false.B, f2_fire)

  val f3_slot_flushed = VecInit((0 until ssParams.fetchWidth).map(i =>
    flushedByBpu(f3_ftq_ptrs(i))
  ))
  when (f3_valid && !redirectFlush) {
    assert(!(f3_inst_mask.asUInt & f3_slot_flushed.asUInt).orR,
      "BPU correction reached IFU F3")
  }
  f3_flush := redirectFlush || (f3_valid && !f3_inst_mask.asUInt.orR)
  f3_ready := !f3_valid || f3_fire || f3_flush
  f3_fire := f3_valid && io.toIBuffer.ready && !f3_flush

  f2_fire := f2_valid && f3_ready && !f2_flush
  f2_ready := !f2_valid || f2_fire || f2_flush

  val respCurrent = io.fromIcache.bits.epoch === currentEpoch
  when (io.fromIcache.valid && respCurrent && !youngerFlush) {
    assert(!flushedByBpu(io.fromIcache.bits.ftqPtr),
      "BPU correction reached an outstanding ICache response")
  }
  val dropIncomingResp = !respCurrent || youngerFlush
  io.fromIcache.ready := dropIncomingResp || f2_ready
  val takeResp = io.fromIcache.fire && !dropIncomingResp

  // Accept a replacement response in the same cycle as retiring or flushing
  // the current one. Killed and stale responses are consumed but not stored.
  f2_valid := generatePipeControl(takeResp, f2_fire, f2_flush)
  when (takeResp) {
    f2_resp := io.fromIcache.bits
  }

  when (youngerFlush) {
    pendingHalfValid := false.B
  }.elsewhen (f2_fire) {
    pendingHalfValid := f2_save_trailing_half
    when (f2_save_trailing_half) {
      val last = ssParams.fetchWidth - 1
      pendingHalf := f2_parcels(last)
      pendingPC := f2_predecode.io.out.pc(last)
      pendingFtqPtr := f2_resp.ftqPtr
      pendingFtqOffset := last.U(log2Ceil(ssParams.fetchWidth).W)
      // BOOM only saves a trailing half on the sequential path. A taken CFI
      // here would make the following response start at its target instead.
      pendingPredTaken := false.B
      pendingPredTarget := 0.U
      pendingRawValid := f2_resp.rawPredValid(last)
      pendingRawTaken := f2_resp.rawPredTaken(last)
    }
  }

  /**
   * ******************************************************************************
   * IFU Stage 3 (F3): predecode and output
   * ******************************************************************************
   */
  when (f2_fire) {
    f3_ftq_ptrs := f2_ftq_ptrs
    f3_ftq_offsets := f2_ftq_offsets
    f3_pred_taken := f2_pred_taken
    f3_pred_target := f2_pred_target
    f3_raw_valid := f2_raw_valid
    f3_raw_taken := f2_raw_taken
    f3_inst_mask := f2_inst_mask
    f3_pcs := f2_pcs
    f3_inst := f2_inst
    f3_isRVC := f2_isRVC
    f3_instException := f2_inst_exception
    f3_instExceptionCause := f2_inst_exception_cause
    f3_exceptionVaddr := VecInit((0 until ssParams.fetchWidth).map(i =>
      Mux(f2_inst_exception(i), f2_resp.startPC, f2_pcs(i))
    ))
  }

  val rvcExpanders = Seq.fill(ssParams.fetchWidth)(Module(new freechips.rocketchip.rocket.RVCExpander(useAddiForMv = true)))
  rvcExpanders.zipWithIndex.foreach { case (expander, i) =>
    expander.io.in := f3_inst(i)
  }
  val f3_expanded_inst = VecInit(rvcExpanders.zipWithIndex.map { case (expander, i) =>
    Mux(f3_isRVC(i), expander.io.out.bits, f3_inst(i))
  })
  val f3_rvc_illegal = VecInit(rvcExpanders.zipWithIndex.map { case (expander, i) =>
    f3_inst_mask(i) && !f3_instException(i) && f3_isRVC(i) && expander.io.ill
  })
  val f3_exception = VecInit((0 until ssParams.fetchWidth).map(i =>
    f3_instException(i) || f3_rvc_illegal(i)
  ))
  val f3_exception_cause = VecInit((0 until ssParams.fetchWidth).map(i =>
    Mux(f3_rvc_illegal(i), Causes.illegal_instruction.U(16.W), f3_instExceptionCause(i))
  ))

  val f3_brsigs = VecInit((0 until ssParams.fetchWidth).map { i =>
    val bpd_decoder = Module(new BranchDecode)
    bpd_decoder.io.inst := f3_expanded_inst(i)
    bpd_decoder.io.pc := f3_pcs(i)
    bpd_decoder.io.out
  })

  val jalChecker = Module(new JalPredictionChecker(enableConditional = true))
  jalChecker.io.validMask := f3_inst_mask.asUInt
  jalChecker.io.exceptions := f3_exception
  jalChecker.io.branches := f3_brsigs
  jalChecker.io.predTaken := f3_pred_taken
  jalChecker.io.predTarget := f3_pred_target
  jalChecker.io.rawPrediction.get.valid := f3_raw_valid.asUInt
  jalChecker.io.rawPrediction.get.taken := f3_raw_taken.asUInt
  val needsJalCorrection = jalChecker.io.missingPrediction || jalChecker.io.wrongTarget
  // The corrected packet is stable under backpressure. Recover exactly once,
  // when the jump itself is admitted, without flushing that older F3 packet.
  jalCorrection := f3_fire && needsJalCorrection

  val f3_instMMIO = VecInit((0 until ssParams.fetchWidth).map(_ => false.B))

  io.toIBuffer.valid := f3_valid && !f3_flush
  io.toIBuffer.bits.ftqPtr := f3_ftq_ptrs
  io.toIBuffer.bits.pc := f3_pcs
  io.toIBuffer.bits.insts := f3_expanded_inst
  io.toIBuffer.bits.isRVC := f3_isRVC
  io.toIBuffer.bits.ftqOffset := f3_ftq_offsets
  io.toIBuffer.bits.validMask := jalChecker.io.correctedMask
  io.toIBuffer.bits.predTaken := jalChecker.io.correctedTaken
  io.toIBuffer.bits.predTarget := jalChecker.io.correctedTarget
  io.toIBuffer.bits.exception := f3_exception
  io.toIBuffer.bits.exceptionCause := f3_exception_cause
  io.toIBuffer.bits.exceptionVaddr := f3_exceptionVaddr
  io.toIBuffer.bits.mmio := f3_instMMIO
  io.toIBuffer.bits.crossPageIPFFix := false.B
  // BPU corrections are resolved at F0. Only backend/fence redirects flush
  // instructions that have already reached the buffer.
  io.toIBuffer.bits.flush := redirectFlush

  f3_valid := generatePipeControl(f2_fire, f3_fire, f3_flush)

  /**
   * ******************************************************************************
   * IFU writeback to FTQ
   * ******************************************************************************
   */
  val ftqResp = Wire(new ftqRespBundle)
  ftqResp.pcs := f3_pcs
  ftqResp.ftqPtr := f3_ftq_ptrs
  ftqResp.ftqOffset := f3_ftq_offsets
  ftqResp.brInfo := f3_brsigs
  ftqResp.predTaken := jalChecker.io.correctedTaken
  ftqResp.inst_mask := jalChecker.io.correctedMask.asBools
  ftqResp.jalTarget := jalChecker.io.jalTarget
  ftqResp.target := jalChecker.io.cfiTarget
  ftqResp.correction.valid := needsJalCorrection
  ftqResp.correction.bits.ftqPtr := f3_ftq_ptrs(jalChecker.io.cfiSlot)
  ftqResp.correction.bits.cfiIdx := f3_ftq_offsets(jalChecker.io.cfiSlot)
  ftqResp.correction.bits.target := jalChecker.io.cfiTarget
  ftqResp.correction.bits.cfiType := jalChecker.io.cfiType
  ftqResp.trailingHalf.valid := f3_trailingHalf && !jalChecker.io.hasCfi
  ftqResp.trailingHalf.bits := f3_ftq_ptrs(ssParams.fetchWidth - 1)

  io.ftqResp.valid := f3_fire
  io.ftqResp.bits := ftqResp

  superscalar.perf.PerformanceAnalysis.observe("ifu", Seq(
    "f0_fire" -> f0_fire.asUInt,
    "f1_fire" -> f1_fire.asUInt,
    "f2_fire" -> f2_fire.asUInt,
    "f3_fire" -> f3_fire.asUInt,
    "f0_stall" -> (f0_valid && !f0_ready && !f0_flush).asUInt,
    "f1_stall" -> (f1_valid && !f1_fire && !f1_flush).asUInt,
    "f2_stall" -> (f2_valid && !f2_fire && !f2_flush).asUInt,
    "jal_instructions" -> (f3_fire && jalChecker.io.hasJal).asUInt,
    "jal_corrections" -> (jalCorrection && jalChecker.io.hasJal).asUInt,
    "jal_missing_predictions" -> (f3_fire && jalChecker.io.hasJal && jalChecker.io.missingPrediction).asUInt,
    "jal_wrong_targets" -> (f3_fire && jalChecker.io.hasJal && jalChecker.io.wrongTarget).asUInt,
    "jal_correct_predictions" -> (f3_fire && jalChecker.io.hasJal && !needsJalCorrection).asUInt,
    "cut_younger_slots" -> Mux(f3_fire,
      PopCount(f3_inst_mask.asUInt & ~jalChecker.io.correctedMask), 0.U),
    "s3_stall_cycles" -> (f3_valid && !f3_flush && !io.toIBuffer.ready).asUInt,
    "f0_flush" -> (f0_valid && f0_flush).asUInt,
    "f1_flush" -> (f1_valid && f1_flush).asUInt,
    "f2_flush" -> (f2_valid && f2_flush).asUInt,
    "f3_flush" -> (f3_valid && f3_flush).asUInt,
    "redirect_flush" -> redirectFlush.asUInt,
    "icache_req_fire" -> io.toIcache.fire.asUInt,
    "icache_resp_fire" -> io.fromIcache.fire.asUInt,
    "icache_resp_take" -> takeResp.asUInt,
    "trailing_half_save" -> (f2_fire && f2_save_trailing_half).asUInt,
    "empty_packet_drop" -> (f2_valid && f2_flush && !f2_inst_mask.asUInt.orR && !f2_save_trailing_half).asUInt,
    "packet_instructions" -> Mux(f3_fire, PopCount(jalChecker.io.correctedMask), 0.U)
  ))
  val conditionalCandidate = jalChecker.io.hasCfi && jalChecker.io.cfiType === CFI_BR
  superscalar.perf.PerformanceAnalysis.observe("ifu_branch", Seq(
    "conditional_candidates" -> (f3_fire && conditionalCandidate).asUInt,
    "conditional_corrections" -> (jalCorrection && conditionalCandidate).asUInt,
    "conditional_missing_predictions" -> (f3_fire && conditionalCandidate && jalChecker.io.missingPrediction).asUInt,
    "conditional_wrong_targets" -> (f3_fire && conditionalCandidate && jalChecker.io.wrongTarget).asUInt,
    "conditional_correct_predictions" -> (f3_fire && conditionalCandidate && !needsJalCorrection).asUInt
  ))

  val fetchCount = RegInit(0.U(32.W))
  val cacheHits = RegInit(0.U(32.W))
  val cacheMisses = RegInit(0.U(32.W))

  when (f3_fire) {
    fetchCount := fetchCount + 1.U
    when (!f3_instException.asUInt.orR) {
      cacheHits := cacheHits + 1.U
    } .otherwise {
      cacheMisses := cacheMisses + 1.U
    }
  }

  io.debug.fetchCount := fetchCount
  io.debug.cacheHits := cacheHits
  io.debug.cacheMisses := cacheMisses
  io.debug.f0_fire := f0_fire
  io.debug.f1_fire := f1_fire
  io.debug.f2_fire := f2_fire
  io.debug.f3_fire := f3_fire
  io.idle := !f0_valid && !f1_valid && !f2_valid && !f3_valid
}
