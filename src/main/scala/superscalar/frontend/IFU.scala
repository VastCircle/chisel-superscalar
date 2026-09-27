package superscalar.frontend

import chisel3._
import chisel3.util._
import freechips.rocketchip.rocket.Causes
import org.chipsalliance.cde.config.Parameters
import superscalar._
import superscalar.common._
import superscalar.frontend.icache._

class ftqRespBundle(implicit p: Parameters) extends SSBundle {
  val pcs = Vec(ssParams.fetchWidth, UInt(ssParams.vaddrBitsExtended.W))
  val ftqPtr = new FtqPtr
  val brInfo = Vec(ssParams.fetchWidth, new BranchDecodeSignals())
  val cfi_idx = Valid(UInt(log2Ceil(ssParams.fetchWidth).W))
  val target = UInt(ssParams.vaddrBitsExtended.W)
  val jalTarget = UInt(ssParams.vaddrBitsExtended.W)
  val inst_mask = Vec(ssParams.fetchWidth, Bool())
}

class toIBufferBundle(implicit p: Parameters) extends SSBundle {
  val ftqPtr = new FtqPtr
  val pc = Vec(ssParams.fetchWidth, UInt(ssParams.xlen.W))
  val insts = Vec(ssParams.fetchWidth, UInt(32.W))
  val validMask = UInt(ssParams.fetchWidth.W)
  val predTaken = Bool()
  val predTarget = UInt(ssParams.xlen.W)
  val predIdx = Valid(UInt(log2Ceil(ssParams.fetchWidth).W))
  val exception = Vec(ssParams.fetchWidth, Bool())
  val exceptionCause = Vec(ssParams.fetchWidth, UInt(16.W))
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
    val fromIcache = Flipped(Decoupled(new ICacheFetchResp(ICacheConfig())))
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

  val currentEpoch = RegInit(0.U(8.W))
  when (redirectFlush) {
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
  f1_flush := redirectFlush || f1_flush_from_bpu

  // A flushed F1 request and all younger F0 requests belong to the killed
  // path. Keep the F0 acceptance condition explicit so pipe control can
  // distinguish a real replacement from a request that must be discarded.
  f0_flush := redirectFlush || f0_flush_from_bpu || f1_flush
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

  io.toIcache.valid := f1_valid && !f1_flush
  io.toIcache.bits := f1_req
  assert(f1_fire === io.toIcache.fire)

  // F1 follows XiangShan's IFU priority: kill the resident first, then accept
  // a non-flushed F0 request, then clear an un-replaced request on fire.
  // `f0_flush` includes `f1_flush`, so a killed F1 cannot be replaced by its
  // younger F0 request in this cycle.
  f1_valid := generatePipeControl(f0_fire, f1_fire, f1_flush, f0_flush)
  when (f0_accept) {
    f1_req := f0_req
  }

  /**
   * ******************************************************************************
   * IFU response stage (F2): ICache response buffer
   * ******************************************************************************
   */
  val f2_resp = Reg(new ICacheFetchResp(ICacheConfig()))
  val f2_flush_from_bpu = f2_valid && (
    io.fromFtq.flushFromBpu.shouldFlushByStage2(f2_resp.ftqPtr) ||
      io.fromFtq.flushFromBpu.shouldFlushByStage3(f2_resp.ftqPtr)
  )
  f2_flush := redirectFlush || f2_flush_from_bpu

  val f3_ptr = Reg(new FtqPtr)
  val f3_flush_from_bpu = f3_valid && (
    io.fromFtq.flushFromBpu.shouldFlushByStage2(f3_ptr) ||
      io.fromFtq.flushFromBpu.shouldFlushByStage3(f3_ptr)
  )
  f3_flush := redirectFlush || f3_flush_from_bpu
  f3_ready := !f3_valid || f3_fire || f3_flush
  f3_fire := f3_valid && io.toIBuffer.ready && !f3_flush

  f2_fire := f2_valid && f3_ready && !f2_flush
  f2_ready := !f2_valid || f2_fire || f2_flush

  val respCurrent = io.fromIcache.bits.epoch === currentEpoch
  val incomingRespFlushFromBpu =
    io.fromFtq.flushFromBpu.shouldFlushByStage2(io.fromIcache.bits.ftqPtr) ||
      io.fromFtq.flushFromBpu.shouldFlushByStage3(io.fromIcache.bits.ftqPtr)
  val dropIncomingResp = !respCurrent || redirectFlush || incomingRespFlushFromBpu
  io.fromIcache.ready := dropIncomingResp || f2_ready
  val takeResp = io.fromIcache.fire && !dropIncomingResp

  // Accept a replacement response in the same cycle as retiring or flushing
  // the current one. Killed and stale responses are consumed but not stored.
  f2_valid := generatePipeControl(takeResp, f2_fire, f2_flush)
  when (takeResp) {
    f2_resp := io.fromIcache.bits
  }

  val icacheRespData = f2_resp.data
  val icacheRespAe = f2_resp.ae
  val icacheRespPf = f2_resp.pf

  val f2_pcs = VecInit((0 until ssParams.fetchWidth).map(i => fetchAlign(f2_resp.startPC) + (i * instBytes).U))
  val f2_base_inst_mask = VecInit.tabulate(ssParams.fetchWidth)(i => f2_resp.fetchMask(i) && (i % 2 == 0).B)
  val f2_has_exception = icacheRespAe || icacheRespPf
  val f2_exception_cause = Mux(icacheRespPf, Causes.fetch_page_fault.U(16.W), Causes.fetch_access.U(16.W))
  val f2_first_valid_idx = PriorityEncoder(f2_base_inst_mask.asUInt)
  val f2_exception_mask = VecInit((0 until ssParams.fetchWidth).map(i => f2_base_inst_mask(i) && f2_first_valid_idx === i.U))
  val f2_inst_mask = VecInit((0 until ssParams.fetchWidth).map(i =>
    Mux(f2_has_exception, f2_exception_mask(i), f2_base_inst_mask(i))
  ))

  val f2_inst = VecInit.tabulate(ssParams.fetchWidth) { i =>
    if (i == ssParams.fetchWidth - 1) 0.U(32.W) else icacheRespData((i + 2) * 16 - 1, i * 16)
  }

  val f2_reqBundle = Wire(new IFURequestBundle)
  f2_reqBundle.startPC := f2_resp.startPC
  f2_reqBundle.fallThroughPC := f2_resp.fallThroughPC
  f2_reqBundle.fetchMask := f2_resp.fetchMask
  f2_reqBundle.cfi_idx := f2_resp.cfi_idx
  f2_reqBundle.predTarget := f2_resp.predTarget

  /**
   * ******************************************************************************
   * IFU Stage 3 (F3): predecode and output
   * ******************************************************************************
   */
  val f3_ftq_req = RegEnable(f2_reqBundle, 0.U.asTypeOf(f2_reqBundle), f2_fire)
  when (f2_fire) {
    f3_ptr := f2_resp.ftqPtr
  }
  val f3_inst = RegEnable(f2_inst, 0.U.asTypeOf(f2_inst), f2_fire)
  val f3_inst_mask = RegEnable(f2_inst_mask, 0.U.asTypeOf(f2_inst_mask), f2_fire)
  val f3_pcs = RegEnable(f2_pcs, 0.U.asTypeOf(f2_pcs), f2_fire)
  val f3_instException = RegEnable(
    VecInit((0 until ssParams.fetchWidth).map(i => f2_has_exception && f2_inst_mask(i))),
    0.U.asTypeOf(Vec(ssParams.fetchWidth, Bool())),
    f2_fire
  )
  val f3_instExceptionCause = RegEnable(
    VecInit((0 until ssParams.fetchWidth).map(i =>
      Mux(f2_has_exception && f2_inst_mask(i), f2_exception_cause, 0.U(16.W))
    )),
    0.U.asTypeOf(Vec(ssParams.fetchWidth, UInt(16.W))),
    f2_fire
  )

  val f3_brsigs = VecInit((0 until ssParams.fetchWidth).map { i =>
    val bpd_decoder = Module(new BranchDecode)
    bpd_decoder.io.inst := f3_inst(i)
    bpd_decoder.io.pc := f3_pcs(i)
    bpd_decoder.io.out
  })

  val cfi_idx_mask = VecInit((0 until ssParams.fetchWidth).map { i =>
    f3_ftq_req.cfi_idx.valid && f3_ftq_req.cfi_idx.bits === i.U
  })
  val before_taken_flags = cfi_idx_mask.scanLeft(false.B)(_ || _).init
  val f3_final_valid_mask = VecInit(f3_inst_mask.zip(before_taken_flags).map {
    case (inst_valid, has_taken_before) => inst_valid && !has_taken_before
  })

  val f3_pred_taken = f3_ftq_req.cfi_idx.valid
  val f3_pred_target = Mux(f3_pred_taken, f3_ftq_req.predTarget, 0.U)
  val f3_instMMIO = VecInit((0 until ssParams.fetchWidth).map(_ => false.B))

  io.toIBuffer.valid := f3_valid && !f3_flush
  io.toIBuffer.bits.ftqPtr := f3_ptr
  io.toIBuffer.bits.pc := f3_pcs
  io.toIBuffer.bits.insts := f3_inst
  io.toIBuffer.bits.validMask := f3_final_valid_mask.asUInt
  io.toIBuffer.bits.predTaken := f3_pred_taken
  io.toIBuffer.bits.predTarget := f3_pred_target
  io.toIBuffer.bits.predIdx := f3_ftq_req.cfi_idx
  io.toIBuffer.bits.exception := f3_instException
  io.toIBuffer.bits.exceptionCause := f3_instExceptionCause
  io.toIBuffer.bits.mmio := f3_instMMIO
  io.toIBuffer.bits.crossPageIPFFix := false.B
  // BPU S2/S3 corrections are FTQ-indexed and are handled by IBuffer's
  // indexed truncation. Only backend/fence flushes clear the whole buffer.
  io.toIBuffer.bits.flush := redirectFlush

  f3_valid := generatePipeControl(f2_fire, f3_fire, f3_flush)

  /**
   * ******************************************************************************
   * IFU writeback to FTQ
   * ******************************************************************************
   */
  val wb_enable = RegNext(f2_fire && !f2_flush, init = false.B) && !f3_flush
  val wb_valid = RegNext(wb_enable, init = false.B)
  val wb_cfi_idx = RegEnable(f3_ftq_req.cfi_idx.bits, wb_enable)
  val wb_cfi_taken = RegEnable(f3_ftq_req.cfi_idx.valid, wb_enable)
  val wb_inst_mask = RegEnable(f3_final_valid_mask.asUInt, wb_enable)
  val wb_pcs = RegEnable(f3_pcs, wb_enable)
  val wb_brInfo = RegEnable(f3_brsigs, wb_enable)
  val wb_ptr = RegEnable(f3_ptr, 0.U.asTypeOf(f3_ptr), wb_enable)

  val ftqResp = Wire(new ftqRespBundle)
  ftqResp.pcs := wb_pcs
  ftqResp.ftqPtr := wb_ptr
  ftqResp.brInfo := wb_brInfo
  ftqResp.cfi_idx.valid := wb_valid && wb_cfi_taken
  ftqResp.cfi_idx.bits := wb_cfi_idx
  ftqResp.inst_mask := wb_inst_mask.asBools
  ftqResp.jalTarget := 0.U
  ftqResp.target := 0.U

  io.ftqResp.valid := wb_valid
  io.ftqResp.bits := ftqResp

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
