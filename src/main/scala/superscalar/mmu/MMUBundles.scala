package superscalar.mmu

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._

object MmuAccessType {
  val width = 2
  val fetch = 0.U(width.W)
  val load = 1.U(width.W)
  val store = 2.U(width.W)
}

object MmuConstants extends HasSuperScalarCoreParameter {
  val pageOffsetBits = 12
  val vpnBits = vAddrBits - pageOffsetBits
  val vpnLevels = 3
  val vpnLevelBits = vpnBits / vpnLevels
  val ppnBits = pAddrBits - pageOffsetBits
  // Memory operation size is encoded as log2(bytes): 0/1/2/3 = 1/2/4/8.
  // This covers both RV64 data accesses and the 8-byte page-table access.
  val maxAccessSizeLog2 = log2Ceil(dataBytes)
  val maxAccessBytes = 1 << maxAccessSizeLog2
  val accessSizeWidth = log2Ceil(maxAccessSizeLog2 + 1)
  val asidBits = 16
  val satpModeBits = 4
  val satp_mode_bare = 0.U(satpModeBits.W)
  val satp_mode_sv39 = 8.U(satpModeBits.W)
}

class MmuCsrContext(implicit p: Parameters) extends SSBundle {
  val satp = UInt(ssParams.xlen.W)
  val mstatus = UInt(ssParams.xlen.W)
  val priv_mode = UInt(2.W)
  // RV64 pmpcfg0 packs eight 8-bit entries; keep four 64-bit CSR banks
  // for compatibility with the existing CSR interface.
  val pmpcfg = Vec(4, UInt(ssParams.xlen.W))
  val pmpaddr = Vec(8, UInt(ssParams.xlen.W))
  // Predecoded NAPOT masks, updated with the PMP CSRs to keep decode out of
  // the translation request path.
  val pmpmask = Vec(8, UInt(MmuConstants.pAddrBits.W))
}

// Compact pre-decode state for the second half of a PMP check.  The address
// comparisons and per-entry range containment are computed before this
// bundle is registered; S2 performs priority selection and permission checks.
class PmpMatchInfo(implicit p: Parameters) extends SSBundle {
  val hit_vec = Vec(8, Bool())
  val contains_vec = Vec(8, Bool())
  val cfg_vec = Vec(8, UInt(8.W))
  val access = UInt(MmuAccessType.width.W)
  val priv_mode = UInt(2.W)
  val access_in_address_space = Bool()
}

object PmpMatchInfo {
  def allow(info: PmpMatchInfo): Bool = {
    val first_match = VecInit((0 until 8).map { idx =>
      val prior_match = if (idx == 0) false.B else info.hit_vec.take(idx).reduce(_ || _)
      info.hit_vec(idx) && !prior_match
    })
    val matched = first_match.asUInt.orR
    val matched_cfg = Mux(matched, Mux1H(first_match, info.cfg_vec), 0.U(8.W))
    val matched_contains_access = Mux(matched, Mux1H(first_match, info.contains_vec), false.B)
    val matched_locked = matched && matched_cfg(7)
    val perm_r = matched && matched_cfg(0)
    val perm_w = matched && matched_cfg(1) && matched_cfg(0)
    val perm_x = matched && matched_cfg(2)
    val pmp_permission = MuxLookup(info.access, true.B)(Seq(
      MmuAccessType.fetch -> perm_x,
      MmuAccessType.load -> perm_r,
      MmuAccessType.store -> perm_w
    ))
    val is_machine_mode = info.priv_mode === superscalar.backend.csr.PrivMode.M
    val matched_allow = matched_contains_access &&
      Mux(is_machine_mode && !matched_locked, true.B, pmp_permission)
    Mux(matched, matched_allow, is_machine_mode) && info.access_in_address_space
  }
}

object PmpAddressMask {
  /** Build the byte-address compare mask used by NAPOT matching. */
  def apply(cfg_byte: UInt, pmpaddr: UInt, pAddrBits: Int): UInt = {
    val rawWidth = pAddrBits - 2
    val encoded_addr = Cat(pmpaddr(rawWidth - 1, 0), cfg_byte(3))
    // The low one bits of the NAPOT encoding identify the ignored address
    // bits. Keep the addition at the encoded width so an all-ones encoding
    // wraps and produces a mask covering the complete physical address space.
    val encoded_mask = encoded_addr & ~(encoded_addr + 1.U(encoded_addr.getWidth.W))
    Cat(encoded_mask(rawWidth - 1, 0), "b11".U(2.W))
  }
}

class SfenceReq(implicit p: Parameters) extends SSBundle {
  val addr = UInt(ssParams.vaddrBitsExtended.W)
  val asid = UInt(MmuConstants.asidBits.W)
  val rs1_zero = Bool()
  val rs2_zero = Bool()
}

class TranslationReq(implicit p: Parameters) extends SSBundle {
  val vaddr = UInt(ssParams.vaddrBitsExtended.W)
  val asid = UInt(MmuConstants.asidBits.W)
  val cmd = UInt(freechips.rocketchip.rocket.M_SZ.W)
  val size = UInt(MmuConstants.accessSizeWidth.W)
  val access = UInt(MmuAccessType.width.W)
  val is_paddr = Bool()
}

class TranslationResp(implicit p: Parameters) extends SSBundle {
  val paddr = UInt(pAddrBits.W)
  val miss = Bool()
  val exception = Bool()
  val exc_cause = UInt(ssParams.xlen.W)
  val cacheable = Bool()
  val mmio = Bool()
  // PMP/PMA result. The TLB may return it one cycle after translation so a
  // consumer can keep address translation and permission checks in separate
  // stages.
  val pmp_valid = Bool()
  val pmp_exception = Bool()
  val pmp_cacheable = Bool()
  val pmp_mmio = Bool()
}

class ITLBReq(implicit p: Parameters) extends SSBundle {
  val req = Decoupled(new Bundle {
    val vaddr = UInt(ssParams.vaddrBitsExtended.W)
  })

  val resp = Input(new Bundle {
    val paddr = UInt(pAddrBits.W)
    val miss = Bool()
    val exception = Bool()
    val exc_cause = UInt(ssParams.xlen.W)
    val cacheable = Bool()
    val mmio = Bool()
    val pmp_valid = Bool()
    val pmp_exception = Bool()
  })
}

class TLBMissReq(implicit p: Parameters) extends SSBundle {
  val vaddr = UInt(ssParams.vaddrBitsExtended.W)
  val access = UInt(MmuAccessType.width.W)
}

class TLBRefill(implicit p: Parameters) extends SSBundle {
  val vpn = UInt(MmuConstants.vpnBits.W)
  val ppn = UInt(MmuConstants.ppnBits.W)
  val asid = UInt(MmuConstants.asidBits.W)
  val level = UInt(2.W)
  val r = Bool()
  val w = Bool()
  val x = Bool()
  val u = Bool()
  val g = Bool()
  val a = Bool()
  val d = Bool()
  // Page-walk faults are cached as access-independent state. The TLB
  // derives the architectural cause from the current request type.
  val page_fault = Bool()
  val access_fault = Bool()
}

class PTWReq(implicit p: Parameters) extends SSBundle {
  val vaddr = UInt(ssParams.vaddrBitsExtended.W)
  val access = UInt(MmuAccessType.width.W)
  val target_is_inst = Bool()
}

class PTWMemReq(implicit p: Parameters) extends SSBundle {
  val paddr = UInt(pAddrBits.W)
}

class PTWMemResp(implicit p: Parameters) extends SSBundle {
  val data = UInt(64.W)
  val miss = Bool()
  val replay = Bool()
  val mshr_id = UInt(log2Ceil(superscalar.lsu.dcache.NonBlockingDCacheParams().nMSHRs).W)
}

class PTWResp(implicit p: Parameters) extends SSBundle {
  val target_is_inst = Bool()
  val refill = new TLBRefill
}

class TLBWakeup(implicit p: Parameters) extends SSBundle {
  val vpn = UInt(MmuConstants.vpnBits.W)
}
