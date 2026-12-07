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
  val miss_req = Output(Vec(nPorts, Valid(new TLBMissReq)))
  val sfence = Input(Valid(new SfenceReq))
}

class TLB(nEntries: Int, nPorts: Int, delayPmp: Boolean = false)(implicit p: Parameters) extends SSModule {
  require(nEntries > 0, "TLB requires at least one entry")

  val io = IO(new TLBIO(nPorts))

  private val entries = RegInit(VecInit(Seq.fill(nEntries)(0.U.asTypeOf(Valid(new TLBRefill)))))
  private val replace_ptr = RegInit(0.U(log2Ceil(nEntries).W))
  private val req_valid_reg = RegInit(VecInit(Seq.fill(nPorts)(false.B)))
  private val req_reg = Reg(Vec(nPorts, new TranslationReq))
  private val pma_pmp_checkers = Seq.fill(nPorts)(Module(new PmaPmpChecker))

  private def effectivePriv(req: TranslationReq): UInt = {
    val mprv = io.csr.mstatus(17)
    val mpp = io.csr.mstatus(12, 11)
    Mux(req.access === MmuAccessType.fetch, io.csr.priv_mode,
      Mux(io.csr.priv_mode === PrivMode.M && mprv, mpp, io.csr.priv_mode))
  }

  private def translationEnabled(req: TranslationReq): Bool = {
    val mode = io.csr.satp(63, 60)
    !req.is_paddr && mode === MmuConstants.satp_mode_sv39 && effectivePriv(req) =/= PrivMode.M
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
    val fault = entry.page_fault || entry.access_fault
    Mux(fault, full, MuxLookup(entry.level, full)(Seq(
      0.U -> full,
      1.U -> mega,
      2.U -> giga
    )))
  }

  private def entryAsidHit(entry: TLBRefill, asid: UInt): Bool = entry.g || entry.asid === asid

  private def composePaddr(entry: TLBRefill, vaddr: UInt): UInt = {
    val leaf4_k = Cat(entry.ppn, vaddr(11, 0))
    val leaf2_m = Cat(entry.ppn(MmuConstants.ppnBits - 1, 9), vaddr(20, 0))
    val leaf1_g = Cat(entry.ppn(MmuConstants.ppnBits - 1, 18), vaddr(29, 0))
    MuxLookup(entry.level, leaf4_k)(Seq(
      0.U -> leaf4_k,
      1.U -> leaf2_m,
      2.U -> leaf1_g
    ))
  }

  private def permissionOkay(req: TranslationReq, entry: TLBRefill): Bool = {
    val priv = effectivePriv(req)
    val sum = io.csr.mstatus(18)
    val mxr = io.csr.mstatus(19)
    val can_read = entry.r || (mxr && entry.x)
    val can_store = entry.w
    val can_fetch = entry.x
    val user_perm_okay = MuxLookup(priv, true.B)(Seq(
      PrivMode.U -> entry.u,
      PrivMode.S -> Mux(req.access === MmuAccessType.fetch, !entry.u, !entry.u || sum),
      PrivMode.M -> true.B
    ))
    val access_perm_okay = MuxLookup(req.access, false.B)(Seq(
      MmuAccessType.fetch -> can_fetch,
      MmuAccessType.load -> can_read,
      MmuAccessType.store -> can_store
    ))
    val ad_okay = entry.a && (req.access =/= MmuAccessType.store || entry.d)
    user_perm_okay && access_perm_okay && ad_okay
  }

  for (port <- io.lookup) {
    port.ready := true.B
  }

  when (io.sfence.valid) {
    val sfence_vpn = io.sfence.bits.addr(38, 12)
    for (i <- 0 until nEntries) {
      val entry = entries(i)
      val vpn_match = io.sfence.bits.rs1_zero || entryHit(entry.bits, sfence_vpn)
      val asid_match = io.sfence.bits.rs2_zero || (!entry.bits.g && entry.bits.asid === io.sfence.bits.asid)
      when (entry.valid && vpn_match && asid_match) {
        entry.valid := false.B
      }
    }
  } .elsewhen (io.refill.valid) {
    entries(replace_ptr).valid := true.B
    entries(replace_ptr).bits := io.refill.bits
    replace_ptr := replace_ptr + 1.U
  }

  // 把请求打过来
  for (i <- 0 until nPorts) {
    when (io.lookup(i).fire) {
      req_reg(i) := io.lookup(i).bits
    }
    req_valid_reg(i) := io.lookup(i).fire
  }

  for (i <- 0 until nPorts) {
    val req = req_reg(i)
    val req_valid = req_valid_reg(i)
    val need_translate = translationEnabled(req)
    val vpn = req.vaddr(38, 12)
    val hits = VecInit(entries.map(entry => entry.valid && entryHit(entry.bits, vpn) && entryAsidHit(entry.bits, req.asid)))
    // PTW refill can satisfy the request before the new entry is visible in the array.
    val refill_hit = io.refill.valid && !io.sfence.valid && entryHit(io.refill.bits, vpn) &&
      (io.refill.bits.g || io.refill.bits.asid === req.asid)
    val entry_hit_any = hits.reduce(_ || _)
    val hit = entry_hit_any || refill_hit
    val hit_entry = WireDefault(0.U.asTypeOf(new TLBRefill))
    when (refill_hit) {
      hit_entry := io.refill.bits
    } .elsewhen (entry_hit_any) {
      hit_entry := Mux1H(hits, entries.map(_.bits))
    }

    val translated_paddr = composePaddr(hit_entry, req.vaddr)
    val entry_fault = hit_entry.page_fault || hit_entry.access_fault
    val physical_paddr = Mux(need_translate && hit && !entry_fault, translated_paddr, req.vaddr(pAddrBits - 1, 0))

    pma_pmp_checkers(i).io.paddr := physical_paddr
    pma_pmp_checkers(i).io.size := req.size
    pma_pmp_checkers(i).io.access := req.access
    pma_pmp_checkers(i).io.priv_mode := effectivePriv(req)
    pma_pmp_checkers(i).io.pmpcfg := io.csr.pmpcfg
    pma_pmp_checkers(i).io.pmpaddr := io.csr.pmpaddr
    pma_pmp_checkers(i).io.pmpmask := io.csr.pmpmask

    // PMP/PMA candidate generation is registered after the translated
    // physical address is available; permission selection follows from the
    // compact match record in the consumer stage.  Translation misses and
    // page/access faults do not own a meaningful PMP result, so suppress
    // their sideband pulse instead of allowing it to be consumed by the
    // next request in a single-entry frontend pipe.
    val pmp_candidate_valid = req_valid &&
      (!need_translate || (canonical(req) && hit && !entry_fault && permissionOkay(req, hit_entry)))
    val pmp_valid = if (delayPmp) RegNext(pmp_candidate_valid, false.B) else pmp_candidate_valid
    val pmp_match = if (delayPmp) {
      RegEnable(pma_pmp_checkers(i).io.pmp_match, 0.U.asTypeOf(new PmpMatchInfo), pmp_candidate_valid)
    } else {
      pma_pmp_checkers(i).io.pmp_match
    }
    val pmp_allow = if (delayPmp) PmpMatchInfo.allow(pmp_match)
    else pma_pmp_checkers(i).io.pmp_allow
    val pma_allow = if (delayPmp) {
      RegEnable(pma_pmp_checkers(i).io.pma_allow, false.B, pmp_candidate_valid)
    } else {
      pma_pmp_checkers(i).io.pma_allow
    }
    val pmp_cacheable = if (delayPmp) {
      RegEnable(pma_pmp_checkers(i).io.cacheable, false.B, pmp_candidate_valid)
    } else {
      pma_pmp_checkers(i).io.cacheable
    }
    val pmp_mmio = if (delayPmp) {
      RegEnable(pma_pmp_checkers(i).io.mmio, false.B, pmp_candidate_valid)
    } else {
      pma_pmp_checkers(i).io.mmio
    }

    io.resp(i).paddr := physical_paddr
    io.resp(i).miss := false.B
    io.resp(i).exception := false.B
    io.resp(i).exc_cause := 0.U
    io.resp(i).cacheable := false.B
    io.resp(i).mmio := false.B
    io.resp(i).pmp_valid := pmp_valid
    io.resp(i).pmp_exception := pmp_valid && (!pmp_allow || !pma_allow)
    io.resp(i).pmp_cacheable := pmp_cacheable
    io.resp(i).pmp_mmio := pmp_mmio

    io.miss_req(i).valid := false.B
    io.miss_req(i).bits.vaddr := req.vaddr
    io.miss_req(i).bits.access := req.access

    when (req_valid) {
      when (!need_translate) {
        io.resp(i).cacheable := pma_pmp_checkers(i).io.cacheable
        io.resp(i).mmio := pma_pmp_checkers(i).io.mmio
        if (!delayPmp) {
          when (!pma_pmp_checkers(i).io.allow) {
            io.resp(i).exception := true.B
            io.resp(i).exc_cause := accessFaultCause(req.access)
          }
        }
      } .elsewhen (!canonical(req)) {
        io.resp(i).exception := true.B
        io.resp(i).exc_cause := pageFaultCause(req.access)
      } .elsewhen (!hit) {
        io.resp(i).miss := true.B
        io.miss_req(i).valid := true.B
      } .elsewhen (hit_entry.access_fault) {
        io.resp(i).exception := true.B
        io.resp(i).exc_cause := accessFaultCause(req.access)
      } .elsewhen (hit_entry.page_fault) {
        io.resp(i).exception := true.B
        io.resp(i).exc_cause := pageFaultCause(req.access)
      } .elsewhen (!permissionOkay(req, hit_entry)) {
        io.resp(i).exception := true.B
        io.resp(i).exc_cause := pageFaultCause(req.access)
      } .otherwise {
        io.resp(i).cacheable := pma_pmp_checkers(i).io.cacheable
        io.resp(i).mmio := pma_pmp_checkers(i).io.mmio
        if (!delayPmp) {
          when (!pma_pmp_checkers(i).io.allow) {
            io.resp(i).exception := true.B
            io.resp(i).exc_cause := accessFaultCause(req.access)
          }
        }
      }
    }
  }
}
