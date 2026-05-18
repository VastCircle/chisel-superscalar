package superscalar.frontend.icache

import chisel3._
import chisel3.util._
import chisel3.util.random.LFSR
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.mmu.ITLBReq
import utility.DataHoldBypass

object ICachePipeAction {
  // `s2` owns the current request outcome.
  // `waitFill` / `waitSlot` are blocking states: the frontend request stays here
  // until refill completes or a free MSHR appears.
  val width = 3
  def nop: UInt = 0.U(width.W)
  def resp: UInt = 1.U(width.W)
  def allocMiss: UInt = 2.U(width.W)
  def tlbResend: UInt = 3.U(width.W)
  def waitSlot: UInt = 4.U(width.W)
  def waitFill: UInt = 5.U(width.W)
}

class ICachePipeS1(cacheConfig: ICacheConfig)(implicit p: Parameters) extends SSBundle {
  val req = new ICacheFetchReq
  val setIdx = UInt(cacheConfig.indexBits.W)
  val rowIdx = UInt(log2Ceil(cacheConfig.refillCycles).W)
}

class ICachePipeS2(cacheConfig: ICacheConfig, nMSHR: Int)(implicit p: Parameters) extends SSBundle {
  import cacheConfig._

  val action = UInt(ICachePipeAction.width.W)
  val req = new ICacheFetchReq
  val paddr = UInt(PAddrBits.W)
  val setIdx = UInt(indexBits.W)
  val rowIdx = UInt(log2Ceil(refillCycles).W)
  val ae = Bool()
  val pf = Bool()
  val respData = UInt(wordBits.W)
  val mshrIdx = UInt(mshrBits.W)
  val allocTag = UInt(tagBits.W)
  val allocReplWay = UInt(log2Ceil(numWays).W)
}

class ICachePipeIO(cacheConfig: ICacheConfig, nMSHR: Int)(implicit p: Parameters) extends Bundle {
  val redirect = Input(Bool())
  val tlb = new ITLBReq

  val req = Flipped(Decoupled(new ICacheFetchReq))
  val resp = Decoupled(new ICacheFetchResp(cacheConfig))

  val vbArray = Input(UInt((cacheConfig.numSets * cacheConfig.numWays).W))
  val mshrs = Input(Vec(nMSHR, new ICacheMshrState(cacheConfig)))
  val missResp = Input(Valid(new ICacheMissResp(cacheConfig)))

  val readReq = Output(new ICachePipeReadReq(cacheConfig))
  val tagReadData = Input(Vec(cacheConfig.numWays, UInt(cacheConfig.tagBits.W)))
  val dataReadData = Input(Vec(cacheConfig.numWays, UInt(cacheConfig.wordBits.W)))

  val allocClearValid = Output(Bool())
  val allocClearWay = Output(UInt(log2Ceil(cacheConfig.numWays).W))
  val allocClearSet = Output(UInt(cacheConfig.indexBits.W))

  val mshrWrite = Output(new ICacheMshrWrite(cacheConfig, nMSHR))
}

class ICachePipe(cacheConfig: ICacheConfig, nMSHR: Int)(implicit p: Parameters) extends SSModule {
  import cacheConfig._

  val io = IO(new ICachePipeIO(cacheConfig, nMSHR))

  // This is a blocking demand pipe with explicit s0/s1/s2 registers.
  // Only one frontend fetch request is live here at a time.
  // Backend refills can still continue in parallel in the MSHR/missUnit path.
  val s0Valid = RegInit(false.B)
  val s0Req = Reg(new ICacheFetchReq)

  // TLB miss is retried locally in the pipe. We do not allocate an MSHR for it.
  val tlbReplayValid = RegInit(false.B)
  val tlbReplayReq = Reg(new ICacheFetchReq)

  val s1Valid = RegInit(false.B)
  val s1 = Reg(new ICachePipeS1(cacheConfig))

  val s2Valid = RegInit(false.B)
  val s2 = Reg(new ICachePipeS2(cacheConfig, nMSHR))
  private def selectMshr(mask: Vec[Bool]): UInt = {
    if (nMSHR == 1) 0.U(cacheConfig.mshrBits.W) else PriorityEncoder(mask)
  }

  val pipeBusy = s0Valid || s1Valid || s2Valid
  val s2FreeMshrMask = VecInit((0 until nMSHR).map(i => !io.mshrs(i).valid))
  val s2HasFreeMshr = s2FreeMshrMask.asUInt.orR
  val s2FreeMshrIdx = selectMshr(s2FreeMshrMask)
  val s2MissRespHit = io.missResp.valid && io.missResp.bits.pblock === ICacheUtils.blockAddr(cacheConfig, s2.paddr)
  val s2MissRespData = io.missResp.bits.data(s2.rowIdx)

  // Frontend backpressure is intentionally simple:
  // when any request is already in s0/s1/s2, new demand traffic must wait.
  val takeReplay = !io.redirect && !pipeBusy && tlbReplayValid
  io.req.ready := !io.redirect && !tlbReplayValid && !pipeBusy
  val takeNewReq = io.req.fire
  val inputTaken = takeReplay || takeNewReq

  val inputReq = WireDefault(0.U.asTypeOf(new ICacheFetchReq))
  when(takeReplay) {
    inputReq := tlbReplayReq
  }.elsewhen(takeNewReq) {
    inputReq := io.req.bits
  }

  val s0IssueValid = s0Valid || (!s0Valid && inputTaken)
  val s0IssueReq = WireDefault(s0Req)
  when(!s0Valid) {
    s0IssueReq := inputReq
  }

  io.tlb.req.valid := s0IssueValid && !s1Valid && !io.redirect
  io.tlb.req.bits.vaddr := s0IssueReq.startPC
  val s0Fire = io.tlb.req.valid && io.tlb.req.ready

  io.readReq.valid := s0Fire
  io.readReq.setIdx := ICacheUtils.setIndex(cacheConfig, s0IssueReq.startPC)
  io.readReq.rowIdx := ICacheUtils.rowIndex(cacheConfig, s0IssueReq.startPC)

  // Tag/data SRAMs and TLB response all return one cycle later.
  // Hold/bypass keeps them aligned with the request sitting in s1.
  val s1RespEnable = RegNext(s0Fire, init = false.B)
  val s1TagData = DataHoldBypass(io.tagReadData, s1RespEnable)
  val s1DataWays = DataHoldBypass(io.dataReadData, s1RespEnable)
  val s1TlbResp = DataHoldBypass(io.tlb.resp, s1RespEnable)

  io.resp.valid := s2Valid && s2.action === ICachePipeAction.resp && !io.redirect
  io.resp.bits.ftqPtr := s2.req.ftqPtr
  io.resp.bits.epoch := s2.req.epoch
  io.resp.bits.startPC := s2.req.startPC
  io.resp.bits.fallThroughPC := s2.req.fallThroughPC
  io.resp.bits.fetchMask := s2.req.fetchMask
  io.resp.bits.cfi_idx := s2.req.cfi_idx
  io.resp.bits.data := s2.respData
  io.resp.bits.ae := s2.ae
  io.resp.bits.pf := s2.pf

  io.allocClearValid := false.B
  io.allocClearWay := 0.U
  io.allocClearSet := 0.U
  io.mshrWrite.valid := false.B
  io.mshrWrite.idx := 0.U
  io.mshrWrite.entry := 0.U.asTypeOf(new ICacheMshrState(cacheConfig))

  val s1ToS2 = WireDefault(0.U.asTypeOf(new ICachePipeS2(cacheConfig, nMSHR)))

  when(s1Valid) {
    // VIPT-style flow:
    // - set/row comes from virtual address in s0
    // - tag compare uses translated physical address in s1
    val paddr = s1TlbResp.paddr
    val pblock = ICacheUtils.blockAddr(cacheConfig, paddr)
    val ae = s1TlbResp.exception && !ICacheUtils.pageFault(s1TlbResp.excCause)
    val pf = s1TlbResp.exception && ICacheUtils.pageFault(s1TlbResp.excCause)
    val reqTag = ICacheUtils.tagOf(cacheConfig, paddr)

    val hitVec = Wire(Vec(numWays, Bool()))
    for (w <- 0 until numWays) {
      val vbIdx = Cat(w.U(log2Ceil(numWays).W), s1.setIdx)
      hitVec(w) := io.vbArray(vbIdx) && s1TagData(w) === reqTag
    }
    val cacheHit = hitVec.asUInt.orR
    val cacheData = Mux(cacheHit, Mux1H(hitVec, s1DataWays), 0.U)

    val sameBlockMshr = VecInit((0 until nMSHR).map(i => io.mshrs(i).valid && io.mshrs(i).pblock === pblock))
    val hasSameBlockMshr = sameBlockMshr.asUInt.orR
    val freeMshrMask = VecInit((0 until nMSHR).map(i => !io.mshrs(i).valid))
    val hasFreeMshr = freeMshrMask.asUInt.orR
    val freeMshrIdx = selectMshr(freeMshrMask)
    val missRespHit = io.missResp.valid && io.missResp.bits.pblock === pblock
    val replWay = if (isDM) 0.U else LFSR(16)(log2Ceil(numWays) - 1, 0)

    val s1Resp = WireDefault(0.U.asTypeOf(new ICachePipeS2(cacheConfig, nMSHR)))
    s1Resp.action := ICachePipeAction.nop
    s1Resp.req := s1.req
    s1Resp.paddr := paddr
    s1Resp.setIdx := s1.setIdx
    s1Resp.rowIdx := s1.rowIdx
    s1Resp.ae := ae
    s1Resp.pf := pf
    s1Resp.respData := 0.U
    s1Resp.mshrIdx := freeMshrIdx
    s1Resp.allocTag := reqTag
    s1Resp.allocReplWay := replWay

    // Decision priority:
    // 1. TLB miss -> keep the request local and resend translation
    // 2. exception -> respond immediately
    // 3. refill completed this cycle -> bypass from miss response
    // 4. cache hit -> respond from SRAM read
    // 5. same block already refilling -> wait for that refill
    // 6. free MSHR -> allocate a new miss
    // 7. otherwise -> hold the request until an MSHR frees up
    when(s1TlbResp.miss) {
      s1Resp.action := ICachePipeAction.tlbResend
    }.elsewhen(ae || pf) {
      s1Resp.action := ICachePipeAction.resp
    }.elsewhen(missRespHit) {
      s1Resp.action := ICachePipeAction.resp
      s1Resp.respData := io.missResp.bits.data(s1.rowIdx)
    }.elsewhen(cacheHit) {
      s1Resp.action := ICachePipeAction.resp
      s1Resp.respData := cacheData
    }.elsewhen(hasSameBlockMshr) {
      s1Resp.action := ICachePipeAction.waitFill
    }.elsewhen(hasFreeMshr) {
      s1Resp.action := ICachePipeAction.allocMiss
      s1Resp.mshrIdx := freeMshrIdx
    }.otherwise {
      s1Resp.action := ICachePipeAction.waitSlot
    }

    s1ToS2 := s1Resp
  }

  def makeMissEntry(paddr: UInt, setIdx: UInt, tag: UInt, replWay: UInt): ICacheMshrState = {
    // New miss entries start empty and accumulate refill data beat by beat.
    val entry = WireDefault(0.U.asTypeOf(new ICacheMshrState(cacheConfig)))
    entry.valid := true.B
    entry.issued := false.B
    entry.pblock := ICacheUtils.blockAddr(cacheConfig, paddr)
    entry.setIdx := setIdx
    entry.tag := tag
    entry.replWay := replWay
    entry.beatCount := 0.U
    for (beat <- 0 until refillCycles) {
      entry.data(beat) := 0.U
    }
    entry
  }

  when(io.redirect) {
    // Redirect only flushes the frontend demand state.
    // Existing backend refills keep running and may still populate the cache.
    s0Valid := false.B
    tlbReplayValid := false.B
    s1Valid := false.B
    s2Valid := false.B
  }.otherwise {
    when(takeReplay) {
      tlbReplayValid := false.B
    }

    when(inputTaken && !s0Fire) {
      s0Valid := true.B
      s0Req := inputReq
    }.elsewhen(s0Valid && s0Fire) {
      s0Valid := false.B
    }

    when(s0Fire) {
      s1Valid := true.B
      s1.req := s0IssueReq
      s1.setIdx := ICacheUtils.setIndex(cacheConfig, s0IssueReq.startPC)
      s1.rowIdx := ICacheUtils.rowIndex(cacheConfig, s0IssueReq.startPC)
    }.elsewhen(s1Valid && !s2Valid) {
      s1Valid := false.B
    }

    when(!s2Valid && s1Valid) {
      s2Valid := true.B
      s2 := s1ToS2
    }.elsewhen(s2Valid) {
      switch(s2.action) {
        is(ICachePipeAction.resp) {
          when(io.resp.ready) {
            s2Valid := false.B
          }
        }

        is(ICachePipeAction.tlbResend) {
          tlbReplayValid := true.B
          tlbReplayReq := s2.req
          s2Valid := false.B
        }

        is(ICachePipeAction.allocMiss) {
          // Allocate once, then the same frontend request waits in `waitFill`.
          io.mshrWrite.valid := true.B
          io.mshrWrite.idx := s2.mshrIdx
          io.mshrWrite.entry := makeMissEntry(s2.paddr, s2.setIdx, s2.allocTag, s2.allocReplWay)

          io.allocClearValid := true.B
          io.allocClearWay := s2.allocReplWay
          io.allocClearSet := s2.setIdx

          s2.action := ICachePipeAction.waitFill
        }

        is(ICachePipeAction.waitSlot) {
          // No free MSHR when s1 classified the miss. Stay here until one opens.
          when(s2HasFreeMshr) {
            io.mshrWrite.valid := true.B
            io.mshrWrite.idx := s2FreeMshrIdx
            io.mshrWrite.entry := makeMissEntry(s2.paddr, s2.setIdx, s2.allocTag, s2.allocReplWay)

            io.allocClearValid := true.B
            io.allocClearWay := s2.allocReplWay
            io.allocClearSet := s2.setIdx

            s2.mshrIdx := s2FreeMshrIdx
            s2.action := ICachePipeAction.waitFill
          }
        }

        is(ICachePipeAction.waitFill) {
          // Same-block merge and self-allocated miss both wait here.
          when(s2MissRespHit) {
            s2.action := ICachePipeAction.resp
            s2.respData := s2MissRespData
          }
        }
      }
    }
  }
}
