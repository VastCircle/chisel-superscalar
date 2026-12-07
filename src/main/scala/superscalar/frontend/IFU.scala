package superscalar.frontend

import chisel3._
import chisel3.util._
import freechips.rocketchip.rocket.Causes
import org.chipsalliance.cde.config.Parameters
import superscalar._
import superscalar.common._
import superscalar.frontend.icache._

class IFUPredictionCorrection(implicit p: Parameters) extends SSBundle {
  val ftq_ptr = new FtqPtr
  val pc = UInt(ssParams.vaddrBitsExtended.W)
  val offset = UInt(log2Ceil(ssParams.fetchWidth).W)
  val target = UInt(ssParams.vaddrBitsExtended.W)
  val cfi_type = UInt(CFI_SZ.W)
  val taken = Bool()
}

class FtqRespBundle(implicit p: Parameters) extends SSBundle {
  val pcs = Vec(ssParams.fetchWidth, UInt(ssParams.vaddrBitsExtended.W))
  val ftq_ptr = Vec(ssParams.fetchWidth, new FtqPtr)
  val ftq_offset = Vec(ssParams.fetchWidth, UInt(log2Ceil(ssParams.fetchWidth).W))
  val br_info = Vec(ssParams.fetchWidth, new BranchDecodeSignals())
  val is_rvc = Vec(ssParams.fetchWidth, Bool())
  val pred_taken = Vec(ssParams.fetchWidth, Bool())
  val target = UInt(ssParams.vaddrBitsExtended.W)
  val jal_target = UInt(ssParams.vaddrBitsExtended.W)
  val inst_mask = Vec(ssParams.fetchWidth, Bool())
  val correction = Valid(new IFUPredictionCorrection)

  // A low parcel is not yet an instruction that can retire this FTQ entry.
  val trailing_half = Valid(new FtqPtr)
}

class IfuToIBufferBundle(implicit p: Parameters) extends SSBundle {
  val ftq_ptr = Vec(ssParams.fetchWidth, new FtqPtr)
  val pc = Vec(ssParams.fetchWidth, UInt(ssParams.xlen.W))
  val insts = Vec(ssParams.fetchWidth, UInt(32.W))

  // Instruction positions remain fetch-block halfword offsets even though
  // IBuffer compacts sparse valid slots into a FIFO.
  val is_rvc = Vec(ssParams.fetchWidth, Bool())
  val ftq_offset = Vec(ssParams.fetchWidth, UInt(log2Ceil(ssParams.fetchWidth).W))
  val valid_mask = UInt(ssParams.fetchWidth.W)
  val pred_taken = Vec(ssParams.fetchWidth, Bool())
  val pred_target = Vec(ssParams.fetchWidth, UInt(ssParams.xlen.W))
  val exception = Vec(ssParams.fetchWidth, Bool())
  val exception_cause = Vec(ssParams.fetchWidth, UInt(16.W))
  val exception_vaddr = Vec(ssParams.fetchWidth, UInt(ssParams.vaddrBitsExtended.W))
  val mmio = Vec(ssParams.fetchWidth, Bool())
  val cross_page_ipf_fix = Bool()
  val flush = Bool()
}

class IFuDebugBundle(implicit p: Parameters) extends SSBundle {
  val fetch_count = UInt(32.W)
  val cache_hits = UInt(32.W)
  val cache_misses = UInt(32.W)
  val f0_fire = Bool()
  val f1_fire = Bool()
  val f2_fire = Bool()
  val f3_fire = Bool()
}

/**
  * The only state that may carry an instruction across an ICache block.
  * XiangShan keeps this as one last-half record rather than a collection of
  * independently updated fields. Keeping the owner and prediction
  * attribution beside the 16-bit parcel lets an indexed BPU correction kill
  * the whole record atomically.
  */
class IFULastHalfInfo(implicit p: Parameters) extends SSBundle {
  val valid = Bool()
  val half = UInt(16.W)
  val pc = UInt(ssParams.vaddrBitsExtended.W)
  val ftq_ptr = new FtqPtr
  val ftq_offset = UInt(log2Ceil(ssParams.fetchWidth).W)
  val pred_taken = Bool()
  val pred_target = UInt(ssParams.vaddrBitsExtended.W)
  val raw_valid = Bool()
  val raw_taken = Bool()
}

class IFU(implicit p: Parameters) extends SSModule()(p) {
  val io = IO(new Bundle {
    val from_ftq = Flipped(new FtqToIfuIO())
    val ftq_resp = Decoupled(new FtqRespBundle)
    val from_icache = Flipped(Decoupled(new ICacheFetchResp(ICacheConfig.fromCore(ssParams))))
    val to_icache = Decoupled(new ICacheFetchReq)
    val to_i_buffer = Decoupled(new IfuToIBufferBundle)
    val debug = Output(new IFuDebugBundle)
    val hold_fetch = Input(Bool())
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

  val redirect_flush = io.from_ftq.redirect.valid || io.fencei
  val jal_correction = WireDefault(false.B)
  val younger_flush = redirect_flush || jal_correction

  val current_epoch = RegInit(0.U(8.W))
  when (younger_flush) {
    current_epoch := current_epoch + 1.U
  }

  val f1_req = Reg(new ICacheFetchReq)

  /**
   * ******************************************************************************
   * IFU Stage 0 (F0): FTQ request accept + ICache request launch
   * ******************************************************************************
   */
  val f0_ftq_req = io.from_ftq.req.bits
  val f0_ptr = io.from_ftq.ftq_ptr

  f0_valid := io.from_ftq.req.valid
  val f0_flush_from_bpu = io.from_ftq.flush_from_bpu.shouldFlushByStage2(f0_ptr) ||
    io.from_ftq.flush_from_bpu.shouldFlushByStage3(f0_ptr)

  val f1_flush_from_bpu = f1_valid && (
    io.from_ftq.flush_from_bpu.shouldFlushByStage2(f1_req.ftq_ptr) ||
      io.from_ftq.flush_from_bpu.shouldFlushByStage3(f1_req.ftq_ptr)
  )
  when (!redirect_flush) {
    assert(!f1_flush_from_bpu, "BPU correction reached an accepted IFU F1 request")
  }

  // S2 completion is independent of FTQ allocation backpressure. A newly
  // allocated block can reach F0 in its S2 cycle, but not F1. Enforce that
  // contract above instead of propagating BPU corrections through the pipe.
  f1_flush := younger_flush

  f0_flush := younger_flush || f0_flush_from_bpu
  f1_fire := f1_valid && !f1_flush && io.to_icache.ready
  f1_ready := !f1_valid || f1_fire || f1_flush

  // F1 owns an accepted FTQ request until the ICache accepts it. Like
  // XiangShan, FTQ advances only when F1 can advance and the ICache can launch.
  f0_ready := f1_ready && io.to_icache.ready && !io.hold_fetch && !f0_flush
  io.from_ftq.req.ready := f0_ready
  f0_fire := io.from_ftq.req.fire
  val f0_accept = f0_fire && !f0_flush

  val f0_req = Wire(new ICacheFetchReq)

  f0_req.ftq_ptr := f0_ptr
  f0_req.epoch := current_epoch
  f0_req.start_pc := f0_ftq_req.start_pc
  f0_req.fall_through_pc := f0_ftq_req.fall_through_pc
  f0_req.fetch_mask := f0_ftq_req.fetch_mask
  f0_req.cfi_idx := f0_ftq_req.cfi_idx
  f0_req.pred_target := f0_ftq_req.pred_target
  f0_req.raw_pred_valid := f0_ftq_req.raw_pred_valid
  f0_req.raw_pred_taken := f0_ftq_req.raw_pred_taken

  io.to_icache.valid := f1_valid && !f1_flush
  io.to_icache.bits := f1_req
  assert(io.to_icache.fire === f1_fire)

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
  val pending_half = RegInit(0.U.asTypeOf(new IFULastHalfInfo))
  val pending_half_valid = pending_half.valid

  // The FTQ correction request is produced from IFU writeback state. Use a
  // registered copy for F2/F3 cleanup so the indexed kill cannot feed back
  // through `fromIfu.valid` into FTQ's correction arbitration. F0/F1 still
  // use the direct signal above to stop a request before it launches.
  val bpu_flush_s2_valid = RegNext(io.from_ftq.flush_from_bpu.s2.valid, init = false.B)
  val bpu_flush_s2_ptr = RegEnable(
    io.from_ftq.flush_from_bpu.s2.bits,
    0.U.asTypeOf(new FtqPtr),
    io.from_ftq.flush_from_bpu.s2.valid
  )
  val bpu_flush_s3_valid = RegNext(io.from_ftq.flush_from_bpu.s3.valid, init = false.B)
  val bpu_flush_s3_ptr = RegEnable(
    io.from_ftq.flush_from_bpu.s3.bits,
    0.U.asTypeOf(new FtqPtr),
    io.from_ftq.flush_from_bpu.s3.valid
  )

  def flushedByBpu(ptr: FtqPtr): Bool =
    // Match FtqBpuFlushInfo.shouldFlushBy: kill the correction entry and
    // younger generations. The correction pointer is the left operand.
    (bpu_flush_s2_valid && !isAfter(bpu_flush_s2_ptr, ptr)) ||
      (bpu_flush_s3_valid && !isAfter(bpu_flush_s3_ptr, ptr))

  val f2_current_flushed = flushedByBpu(f2_resp.ftq_ptr)
  val pending_half_flushed = pending_half_valid && flushedByBpu(pending_half.ftq_ptr)
  val icache_resp_data = f2_resp.data
  val f2_base_exception = f2_resp.ae || f2_resp.pf
  val f2_parcels = Wire(Vec(ssParams.fetchWidth, UInt(16.W)))
  for (i <- 0 until ssParams.fetchWidth) {
    f2_parcels(i) := icache_resp_data((i + 1) * 16 - 1, i * 16)
  }

  val f2_predecode = Module(new RVCPreDecode)

  f2_predecode.io.base_pc := fetchAlign(f2_resp.start_pc)
  f2_predecode.io.fetch_mask := f2_resp.fetch_mask
  f2_predecode.io.cfi_idx := f2_resp.cfi_idx
  f2_predecode.io.parcels := f2_parcels
  f2_predecode.io.has_prev_half := pending_half_valid
  f2_predecode.io.prev_half := pending_half.half
  f2_predecode.io.prev_pc := pending_half.pc

  val f2_first_current_valid = PriorityEncoder(f2_predecode.io.out.inst_mask.asUInt)
  val f2_base_exception_mask = VecInit((0 until ssParams.fetchWidth).map { i =>
    if (i == 0) {
      Mux(pending_half_valid, true.B,
        f2_predecode.io.out.inst_mask(i) && f2_first_current_valid === i.U)
    } else {
      !pending_half_valid && f2_predecode.io.out.inst_mask(i) && f2_first_current_valid === i.U
    }
  })

  val f2_save_trailing_half = f2_valid && !f2_base_exception &&
    f2_predecode.io.out.trailing_rvi &&
    // A final RVI cannot be carried across a predicted taken CFI. The next
    // response belongs to the target path, so retaining this low half would
    // merge two unrelated FTQ generations.
    !f2_resp.cfi_idx.valid

  val f2_inst_mask = VecInit((0 until ssParams.fetchWidth).map { i =>
    val decoded = Mux(f2_base_exception, f2_base_exception_mask(i), f2_predecode.io.out.inst_mask(i))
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
  val f2_inst = f2_predecode.io.out.raw_inst
  val f2_is_rvc = f2_predecode.io.out.is_rvc
  val f2_ftq_ptrs = VecInit((0 until ssParams.fetchWidth).map { i =>
    if (i == 0) Mux(pending_half_valid, pending_half.ftq_ptr, f2_resp.ftq_ptr)
    else f2_resp.ftq_ptr
  })

  val f2_ftq_offsets = VecInit((0 until ssParams.fetchWidth).map { i =>
    if (i == 0) Mux(pending_half_valid, pending_half.ftq_offset, 0.U)
    else i.U(log2Ceil(ssParams.fetchWidth).W)
  })

  val f2_pred_taken = VecInit((0 until ssParams.fetchWidth).map { i =>
    if (i == 0) Mux(pending_half_valid, pending_half.pred_taken,
      f2_resp.cfi_idx.valid && f2_resp.cfi_idx.bits === 0.U)
    else f2_resp.cfi_idx.valid && f2_resp.cfi_idx.bits === i.U
  })

  val f2_pred_target = VecInit((0 until ssParams.fetchWidth).map { i =>
    if (i == 0) Mux(pending_half_valid, pending_half.pred_target, f2_resp.pred_target)
    else f2_resp.pred_target
  })

  val f2_raw_valid = VecInit((0 until ssParams.fetchWidth).map { i =>
    if (i == 0) Mux(pending_half_valid, pending_half.raw_valid, f2_resp.raw_pred_valid(i))
    else f2_resp.raw_pred_valid(i)
  })

  val f2_raw_taken = VecInit((0 until ssParams.fetchWidth).map { i =>
    if (i == 0) Mux(pending_half_valid, pending_half.raw_taken, f2_resp.raw_pred_taken(i))
    else f2_resp.raw_pred_taken(i)
  })

  // Saving a final low parcel is a state transition, not an empty packet to
  // discard. Let it fire once so the pending record is committed; F3 sees the
  // masked-off bubble and drops it without reaching IBuffer.
  f2_flush := younger_flush || f2_current_flushed ||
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
  val f3_is_rvc = Reg(Vec(ssParams.fetchWidth, Bool()))
  val f3_inst_exception = Reg(Vec(ssParams.fetchWidth, Bool()))
  val f3_inst_exception_cause = Reg(Vec(ssParams.fetchWidth, UInt(16.W)))
  val f3_exception_vaddr = Reg(Vec(ssParams.fetchWidth, UInt(ssParams.vaddrBitsExtended.W)))
  val f3_trailing_half = RegEnable(f2_save_trailing_half, false.B, f2_fire)

  val f3_slot_flushed = VecInit((0 until ssParams.fetchWidth).map(i =>
    flushedByBpu(f3_ftq_ptrs(i))
  ))

  // An indexed BPU correction can kill only the younger FTQ generation in a
  // packet. A completed cross-block instruction in slot 0 may still belong
  // to the preceding generation, so retain that prefix and mask the killed
  // slots instead of discarding the whole F3 packet.
  val f3_live_inst_mask = VecInit((0 until ssParams.fetchWidth).map(i =>
    f3_inst_mask(i) && !f3_slot_flushed(i)
  )).asUInt
  f3_flush := redirect_flush || (f3_valid && !f3_live_inst_mask.orR)
  f3_ready := !f3_valid || f3_fire || f3_flush
  f3_fire := f3_valid && io.to_i_buffer.ready && io.ftq_resp.ready && !f3_flush

  f2_fire := f2_valid && f3_ready && !f2_flush
  f2_ready := !f2_valid || f2_fire || f2_flush

  val resp_current = io.from_icache.bits.epoch === current_epoch
  val drop_incoming_resp = !resp_current || younger_flush ||
    flushedByBpu(io.from_icache.bits.ftq_ptr)
  io.from_icache.ready := drop_incoming_resp || f2_ready
  val take_resp = io.from_icache.fire && !drop_incoming_resp

  // Accept a replacement response in the same cycle as retiring or flushing
  // the current one. Killed and stale responses are consumed but not stored.
  f2_valid := generatePipeControl(take_resp, f2_fire, f2_flush)
  when (take_resp) {
    f2_resp := io.from_icache.bits
  }

  when (younger_flush || pending_half_flushed) {
    pending_half.valid := false.B
  }.elsewhen (f2_fire) {
    pending_half.valid := f2_save_trailing_half
    when (f2_save_trailing_half) {
      val last = ssParams.fetchWidth - 1

      pending_half.half := f2_parcels(last)
      pending_half.pc := f2_predecode.io.out.pc(last)
      pending_half.ftq_ptr := f2_resp.ftq_ptr
      pending_half.ftq_offset := last.U(log2Ceil(ssParams.fetchWidth).W)

      // BOOM only saves a trailing half on the sequential path. A taken CFI
      // here would make the following response start at its target instead.
      pending_half.pred_taken := false.B
      pending_half.pred_target := 0.U
      pending_half.raw_valid := f2_resp.raw_pred_valid(last)
      pending_half.raw_taken := f2_resp.raw_pred_taken(last)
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
    f3_is_rvc := f2_is_rvc
    f3_inst_exception := f2_inst_exception
    f3_inst_exception_cause := f2_inst_exception_cause
    f3_exception_vaddr := VecInit((0 until ssParams.fetchWidth).map(i =>
      Mux(f2_inst_exception(i), f2_resp.start_pc, f2_pcs(i))
    ))
  }

  val rvc_expanders = Seq.fill(ssParams.fetchWidth)(Module(new freechips.rocketchip.rocket.RVCExpander(useAddiForMv = true)))
  rvc_expanders.zipWithIndex.foreach { case (expander, i) =>
    expander.io.in := f3_inst(i)
  }

  val f3_expanded_inst = VecInit(rvc_expanders.zipWithIndex.map { case (expander, i) =>
    Mux(f3_is_rvc(i), expander.io.out.bits, f3_inst(i))
  })

  val f3_rvc_illegal = VecInit(rvc_expanders.zipWithIndex.map { case (expander, i) =>
    f3_inst_mask(i) && !f3_inst_exception(i) && f3_is_rvc(i) && expander.io.ill
  })

  val f3_exception = VecInit((0 until ssParams.fetchWidth).map(i =>
    f3_inst_exception(i) || f3_rvc_illegal(i)
  ))

  val f3_exception_cause = VecInit((0 until ssParams.fetchWidth).map(i =>
    Mux(f3_rvc_illegal(i), Causes.illegal_instruction.U(16.W), f3_inst_exception_cause(i))
  ))

  val f3_brsigs = VecInit((0 until ssParams.fetchWidth).map { i =>
    val bpd_decoder = Module(new BranchDecode)

    bpd_decoder.io.inst := f3_expanded_inst(i)
    bpd_decoder.io.pc := f3_pcs(i)
    bpd_decoder.io.out
  })

  val jal_checker = Module(new JalPredictionChecker(enableConditional = true))

  jal_checker.io.valid_mask := f3_live_inst_mask
  jal_checker.io.exceptions := f3_exception
  jal_checker.io.pc := f3_pcs
  jal_checker.io.is_rvc := f3_is_rvc
  jal_checker.io.branches := f3_brsigs
  jal_checker.io.pred_taken := f3_pred_taken
  jal_checker.io.pred_target := f3_pred_target
  jal_checker.io.raw_prediction.get.valid := f3_raw_valid.asUInt
  jal_checker.io.raw_prediction.get.taken := f3_raw_taken.asUInt
  val needs_prediction_correction = jal_checker.io.missing_prediction ||
    jal_checker.io.wrong_target || jal_checker.io.false_prediction

  // The corrected packet is stable under backpressure. Recover exactly once,
  // when the selected CFI or false-hit instruction is admitted, while keeping
  // the packet prefix that remains valid for this FTQ generation.
  jal_correction := f3_fire && needs_prediction_correction

  val f3_inst_mmio = VecInit((0 until ssParams.fetchWidth).map(_ => false.B))

  io.to_i_buffer.valid := f3_valid && !f3_flush && io.ftq_resp.ready
  io.to_i_buffer.bits.ftq_ptr := f3_ftq_ptrs
  io.to_i_buffer.bits.pc := f3_pcs
  io.to_i_buffer.bits.insts := f3_expanded_inst
  io.to_i_buffer.bits.is_rvc := f3_is_rvc
  io.to_i_buffer.bits.ftq_offset := f3_ftq_offsets
  io.to_i_buffer.bits.valid_mask := jal_checker.io.corrected_mask
  io.to_i_buffer.bits.pred_taken := jal_checker.io.corrected_taken
  io.to_i_buffer.bits.pred_target := jal_checker.io.corrected_target
  io.to_i_buffer.bits.exception := f3_exception
  io.to_i_buffer.bits.exception_cause := f3_exception_cause
  io.to_i_buffer.bits.exception_vaddr := f3_exception_vaddr
  io.to_i_buffer.bits.mmio := f3_inst_mmio
  io.to_i_buffer.bits.cross_page_ipf_fix := false.B

  // BPU corrections are resolved at F0. Only backend/fence redirects flush
  // instructions that have already reached the buffer.
  io.to_i_buffer.bits.flush := redirect_flush

  f3_valid := generatePipeControl(f2_fire, f3_fire, f3_flush)

  /**
   * ******************************************************************************
   * IFU writeback to FTQ
   * ******************************************************************************
   */
  val ftq_resp = Wire(new FtqRespBundle)

  ftq_resp.pcs := f3_pcs
  ftq_resp.ftq_ptr := f3_ftq_ptrs
  ftq_resp.ftq_offset := f3_ftq_offsets
  ftq_resp.br_info := f3_brsigs
  ftq_resp.is_rvc := f3_is_rvc
  ftq_resp.pred_taken := jal_checker.io.corrected_taken
  ftq_resp.inst_mask := jal_checker.io.corrected_mask.asBools
  ftq_resp.jal_target := jal_checker.io.jal_target
  ftq_resp.target := jal_checker.io.cfi_target

  // Correction ownership and replacement prediction.
  ftq_resp.correction.valid := needs_prediction_correction
  ftq_resp.correction.bits.ftq_ptr := f3_ftq_ptrs(jal_checker.io.cfi_slot)
  ftq_resp.correction.bits.pc := f3_pcs(jal_checker.io.cfi_slot)
  ftq_resp.correction.bits.offset := f3_ftq_offsets(jal_checker.io.cfi_slot)
  ftq_resp.correction.bits.target := jal_checker.io.cfi_target
  ftq_resp.correction.bits.cfi_type := jal_checker.io.cfi_type
  ftq_resp.correction.bits.taken := !jal_checker.io.false_prediction

  // A trailing half belongs to the original FTQ packet.
  ftq_resp.trailing_half.valid := f3_trailing_half &&
    !f3_slot_flushed(ssParams.fetchWidth - 1) && !jal_checker.io.has_cfi
  ftq_resp.trailing_half.bits := f3_ftq_ptrs(ssParams.fetchWidth - 1)

  io.ftq_resp.valid := f3_valid && !f3_flush && io.to_i_buffer.ready
  io.ftq_resp.bits := ftq_resp

  superscalar.perf.PerformanceAnalysis.observe("ifu", Seq(
    "f0_fire" -> f0_fire.asUInt,
    "f1_fire" -> f1_fire.asUInt,
    "f2_fire" -> f2_fire.asUInt,
    "f3_fire" -> f3_fire.asUInt,
    "f0_stall" -> (f0_valid && !f0_ready && !f0_flush).asUInt,
    "f1_stall" -> (f1_valid && !f1_fire && !f1_flush).asUInt,
    "f2_stall" -> (f2_valid && !f2_fire && !f2_flush).asUInt,
    "jal_instructions" -> (f3_fire && jal_checker.io.has_jal).asUInt,
    "jal_corrections" -> (jal_correction && jal_checker.io.has_jal).asUInt,
    "false_btb_hits" -> (f3_fire && jal_checker.io.false_prediction).asUInt,
    "jal_missing_predictions" -> (f3_fire && jal_checker.io.has_jal && jal_checker.io.missing_prediction).asUInt,
    "jal_wrong_targets" -> (f3_fire && jal_checker.io.has_jal && jal_checker.io.wrong_target).asUInt,
    "jal_correct_predictions" -> (f3_fire && jal_checker.io.has_jal && !needs_prediction_correction).asUInt,
    "cut_younger_slots" -> Mux(f3_fire,
      PopCount(f3_inst_mask.asUInt & ~jal_checker.io.corrected_mask), 0.U),
    "s3_stall_cycles" -> (f3_valid && !f3_flush && !io.to_i_buffer.ready).asUInt,
    "f0_flush" -> (f0_valid && f0_flush).asUInt,
    "f1_flush" -> (f1_valid && f1_flush).asUInt,
    "f2_flush" -> (f2_valid && f2_flush).asUInt,
    "f3_flush" -> (f3_valid && f3_flush).asUInt,
    "redirect_flush" -> redirect_flush.asUInt,
    "icache_req_fire" -> io.to_icache.fire.asUInt,
    "icache_resp_fire" -> io.from_icache.fire.asUInt,
    "icache_resp_take" -> take_resp.asUInt,
    "trailing_half_save" -> (f2_fire && f2_save_trailing_half).asUInt,
    "empty_packet_drop" -> (f2_valid && f2_flush && !f2_inst_mask.asUInt.orR && !f2_save_trailing_half).asUInt,
    "packet_instructions" -> Mux(f3_fire, PopCount(jal_checker.io.corrected_mask), 0.U)
  ))

  val conditional_candidate = jal_checker.io.has_cfi && jal_checker.io.cfi_type === CFI_BR
  superscalar.perf.PerformanceAnalysis.observe("ifu_branch", Seq(
    "conditional_candidates" -> (f3_fire && conditional_candidate).asUInt,
    "conditional_corrections" -> (jal_correction && conditional_candidate).asUInt,
    "conditional_missing_predictions" -> (f3_fire && conditional_candidate && jal_checker.io.missing_prediction).asUInt,
    "conditional_wrong_targets" -> (f3_fire && conditional_candidate && jal_checker.io.wrong_target).asUInt,
    "conditional_correct_predictions" -> (f3_fire && conditional_candidate && !needs_prediction_correction).asUInt
  ))

  val fetch_count = RegInit(0.U(32.W))
  val cache_hits = RegInit(0.U(32.W))
  val cache_misses = RegInit(0.U(32.W))

  when (f3_fire) {
    fetch_count := fetch_count + 1.U
    when (!f3_inst_exception.asUInt.orR) {
      cache_hits := cache_hits + 1.U
    } .otherwise {
      cache_misses := cache_misses + 1.U
    }
  }

  io.debug.fetch_count := fetch_count
  io.debug.cache_hits := cache_hits
  io.debug.cache_misses := cache_misses
  io.debug.f0_fire := f0_fire
  io.debug.f1_fire := f1_fire
  io.debug.f2_fire := f2_fire
  io.debug.f3_fire := f3_fire
  io.idle := !f0_valid && !f1_valid && !f2_valid && !f3_valid
}
