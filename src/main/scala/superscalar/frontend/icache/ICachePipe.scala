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
  def tlb_resend: UInt = 2.U(width.W)
  def wait_slot: UInt = 3.U(width.W)
  def wait_fill: UInt = 4.U(width.W)
}

class ICachePipeS1(cacheConfig: ICacheConfig)(implicit p: Parameters) extends SSBundle {
  val req = new ICacheFetchReq
  val set_idx = UInt(cacheConfig.indexBits.W)
  val row_idx = UInt(log2Ceil(cacheConfig.refillCycles).W)
}

class ICachePipeS2(cacheConfig: ICacheConfig, nMSHR: Int)(implicit p: Parameters) extends SSBundle {
  import cacheConfig._

  val action = UInt(ICachePipeAction.width.W)
  val need_alloc = Bool()
  val req = new ICacheFetchReq
  val paddr = UInt(pAddrBits.W)
  val set_idx = UInt(indexBits.W)
  val row_idx = UInt(log2Ceil(refillCycles).W)
  val ae = Bool()
  val pf = Bool()
  val resp_data = UInt(wordBits.W)
  val alloc_tag = UInt(tagBits.W)
  val alloc_repl_way = UInt(log2Ceil(numWays).W)
}

class ICachePipeIO(cacheConfig: ICacheConfig, nMSHR: Int)(implicit p: Parameters) extends Bundle {
  val redirect = Input(Bool())
  val fencei = Input(Bool())
  val tlb = new ITLBReq

  val req = Flipped(Decoupled(new ICacheFetchReq))
  val resp = Decoupled(new ICacheFetchResp(cacheConfig))

  val vb_array = Input(UInt((cacheConfig.numSets * cacheConfig.numWays).W))
  val miss_probe_pblock = Output(UInt((cacheConfig.tagBits + cacheConfig.indexBits).W))
  val miss_probe_valid = Output(Bool())
  val miss_probe_hit = Input(Bool())
  val miss_alloc = Decoupled(new ICacheMissAllocReq(cacheConfig))
  val miss_resp = Input(Valid(new ICacheMissResp(cacheConfig)))

  val read_req = Output(new ICachePipeReadReq(cacheConfig))
  // The backing tag/data arrays may be strict single-port SRAMs.  A false
  // value prevents a new S0 request from firing and keeps the Decoupled
  // request stable until the refill write has completed.
  val read_ready = Input(Bool())
  val tag_read_data = Input(Vec(cacheConfig.numWays, UInt(cacheConfig.tagBits.W)))
  val data_read_data = Input(Vec(cacheConfig.numWays, UInt(cacheConfig.wordBits.W)))
  // Retain the refill payload for a stalled s1 request while synchronous SRAM
  // Q may still contain data from an earlier lookup.
  val refill_tag_write = Input(new ICacheTagWrite(cacheConfig))
  val refill_data_write = Input(new ICacheDataWrite(cacheConfig))

  val alloc_clear_valid = Output(Bool())
  val alloc_clear_way = Output(UInt(log2Ceil(cacheConfig.numWays).W))
  val alloc_clear_set = Output(UInt(cacheConfig.indexBits.W))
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
  val s0_can_go = s1_ready && io.tlb.req.ready && !s0_flush && io.read_ready
  val s0_tlb_req_valid = io.req.valid && s1_ready && !s0_flush && io.read_ready


  io.req.ready := s0_can_go

  val s1_req  = RegEnable(s0_req, s0_fire)
  val s1_set_idx = RegEnable(ICacheUtils.setIndex(cacheConfig, s0_req.start_pc), s0_fire)
  val s1_row_idx = RegEnable(ICacheUtils.rowIndex(cacheConfig, s0_req.start_pc), s0_fire)


  // A refill response is a one-cycle pulse, while the request waiting in
  // s1 may be blocked by s2.  Retain the matching line word until s1 can
  // advance instead of reclassifying the request from a stale SRAM Q value.
  val s1_refill_pending = RegInit(false.B)
  val s1_refill_data = Reg(UInt(wordBits.W))
  val s1_refill_bypass_valid = RegInit(false.B)
  val s1_refill_bypass_set_idx = RegInit(0.U(indexBits.W))
  val s1_refill_bypass_way = Reg(UInt(log2Ceil(numWays).W))
  val s1_refill_bypass_tag = Reg(UInt(tagBits.W))
  val s1_refill_bypass_data = RegInit(0.U.asTypeOf(Vec(refillCycles, UInt(wordBits.W))))



  // Tag/data SRAMs and TLB response all return one cycle later.
  // Hold/bypass keeps them aligned with the request sitting in s1.
  val s1_meta_enable = RegNext(s0_fire, init = false.B)
  val s1_tlb_enable = RegNext(io.tlb.req.fire, init = false.B)
  val s1_tagdata = DataHoldBypass(io.tag_read_data, s1_meta_enable)
  val s1_data_ways = DataHoldBypass(io.data_read_data, s1_meta_enable)
  val s1_tlbresp = DataHoldBypass(io.tlb.resp, s1_tlb_enable)
  val s1_tlb_miss = s1_tlbresp.miss

  // The ITLB response bundle, including PMP, is aligned to the request held in
  // S1 and remains stable while downstream backpressure holds that request.
  val s1_pmp_hold_valid = RegInit(false.B)
  val s1_pmp_hold_exception = RegInit(false.B)
  val s1_pmp_needed = !s1_tlbresp.miss && !s1_tlbresp.exception
  // Consume PMP from the bypassed TLB response so a previous S1 fire cannot
  // suppress the permission result for a back-to-back fetch request.
  val s1_pmp_for_this_req = s1_valid && s1_pmp_needed &&
    !s1_pmp_hold_valid && s1_tlbresp.pmp_valid
  val s1_pmp_available = s1_pmp_hold_valid || s1_pmp_for_this_req
  val s1_pmp_usable = s1_pmp_needed && s1_pmp_available
  val s1_pmp_exception = Mux(s1_pmp_hold_valid,
    s1_pmp_hold_exception, s1_tlbresp.pmp_exception)

  val s1_refill_bypass_match = s1_refill_bypass_valid && s1_refill_bypass_set_idx === s1_set_idx
  val s1_refill_tag = VecInit((0 until numWays).map { way =>
    Mux(s1_refill_bypass_match && s1_refill_bypass_way === way.U,
      s1_refill_bypass_tag, s1_tagdata(way))
  })
  val s1_refill_data_ways = VecInit((0 until numWays).map { way =>
    Mux(s1_refill_bypass_match && s1_refill_bypass_way === way.U,
      s1_refill_bypass_data(s1_row_idx), s1_data_ways(way))
  })



  io.tlb.req.valid := s0_tlb_req_valid || (s1_wait_itlb && s1_tlb_miss)
  io.tlb.req.bits.vaddr := Mux(s1_wait_itlb && s1_tlb_miss, s1_req.start_pc, s0_req.start_pc)
  s0_fire := s0_valid && s0_can_go
  assert(io.req.fire === s0_fire)

  io.read_req.valid := s0_fire
  io.read_req.set_idx := ICacheUtils.setIndex(cacheConfig, s0_req.start_pc)
  io.read_req.row_idx := ICacheUtils.rowIndex(cacheConfig, s0_req.start_pc)
  io.alloc_clear_valid := false.B
  io.alloc_clear_way := 0.U
  io.alloc_clear_set := 0.U
  io.miss_probe_pblock := 0.U
  io.miss_probe_valid := false.B
  io.miss_alloc.valid := false.B
  io.miss_alloc.bits.paddr := s2.paddr
  io.miss_alloc.bits.set_idx := s2.set_idx
  io.miss_alloc.bits.tag := s2.alloc_tag
  io.miss_alloc.bits.repl_way := s2.alloc_repl_way

  // ========== Stage 1: tag compare and miss classification ==========
  s1_valid := generatePipeControl(s0_fire,s1_fire,s1_flush)

  // Keep the request resident in s1 while ITLB translation is still missing.
  // Once translation succeeds, the held tag/data read can be classified and
  // forwarded to s2 without bouncing back through s0.
  val s1_can_advance = !s1_tlbresp.miss && s2_ready && io.read_ready &&
    (!s1_pmp_needed || s1_pmp_usable)
  s1_fire := s1_valid && s1_can_advance


  val s1_to_s2 = WireInit(0.U.asTypeOf(new ICachePipeS2(cacheConfig, nMSHR)))

    // VIPT-style flow:
    // - set/row comes from virtual address in s0
    // - tag compare uses translated physical address in s1
  val s1_paddr = s1_tlbresp.paddr
  val s1_pblock = ICacheUtils.blockAddr(cacheConfig, s1_paddr)
  val s1_ae = (s1_tlbresp.exception && !ICacheUtils.pageFault(s1_tlbresp.exc_cause)) ||
    (s1_pmp_usable && s1_pmp_exception)
  val s1_pf = s1_tlbresp.exception && ICacheUtils.pageFault(s1_tlbresp.exc_cause)
  val s1_req_tag = ICacheUtils.tagOf(cacheConfig, s1_paddr)


  val s1_hit_vec = Wire(Vec(numWays, Bool()))
  for (w <- 0 until numWays) {
    val vb_idx = Cat(w.U(log2Ceil(numWays).W), s1_set_idx)
    s1_hit_vec(w) := io.vb_array(vb_idx) && s1_refill_tag(w) === s1_req_tag
  }

  val s1_cache_hit = s1_hit_vec.asUInt.orR
  val s1_cache_data = Mux(s1_cache_hit, Mux1H(s1_hit_vec, s1_refill_data_ways), 0.U)


  io.miss_probe_pblock := s1_pblock
  io.miss_probe_valid := s1_valid && !s1_tlbresp.miss && !s1_ae && !s1_pf
  val s1_has_same_block_mshr = io.miss_probe_hit
  val s1_miss_resp_hit = io.miss_resp.valid && io.miss_resp.bits.pblock === s1_pblock
  val s1_refill_hit = s1_refill_pending || s1_miss_resp_hit
  val s1_refill_resp_data = Mux(
    s1_refill_pending,
    s1_refill_data,
    io.miss_resp.bits.data(s1_row_idx)
  )
  // Count one translated classification, not every held-valid cycle.
  val perf_classified = s1_fire && !s1_flush && !s1_ae && !s1_pf
  superscalar.perf.PerformanceAnalysis.observe("icache", Seq(
    "req_valid" -> io.req.valid.asUInt,
    "req_fire" -> io.req.fire.asUInt,
    "req_blocked" -> (io.req.valid && !io.req.ready).asUInt,
    "resp_valid" -> io.resp.valid.asUInt,
    "resp_fire" -> io.resp.fire.asUInt,
    "resp_blocked" -> (io.resp.valid && !io.resp.ready).asUInt,
    "s1_held" -> (s1_valid && !s1_fire && !s1_flush).asUInt,
    "s2_wait_slot" -> (s2_valid && !s2_flush && s2.action === ICachePipeAction.wait_slot).asUInt,
    "s2_wait_fill" -> (s2_valid && !s2_flush && s2.action === ICachePipeAction.wait_fill).asUInt,
    "probe_accepts" -> io.req.fire.asUInt,
    "classified" -> perf_classified.asUInt,
    "tag_hits" -> (perf_classified && s1_cache_hit).asUInt,
    "tag_misses" -> (perf_classified && !s1_cache_hit).asUInt,
    "refill_bypass" -> (perf_classified && s1_refill_hit).asUInt,
    "array_service" -> (perf_classified && !s1_refill_hit && s1_cache_hit).asUInt,
    "miss_wait" -> (perf_classified && !s1_refill_hit && !s1_cache_hit).asUInt,
    "existing_mshr_wait" -> (perf_classified && !s1_refill_hit && !s1_cache_hit && s1_has_same_block_mshr).asUInt,
    "miss_allocations" -> io.miss_alloc.fire.asUInt,
    "refill_lines" -> io.refill_tag_write.valid.asUInt,
    "tlb_wait_cycles" -> (s1_valid && !s1_flush && s1_tlbresp.miss).asUInt,
    "array_wait_cycles" -> (s1_valid && !s1_flush && !io.read_ready).asUInt,
    "mshr_slot_wait_cycles" -> (s2_valid && !s2_flush && s2.action === ICachePipeAction.wait_slot).asUInt,
    "refill_wait_cycles" -> (s2_valid && !s2_flush && s2.action === ICachePipeAction.wait_fill).asUInt
  ))
  val s1_repl_way = if (isDM) 0.U else LFSR(16)(log2Ceil(numWays) - 1, 0)

  val s1_resp = WireDefault(0.U.asTypeOf(new ICachePipeS2(cacheConfig, nMSHR)))
  s1_resp.action := ICachePipeAction.nop
  s1_resp.need_alloc := false.B
  s1_resp.req := s1_req
  s1_resp.paddr := s1_paddr
  s1_resp.set_idx := s1_set_idx
  s1_resp.row_idx := s1_row_idx
  s1_resp.ae := s1_ae
  s1_resp.pf := s1_pf
  s1_resp.resp_data := 0.U
  s1_resp.alloc_tag := s1_req_tag
  s1_resp.alloc_repl_way := s1_repl_way

  // Decision priority:
  // 1. TLB miss -> keep the request local and resend translation
  // 2. exception -> respond immediately
  // 3. refill completed this cycle -> bypass from miss response
  // 4. cache hit -> respond from SRAM read
  // 5. same block already refilling -> wait for that refill
  // 6. otherwise -> wait for an MSHR and let s2 allocate it
  when(s1_tlbresp.miss) {
    s1_resp.action := ICachePipeAction.tlb_resend
  }.elsewhen(s1_ae || s1_pf) {
    s1_resp.action := ICachePipeAction.resp
  }.elsewhen(s1_refill_hit) {
    s1_resp.action := ICachePipeAction.resp
    s1_resp.resp_data := s1_refill_resp_data
  }.elsewhen(s1_cache_hit) {
    s1_resp.action := ICachePipeAction.resp
    s1_resp.resp_data := s1_cache_data
  }.elsewhen(s1_has_same_block_mshr) {
    s1_resp.action := ICachePipeAction.wait_fill
  }.otherwise {
    s1_resp.action := ICachePipeAction.wait_slot
    s1_resp.need_alloc := true.B
  }


  s1_to_s2 := s1_resp

  // ========== Stage 2: wait/resp state ==========

  s2_valid := generatePipeControl(s1_fire, s2_fire, s2_flush)
  when(s1_fire) {
    s2 := s1_to_s2
  }

  // S1 owns translation/PMP classification. S2 only waits for its already
  // aligned outcome; repeating the delayed PMP pulse here can associate an
  // older request's pulse with a newer request under backpressure.
  val s2_can_advance = MuxLookup(s2.action, false.B)(Seq(
    ICachePipeAction.resp -> io.resp.ready,
    ICachePipeAction.tlb_resend -> true.B
  ))
  s2_ready := !s2_valid || s2_can_advance

  s2_fire := s2_valid && s2_can_advance

  val s2_miss_resp_hit = io.miss_resp.valid && io.miss_resp.bits.pblock === ICacheUtils.blockAddr(cacheConfig, s2.paddr)
  val s2_miss_resp_data = io.miss_resp.bits.data(s2.row_idx)
  io.miss_alloc.valid := s2_valid && s2.action === ICachePipeAction.wait_slot &&
    s2.need_alloc && !s2.ae && !io.redirect && !io.fencei
  val s2_alloc_fire = io.miss_alloc.fire

  switch(s2.action) {
    is(ICachePipeAction.wait_slot) {
      // Misses wait here until an MSHR opens, then allocate and advance.
      when(s2_alloc_fire) {
        io.alloc_clear_valid := true.B
        io.alloc_clear_way := s2.alloc_repl_way
        io.alloc_clear_set := s2.set_idx

        s2.need_alloc := false.B
        s2.action := ICachePipeAction.wait_fill
      }
    }

    is(ICachePipeAction.wait_fill) {
      // Same-block merge and self-allocated miss both wait here.
      when(s2_miss_resp_hit && s2_valid && !s2.ae) {
        s2.action := ICachePipeAction.resp
        s2.resp_data := s2_miss_resp_data
      }
    }
  }

  io.resp.valid := s2_valid && s2.action === ICachePipeAction.resp &&
    !io.redirect && !io.fencei
  io.resp.bits.ftq_ptr := s2.req.ftq_ptr
  io.resp.bits.epoch := s2.req.epoch
  io.resp.bits.start_pc := s2.req.start_pc
  io.resp.bits.fall_through_pc := s2.req.fall_through_pc
  io.resp.bits.fetch_mask := s2.req.fetch_mask
  io.resp.bits.cfi_idx := s2.req.cfi_idx
  io.resp.bits.pred_target := s2.req.pred_target
  io.resp.bits.raw_pred_valid := s2.req.raw_pred_valid
  io.resp.bits.raw_pred_taken := s2.req.raw_pred_taken
  io.resp.bits.data := s2.resp_data
  io.resp.bits.ae := s2.ae
  io.resp.bits.pf := s2.pf

  when(io.redirect || io.fencei) {
    s1_refill_pending := false.B
  }.elsewhen(s1_fire) {
    s1_refill_pending := false.B
  }.elsewhen(s1_valid && !s1_refill_pending && s1_miss_resp_hit) {
    s1_refill_pending := true.B
    s1_refill_data := io.miss_resp.bits.data(s1_row_idx)
  }

  when(io.redirect || io.fencei) {
    s1_refill_bypass_valid := false.B
  }.elsewhen(io.refill_tag_write.valid && io.refill_data_write.valid) {
    s1_refill_bypass_valid := true.B
    s1_refill_bypass_set_idx := io.refill_tag_write.set_idx
    s1_refill_bypass_way := io.refill_tag_write.way
    s1_refill_bypass_tag := io.refill_tag_write.tag
    s1_refill_bypass_data := io.refill_data_write.data
  }.elsewhen(s1_fire) {
    s1_refill_bypass_valid := false.B
  }

  when(io.redirect || io.fencei || s1_fire || s1_tlb_miss || s1_tlbresp.exception) {
    s1_pmp_hold_valid := false.B
  } .elsewhen(s1_pmp_for_this_req && !s1_fire && !s1_flush) {
    s1_pmp_hold_valid := true.B
    s1_pmp_hold_exception := s1_tlbresp.pmp_exception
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
