package superscalar.frontend.icache

import chisel3._
import chisel3.util._
import chisel3.util.random.LFSR
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.mmu.ITLBReq
import utility.DataHoldBypass
import utility.MaskedRegMap.generate

object ICachePipeAction {
  // `s2` owns the current request outcome.
  // `waitFill` / `waitSlot` are blocking states: the frontend request stays here
  // until refill completes or a free MSHR appears.
  val width = 3
  def nop: UInt = 0.U(width.W)
  def resp: UInt = 1.U(width.W)
  def tlbResend: UInt = 2.U(width.W)
  def waitSlot: UInt = 3.U(width.W)
  def waitFill: UInt = 4.U(width.W)
}

class ICachePipeS1(cacheConfig: ICacheConfig)(implicit p: Parameters) extends SSBundle {
  val req = new ICacheFetchReq
  val setIdx = UInt(cacheConfig.indexBits.W)
  val rowIdx = UInt(log2Ceil(cacheConfig.refillCycles).W)
}

class ICachePipeS2(cacheConfig: ICacheConfig, nMSHR: Int)(implicit p: Parameters) extends SSBundle {
  import cacheConfig._

  val action = UInt(ICachePipeAction.width.W)
  val needAlloc = Bool()
  val req = new ICacheFetchReq
  val paddr = UInt(PAddrBits.W)
  val setIdx = UInt(indexBits.W)
  val rowIdx = UInt(log2Ceil(refillCycles).W)
  val ae = Bool()
  val pf = Bool()
  val respData = UInt(wordBits.W)
  val allocTag = UInt(tagBits.W)
  val allocReplWay = UInt(log2Ceil(numWays).W)
}

class ICachePipeIO(cacheConfig: ICacheConfig, nMSHR: Int)(implicit p: Parameters) extends Bundle {
  val redirect = Input(Bool())
  val fencei = Input(Bool())
  val tlb = new ITLBReq

  val req = Flipped(Decoupled(new ICacheFetchReq))
  val resp = Decoupled(new ICacheFetchResp(cacheConfig))

  val vbArray = Input(UInt((cacheConfig.numSets * cacheConfig.numWays).W))
  val missProbePblock = Output(UInt((cacheConfig.tagBits + cacheConfig.indexBits).W))
  val missProbeValid = Output(Bool())
  val missProbeHit = Input(Bool())
  val missAlloc = Decoupled(new ICacheMissAllocReq(cacheConfig))
  val missResp = Input(Valid(new ICacheMissResp(cacheConfig)))

  val readReq = Output(new ICachePipeReadReq(cacheConfig))
  // The backing tag/data arrays may be strict single-port SRAMs.  A false
  // value prevents a new S0 request from firing and keeps the Decoupled
  // request stable until the refill write has completed.
  val readReady = Input(Bool())
  val tagReadData = Input(Vec(cacheConfig.numWays, UInt(cacheConfig.tagBits.W)))
  val dataReadData = Input(Vec(cacheConfig.numWays, UInt(cacheConfig.wordBits.W)))
  // Retain the refill payload for a stalled s1 request while synchronous SRAM
  // Q may still contain data from an earlier lookup.
  val refillTagWrite = Input(new ICacheTagWrite(cacheConfig))
  val refillDataWrite = Input(new ICacheDataWrite(cacheConfig))

  val allocClearValid = Output(Bool())
  val allocClearWay = Output(UInt(log2Ceil(cacheConfig.numWays).W))
  val allocClearSet = Output(UInt(cacheConfig.indexBits.W))
}

class ICachePipe(cacheConfig: ICacheConfig, nMSHR: Int)(implicit p: Parameters) extends SSModule {
  import cacheConfig._

  val io = IO(new ICachePipeIO(cacheConfig, nMSHR))

  // This is still a blocking demand pipe:
  // one frontend fetch request may sit in the demand pipeline at a time, while
  // backend refills continue independently in the MSHR / miss-unit path.
  // Stage 0 is flow-through: a frontend request is only accepted when the
  // TLB/SRAM lookup can launch in the same cycle.
  val s1_wait_itlb = RegInit(false.B)
  val s1_ready,s2_ready = WireInit(false.B)
  val s0_fire,s1_fire,s2_fire = WireInit(false.B)
  val s0_flush,s1_flush ,s2_flush = WireInit(false.B)
  val s1_valid,s2_valid = WireInit(false.B)
  val s2 = RegInit(0.U.asTypeOf(new ICachePipeS2(cacheConfig, nMSHR)))

  // ========== Stage 0: request arbitration and TLB / SRAM lookup ==========
  s0_flush := io.redirect || io.fencei
  s1_flush := io.redirect || io.fencei
  s2_flush := io.redirect || io.fencei 

  val s0_valid = io.req.valid
  val s0_req = io.req.bits
  s1_ready := !s1_valid || s1_fire
  val s0_can_go = s1_ready && io.tlb.req.ready && !s0_flush && io.readReady
  val s0_tlb_req_valid = io.req.valid && s1_ready && !s0_flush && io.readReady


  io.req.ready := s0_can_go

  val s1_req  = RegEnable(s0_req, s0_fire)
  val s1_setIdx = RegEnable(ICacheUtils.setIndex(cacheConfig, s0_req.startPC), s0_fire)
  val s1_rowIdx = RegEnable(ICacheUtils.rowIndex(cacheConfig, s0_req.startPC), s0_fire)


  // A refill response is a one-cycle pulse, while the request waiting in
  // s1 may be blocked by s2.  Retain the matching line word until s1 can
  // advance instead of reclassifying the request from a stale SRAM Q value.
  val s1_refillPending = RegInit(false.B)
  val s1_refillData = Reg(UInt(wordBits.W))
  val s1_refillBypassValid = RegInit(false.B)
  val s1_refillBypassSetIdx = RegInit(0.U(indexBits.W))
  val s1_refillBypassWay = Reg(UInt(log2Ceil(numWays).W))
  val s1_refillBypassTag = Reg(UInt(tagBits.W))
  val s1_refillBypassData = RegInit(0.U.asTypeOf(Vec(refillCycles, UInt(wordBits.W))))



  // Tag/data SRAMs and TLB response all return one cycle later.
  // Hold/bypass keeps them aligned with the request sitting in s1.
  val s1_meta_enable = RegNext(s0_fire, init = false.B)
  val s1_tlb_enable = RegNext(io.tlb.req.fire, init = false.B)
  val s1_tagdata = DataHoldBypass(io.tagReadData, s1_meta_enable)
  val s1_dataWays = DataHoldBypass(io.dataReadData, s1_meta_enable)
  val s1_tlbresp = DataHoldBypass(io.tlb.resp, s1_tlb_enable)
  val s1_tlbMiss = s1_tlbresp.miss

  // The ITLB response bundle, including PMP, is aligned to the request held in
  // S1 and remains stable while downstream backpressure holds that request.
  val s1_pmp_hold_valid = RegInit(false.B)
  val s1_pmp_hold_exception = RegInit(false.B)
  val s1_pmp_needed = !s1_tlbresp.miss && !s1_tlbresp.exception
  // Consume PMP from the bypassed TLB response so a previous S1 fire cannot
  // suppress the permission result for a back-to-back fetch request.
  val s1_pmp_for_this_req = s1_valid && s1_pmp_needed &&
    !s1_pmp_hold_valid && s1_tlbresp.pmpValid
  val s1_pmp_available = s1_pmp_hold_valid || s1_pmp_for_this_req
  val s1_pmp_usable = s1_pmp_needed && s1_pmp_available
  val s1_pmp_exception = Mux(s1_pmp_hold_valid,
    s1_pmp_hold_exception, s1_tlbresp.pmpException)

  val s1_refillBypassMatch = s1_refillBypassValid && s1_refillBypassSetIdx === s1_setIdx
  val s1_refillTag = VecInit((0 until numWays).map { way =>
    Mux(s1_refillBypassMatch && s1_refillBypassWay === way.U,
      s1_refillBypassTag, s1_tagdata(way))
  })
  val s1_refillDataWays = VecInit((0 until numWays).map { way =>
    Mux(s1_refillBypassMatch && s1_refillBypassWay === way.U,
      s1_refillBypassData(s1_rowIdx), s1_dataWays(way))
  })



  io.tlb.req.valid := s0_tlb_req_valid || (s1_wait_itlb && s1_tlbMiss)
  io.tlb.req.bits.vaddr := Mux(s1_wait_itlb && s1_tlbMiss, s1_req.startPC, s0_req.startPC)
  s0_fire := s0_valid && s0_can_go
  assert(io.req.fire === s0_fire)

  io.readReq.valid := s0_fire
  io.readReq.setIdx := ICacheUtils.setIndex(cacheConfig, s0_req.startPC)
  io.readReq.rowIdx := ICacheUtils.rowIndex(cacheConfig, s0_req.startPC)
  io.allocClearValid := false.B
  io.allocClearWay := 0.U
  io.allocClearSet := 0.U
  io.missProbePblock := 0.U
  io.missProbeValid := false.B
  io.missAlloc.valid := false.B
  io.missAlloc.bits.paddr := s2.paddr
  io.missAlloc.bits.setIdx := s2.setIdx
  io.missAlloc.bits.tag := s2.allocTag
  io.missAlloc.bits.replWay := s2.allocReplWay

  // ========== Stage 1: tag compare and miss classification ==========
  s1_valid := generatePipeControl(s0_fire,s1_fire,s1_flush)

  // Keep the request resident in s1 while ITLB translation is still missing.
  // Once translation succeeds, the held tag/data read can be classified and
  // forwarded to s2 without bouncing back through s0.
  val s1_canAdvance = !s1_tlbresp.miss && s2_ready && io.readReady &&
    (!s1_pmp_needed || s1_pmp_usable)
  s1_fire := s1_valid && s1_canAdvance


  val s1ToS2 = WireInit(0.U.asTypeOf(new ICachePipeS2(cacheConfig, nMSHR)))

    // VIPT-style flow:
    // - set/row comes from virtual address in s0
    // - tag compare uses translated physical address in s1
  val s1_paddr = s1_tlbresp.paddr
  val s1_pblock = ICacheUtils.blockAddr(cacheConfig, s1_paddr)
  val s1_ae = (s1_tlbresp.exception && !ICacheUtils.pageFault(s1_tlbresp.excCause)) ||
    (s1_pmp_usable && s1_pmp_exception)
  val s1_pf = s1_tlbresp.exception && ICacheUtils.pageFault(s1_tlbresp.excCause)
  val s1_reqTag = ICacheUtils.tagOf(cacheConfig, s1_paddr)


  val s1_hitVec = Wire(Vec(numWays, Bool()))
  for (w <- 0 until numWays) {
    val vbIdx = Cat(w.U(log2Ceil(numWays).W), s1_setIdx)
    s1_hitVec(w) := io.vbArray(vbIdx) && s1_refillTag(w) === s1_reqTag
  }

  val s1_cacheHit = s1_hitVec.asUInt.orR
  val s1_cacheData = Mux(s1_cacheHit, Mux1H(s1_hitVec, s1_refillDataWays), 0.U)


  io.missProbePblock := s1_pblock
  io.missProbeValid := s1_valid && !s1_tlbresp.miss && !s1_ae && !s1_pf
  val s1_hasSameBlockMshr = io.missProbeHit
  val s1_missRespHit = io.missResp.valid && io.missResp.bits.pblock === s1_pblock
  val s1_refillHit = s1_refillPending || s1_missRespHit
  val s1_refillRespData = Mux(
    s1_refillPending,
    s1_refillData,
    io.missResp.bits.data(s1_rowIdx)
  )
  // Count one translated classification, not every held-valid cycle.
  val perfClassified = s1_fire && !s1_flush && !s1_ae && !s1_pf
  superscalar.perf.PerformanceAnalysis.observe("icache", Seq(
    "req_valid" -> io.req.valid.asUInt,
    "req_fire" -> io.req.fire.asUInt,
    "req_blocked" -> (io.req.valid && !io.req.ready).asUInt,
    "resp_valid" -> io.resp.valid.asUInt,
    "resp_fire" -> io.resp.fire.asUInt,
    "resp_blocked" -> (io.resp.valid && !io.resp.ready).asUInt,
    "s1_held" -> (s1_valid && !s1_fire && !s1_flush).asUInt,
    "s2_wait_slot" -> (s2_valid && !s2_flush && s2.action === ICachePipeAction.waitSlot).asUInt,
    "s2_wait_fill" -> (s2_valid && !s2_flush && s2.action === ICachePipeAction.waitFill).asUInt,
    "probe_accepts" -> io.req.fire.asUInt,
    "classified" -> perfClassified.asUInt,
    "tag_hits" -> (perfClassified && s1_cacheHit).asUInt,
    "tag_misses" -> (perfClassified && !s1_cacheHit).asUInt,
    "refill_bypass" -> (perfClassified && s1_refillHit).asUInt,
    "array_service" -> (perfClassified && !s1_refillHit && s1_cacheHit).asUInt,
    "miss_wait" -> (perfClassified && !s1_refillHit && !s1_cacheHit).asUInt,
    "existing_mshr_wait" -> (perfClassified && !s1_refillHit && !s1_cacheHit && s1_hasSameBlockMshr).asUInt,
    "miss_allocations" -> io.missAlloc.fire.asUInt,
    "refill_lines" -> io.refillTagWrite.valid.asUInt,
    "tlb_wait_cycles" -> (s1_valid && !s1_flush && s1_tlbresp.miss).asUInt,
    "array_wait_cycles" -> (s1_valid && !s1_flush && !io.readReady).asUInt,
    "mshr_slot_wait_cycles" -> (s2_valid && !s2_flush && s2.action === ICachePipeAction.waitSlot).asUInt,
    "refill_wait_cycles" -> (s2_valid && !s2_flush && s2.action === ICachePipeAction.waitFill).asUInt
  ))
  val s1_replWay = if (isDM) 0.U else LFSR(16)(log2Ceil(numWays) - 1, 0)

  val s1_resp = WireDefault(0.U.asTypeOf(new ICachePipeS2(cacheConfig, nMSHR)))
  s1_resp.action := ICachePipeAction.nop
  s1_resp.needAlloc := false.B
  s1_resp.req := s1_req
  s1_resp.paddr := s1_paddr
  s1_resp.setIdx := s1_setIdx
  s1_resp.rowIdx := s1_rowIdx
  s1_resp.ae := s1_ae
  s1_resp.pf := s1_pf
  s1_resp.respData := 0.U
  s1_resp.allocTag := s1_reqTag
  s1_resp.allocReplWay := s1_replWay

  // Decision priority:
  // 1. TLB miss -> keep the request local and resend translation
  // 2. exception -> respond immediately
  // 3. refill completed this cycle -> bypass from miss response
  // 4. cache hit -> respond from SRAM read
  // 5. same block already refilling -> wait for that refill
  // 6. otherwise -> wait for an MSHR and let s2 allocate it
  when(s1_tlbresp.miss) {
    s1_resp.action := ICachePipeAction.tlbResend
  }.elsewhen(s1_ae || s1_pf) {
    s1_resp.action := ICachePipeAction.resp
  }.elsewhen(s1_refillHit) {
    s1_resp.action := ICachePipeAction.resp
    s1_resp.respData := s1_refillRespData
  }.elsewhen(s1_cacheHit) {
    s1_resp.action := ICachePipeAction.resp
    s1_resp.respData := s1_cacheData
  }.elsewhen(s1_hasSameBlockMshr) {
    s1_resp.action := ICachePipeAction.waitFill
  }.otherwise {
    s1_resp.action := ICachePipeAction.waitSlot
    s1_resp.needAlloc := true.B
  }


  s1ToS2 := s1_resp

  // ========== Stage 2: wait/resp state ==========

  s2_valid := generatePipeControl(s1_fire, s2_fire, s2_flush)
  when(s1_fire) {
    s2 := s1ToS2
  }

  // S1 owns translation/PMP classification. S2 only waits for its already
  // aligned outcome; repeating the delayed PMP pulse here can associate an
  // older request's pulse with a newer request under backpressure.
  val s2_canAdvance = MuxLookup(s2.action, false.B)(Seq(
    ICachePipeAction.resp -> io.resp.ready,
    ICachePipeAction.tlbResend -> true.B
  ))
  s2_ready := !s2_valid || s2_canAdvance

  s2_fire := s2_valid && s2_canAdvance

  val s2_miss_resp_hit = io.missResp.valid && io.missResp.bits.pblock === ICacheUtils.blockAddr(cacheConfig, s2.paddr)
  val s2_MissRespData = io.missResp.bits.data(s2.rowIdx)
  io.missAlloc.valid := s2_valid && s2.action === ICachePipeAction.waitSlot &&
    s2.needAlloc && !s2.ae && !io.redirect && !io.fencei
  val s2_allocFire = io.missAlloc.fire

  switch(s2.action) {
    is(ICachePipeAction.waitSlot) {
      // Misses wait here until an MSHR opens, then allocate and advance.
      when(s2_allocFire) {
        io.allocClearValid := true.B
        io.allocClearWay := s2.allocReplWay
        io.allocClearSet := s2.setIdx

        s2.needAlloc := false.B
        s2.action := ICachePipeAction.waitFill
      }
    }

    is(ICachePipeAction.waitFill) {
      // Same-block merge and self-allocated miss both wait here.
      when(s2_miss_resp_hit && s2_valid && !s2.ae) {
        s2.action := ICachePipeAction.resp
        s2.respData := s2_MissRespData
      }
    }
  }

  io.resp.valid := s2_valid && s2.action === ICachePipeAction.resp &&
    !io.redirect && !io.fencei
  io.resp.bits.ftqPtr := s2.req.ftqPtr
  io.resp.bits.epoch := s2.req.epoch
  io.resp.bits.startPC := s2.req.startPC
  io.resp.bits.fallThroughPC := s2.req.fallThroughPC
  io.resp.bits.fetchMask := s2.req.fetchMask
  io.resp.bits.cfi_idx := s2.req.cfi_idx
  io.resp.bits.predTarget := s2.req.predTarget
  io.resp.bits.rawPredValid := s2.req.rawPredValid
  io.resp.bits.rawPredTaken := s2.req.rawPredTaken
  io.resp.bits.data := s2.respData
  io.resp.bits.ae := s2.ae
  io.resp.bits.pf := s2.pf

  when(io.redirect || io.fencei) {
    s1_refillPending := false.B
  }.elsewhen(s1_fire) {
    s1_refillPending := false.B
  }.elsewhen(s1_valid && !s1_refillPending && s1_missRespHit) {
    s1_refillPending := true.B
    s1_refillData := io.missResp.bits.data(s1_rowIdx)
  }

  when(io.redirect || io.fencei) {
    s1_refillBypassValid := false.B
  }.elsewhen(io.refillTagWrite.valid && io.refillDataWrite.valid) {
    s1_refillBypassValid := true.B
    s1_refillBypassSetIdx := io.refillTagWrite.setIdx
    s1_refillBypassWay := io.refillTagWrite.way
    s1_refillBypassTag := io.refillTagWrite.tag
    s1_refillBypassData := io.refillDataWrite.data
  }.elsewhen(s1_fire) {
    s1_refillBypassValid := false.B
  }

  when(io.redirect || io.fencei || s1_fire || s1_tlbMiss || s1_tlbresp.exception) {
    s1_pmp_hold_valid := false.B
  } .elsewhen(s1_pmp_for_this_req && !s1_fire && !s1_flush) {
    s1_pmp_hold_valid := true.B
    s1_pmp_hold_exception := s1_tlbresp.pmpException
  }


  when(io.redirect || io.fencei) {
    // Redirect only flushes the frontend demand state.
    // Existing backend refills keep running and may still populate the cache.
    s1_wait_itlb := false.B
  }.otherwise {
    when(s1_flush) {
      s1_wait_itlb := false.B
    }.elsewhen(s1_valid && s1_tlbresp.miss) {
      s1_wait_itlb := true.B
    }.elsewhen(s1_fire) {
      s1_wait_itlb := false.B
    }
  }


}
