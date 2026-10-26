package superscalar.mmu

import chisel3._
import chisel3.util._
import freechips.rocketchip.rocket.Causes
import org.chipsalliance.cde.config.Parameters
import superscalar.backend.csr.PrivMode
import superscalar.common._

class TLBIO(nPorts: Int)(implicit p: Parameters) extends SSBundle {
  val lookup = Vec(nPorts, Flipped(Decoupled(new TranslationReq)))
  val resp = Output(Vec(nPorts, new TranslationResp))
  val csr = Input(new MmuCsrContext)
  val refill = Flipped(Valid(new TLBRefill))
  val missReq = Output(Vec(nPorts, Valid(new TLBMissReq)))
  val sfence = Input(Valid(new SfenceReq))
}

class TLB(nEntries: Int, nPorts: Int, delayPmp: Boolean = false)(implicit p: Parameters) extends SSModule {
  require(nEntries > 0, "TLB requires at least one entry")

  val io = IO(new TLBIO(nPorts))

  private val entries = RegInit(VecInit(Seq.fill(nEntries)(0.U.asTypeOf(Valid(new TLBRefill)))))
  private val replacePtr = RegInit(0.U(log2Ceil(nEntries).W))
  private val reqValidReg = RegInit(VecInit(Seq.fill(nPorts)(false.B)))
  private val reqReg = Reg(Vec(nPorts, new TranslationReq))
  private val pmaPmpCheckers = Seq.fill(nPorts)(Module(new PmaPmpChecker))

  private def effectivePriv(req: TranslationReq): UInt = {
    val mprv = io.csr.mstatus(17)
    val mpp = io.csr.mstatus(12, 11)
    Mux(req.access === MmuAccessType.fetch, io.csr.privMode,
      Mux(io.csr.privMode === PrivMode.M && mprv, mpp, io.csr.privMode))
  }

  private def translationEnabled(req: TranslationReq): Bool = {
    val mode = io.csr.satp(63, 60)
    !req.isPaddr && mode === MmuConstants.satpModeSv39 && effectivePriv(req) =/= PrivMode.M
  }

  private def canonical(req: TranslationReq): Bool = req.vaddr(39) === req.vaddr(38)

  private def pageFaultCause(access: UInt): UInt = MuxLookup(access, Causes.fetch_page_fault.U(ssParams.xlen.W))(Seq(
    MmuAccessType.fetch -> Causes.fetch_page_fault.U(ssParams.xlen.W),
    MmuAccessType.load -> Causes.load_page_fault.U(ssParams.xlen.W),
    MmuAccessType.store -> Causes.store_page_fault.U(ssParams.xlen.W)
  ))

  private def accessFaultCause(access: UInt): UInt = MuxLookup(access, Causes.fetch_access.U(ssParams.xlen.W))(Seq(
    MmuAccessType.fetch -> Causes.fetch_access.U(ssParams.xlen.W),
    MmuAccessType.load -> Causes.load_access.U(ssParams.xlen.W),
    MmuAccessType.store -> Causes.store_access.U(ssParams.xlen.W)
  ))

  private def entryHit(entry: TLBRefill, vpn: UInt): Bool = {
    val full = entry.vpn === vpn
    val giga = entry.vpn(26, 18) === vpn(26, 18)
    val mega = entry.vpn(26, 9) === vpn(26, 9)
    val fault = entry.pageFault || entry.accessFault
    Mux(fault, full, MuxLookup(entry.level, full)(Seq(
      0.U -> full,
      1.U -> mega,
      2.U -> giga
    )))
  }

  private def entryAsidHit(entry: TLBRefill, asid: UInt): Bool = entry.g || entry.asid === asid

  private def composePaddr(entry: TLBRefill, vaddr: UInt): UInt = {
    val leaf4K = Cat(entry.ppn, vaddr(11, 0))
    val leaf2M = Cat(entry.ppn(MmuConstants.ppnBits - 1, 9), vaddr(20, 0))
    val leaf1G = Cat(entry.ppn(MmuConstants.ppnBits - 1, 18), vaddr(29, 0))
    MuxLookup(entry.level, leaf4K)(Seq(
      0.U -> leaf4K,
      1.U -> leaf2M,
      2.U -> leaf1G
    ))
  }

  private def permissionOkay(req: TranslationReq, entry: TLBRefill): Bool = {
    val priv = effectivePriv(req)
    val sum = io.csr.mstatus(18)
    val mxr = io.csr.mstatus(19)
    val canRead = entry.r || (mxr && entry.x)
    val canStore = entry.w
    val canFetch = entry.x
    val userPermOkay = MuxLookup(priv, true.B)(Seq(
      PrivMode.U -> entry.u,
      PrivMode.S -> Mux(req.access === MmuAccessType.fetch, !entry.u, !entry.u || sum),
      PrivMode.M -> true.B
    ))
    val accessPermOkay = MuxLookup(req.access, false.B)(Seq(
      MmuAccessType.fetch -> canFetch,
      MmuAccessType.load -> canRead,
      MmuAccessType.store -> canStore
    ))
    val adOkay = entry.a && (req.access =/= MmuAccessType.store || entry.d)
    userPermOkay && accessPermOkay && adOkay
  }

  for (port <- io.lookup) {
    port.ready := true.B
  }

  when (io.sfence.valid) {
    val sfenceVpn = io.sfence.bits.addr(38, 12)
    for (i <- 0 until nEntries) {
      val entry = entries(i)
      val vpnMatch = io.sfence.bits.rs1Zero || entryHit(entry.bits, sfenceVpn)
      val asidMatch = io.sfence.bits.rs2Zero || (!entry.bits.g && entry.bits.asid === io.sfence.bits.asid)
      when (entry.valid && vpnMatch && asidMatch) {
        entry.valid := false.B
      }
    }
  } .elsewhen (io.refill.valid) {
    entries(replacePtr).valid := true.B
    entries(replacePtr).bits := io.refill.bits
    replacePtr := replacePtr + 1.U
  }

  // 把请求打过来
  for (i <- 0 until nPorts) {
    when (io.lookup(i).fire) {
      reqReg(i) := io.lookup(i).bits
    }
    reqValidReg(i) := io.lookup(i).fire
  }

  for (i <- 0 until nPorts) {
    val req = reqReg(i)
    val reqValid = reqValidReg(i)
    val needTranslate = translationEnabled(req)
    val vpn = req.vaddr(38, 12)
    val hits = VecInit(entries.map(entry => entry.valid && entryHit(entry.bits, vpn) && entryAsidHit(entry.bits, req.asid)))
    // PTW refill can satisfy the request before the new entry is visible in the array.
    val refillHit = io.refill.valid && !io.sfence.valid && entryHit(io.refill.bits, vpn) &&
      (io.refill.bits.g || io.refill.bits.asid === req.asid)
    val entryHitAny = hits.reduce(_ || _)
    val hit = entryHitAny || refillHit
    val hitEntry = WireDefault(0.U.asTypeOf(new TLBRefill))
    when (refillHit) {
      hitEntry := io.refill.bits
    } .elsewhen (entryHitAny) {
      hitEntry := Mux1H(hits, entries.map(_.bits))
    }

    val translatedPaddr = composePaddr(hitEntry, req.vaddr)
    val entryFault = hitEntry.pageFault || hitEntry.accessFault
    val physicalPaddr = Mux(needTranslate && hit && !entryFault, translatedPaddr, req.vaddr(PAddrBits - 1, 0))

    pmaPmpCheckers(i).io.paddr := physicalPaddr
    pmaPmpCheckers(i).io.size := req.size
    pmaPmpCheckers(i).io.access := req.access
    pmaPmpCheckers(i).io.privMode := effectivePriv(req)
    pmaPmpCheckers(i).io.pmpcfg := io.csr.pmpcfg
    pmaPmpCheckers(i).io.pmpaddr := io.csr.pmpaddr
    pmaPmpCheckers(i).io.pmpmask := io.csr.pmpmask

    // PMP/PMA candidate generation is registered after the translated
    // physical address is available; permission selection follows from the
    // compact match record in the consumer stage.  Translation misses and
    // page/access faults do not own a meaningful PMP result, so suppress
    // their sideband pulse instead of allowing it to be consumed by the
    // next request in a single-entry frontend pipe.
    val pmpCandidateValid = reqValid &&
      (!needTranslate || (canonical(req) && hit && !entryFault && permissionOkay(req, hitEntry)))
    val pmpValid = if (delayPmp) RegNext(pmpCandidateValid, false.B) else pmpCandidateValid
    val pmpMatch = if (delayPmp) {
      RegEnable(pmaPmpCheckers(i).io.pmpMatch, 0.U.asTypeOf(new PmpMatchInfo), pmpCandidateValid)
    } else {
      pmaPmpCheckers(i).io.pmpMatch
    }
    val pmpAllow = if (delayPmp) PmpMatchInfo.allow(pmpMatch)
    else pmaPmpCheckers(i).io.pmpAllow
    val pmaAllow = if (delayPmp) {
      RegEnable(pmaPmpCheckers(i).io.pmaAllow, false.B, pmpCandidateValid)
    } else {
      pmaPmpCheckers(i).io.pmaAllow
    }
    val pmpCacheable = if (delayPmp) {
      RegEnable(pmaPmpCheckers(i).io.cacheable, false.B, pmpCandidateValid)
    } else {
      pmaPmpCheckers(i).io.cacheable
    }
    val pmpMmio = if (delayPmp) {
      RegEnable(pmaPmpCheckers(i).io.mmio, false.B, pmpCandidateValid)
    } else {
      pmaPmpCheckers(i).io.mmio
    }

    io.resp(i).paddr := physicalPaddr
    io.resp(i).miss := false.B
    io.resp(i).exception := false.B
    io.resp(i).excCause := 0.U
    io.resp(i).cacheable := false.B
    io.resp(i).mmio := false.B
    io.resp(i).pmpValid := pmpValid
    io.resp(i).pmpException := pmpValid && (!pmpAllow || !pmaAllow)
    io.resp(i).pmpCacheable := pmpCacheable
    io.resp(i).pmpMmio := pmpMmio

    io.missReq(i).valid := false.B
    io.missReq(i).bits.vaddr := req.vaddr
    io.missReq(i).bits.access := req.access

    when (reqValid) {
      when (!needTranslate) {
        io.resp(i).cacheable := pmaPmpCheckers(i).io.cacheable
        io.resp(i).mmio := pmaPmpCheckers(i).io.mmio
        if (!delayPmp) {
          when (!pmaPmpCheckers(i).io.allow) {
            io.resp(i).exception := true.B
            io.resp(i).excCause := accessFaultCause(req.access)
          }
        }
      } .elsewhen (!canonical(req)) {
        io.resp(i).exception := true.B
        io.resp(i).excCause := pageFaultCause(req.access)
      } .elsewhen (!hit) {
        io.resp(i).miss := true.B
        io.missReq(i).valid := true.B
      } .elsewhen (hitEntry.accessFault) {
        io.resp(i).exception := true.B
        io.resp(i).excCause := accessFaultCause(req.access)
      } .elsewhen (hitEntry.pageFault) {
        io.resp(i).exception := true.B
        io.resp(i).excCause := pageFaultCause(req.access)
      } .elsewhen (!permissionOkay(req, hitEntry)) {
        io.resp(i).exception := true.B
        io.resp(i).excCause := pageFaultCause(req.access)
      } .otherwise {
        io.resp(i).cacheable := pmaPmpCheckers(i).io.cacheable
        io.resp(i).mmio := pmaPmpCheckers(i).io.mmio
        if (!delayPmp) {
          when (!pmaPmpCheckers(i).io.allow) {
            io.resp(i).exception := true.B
            io.resp(i).excCause := accessFaultCause(req.access)
          }
        }
      }
    }
  }
}
