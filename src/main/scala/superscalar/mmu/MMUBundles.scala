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
  val vpnBits = VAddrBits - pageOffsetBits
  val vpnLevels = 3
  val vpnLevelBits = vpnBits / vpnLevels
  val ppnBits = PAddrBits - pageOffsetBits
  // Memory operation size is encoded as log2(bytes): 0/1/2/3 = 1/2/4/8.
  // This covers both RV64 data accesses and the 8-byte page-table access.
  val maxAccessSizeLog2 = log2Ceil(DataBytes)
  val maxAccessBytes = 1 << maxAccessSizeLog2
  val accessSizeWidth = log2Ceil(maxAccessSizeLog2 + 1)
  val asidBits = 16
  val satpModeBits = 4
  val satpModeBare = 0.U(satpModeBits.W)
  val satpModeSv39 = 8.U(satpModeBits.W)
}

class MmuCsrContext(implicit p: Parameters) extends SSBundle {
  val satp = UInt(ssParams.xlen.W)
  val mstatus = UInt(ssParams.xlen.W)
  val privMode = UInt(2.W)
  // RV64 pmpcfg0 packs eight 8-bit entries; keep four 64-bit CSR banks
  // for compatibility with the existing CSR interface.
  val pmpcfg = Vec(4, UInt(ssParams.xlen.W))
  val pmpaddr = Vec(8, UInt(ssParams.xlen.W))
  // Predecoded NAPOT masks, updated with the PMP CSRs to keep decode out of
  // the translation request path.
  val pmpmask = Vec(8, UInt(MmuConstants.PAddrBits.W))
}

// Compact pre-decode state for the second half of a PMP check.  The address
// comparisons and per-entry range containment are computed before this
// bundle is registered; S2 performs priority selection and permission checks.
class PmpMatchInfo(implicit p: Parameters) extends SSBundle {
  val hitVec = Vec(8, Bool())
  val containsVec = Vec(8, Bool())
  val cfgVec = Vec(8, UInt(8.W))
  val access = UInt(MmuAccessType.width.W)
  val privMode = UInt(2.W)
  val accessInAddressSpace = Bool()
}

object PmpMatchInfo {
  def allow(info: PmpMatchInfo): Bool = {
    val firstMatch = VecInit((0 until 8).map { idx =>
      val priorMatch = if (idx == 0) false.B else info.hitVec.take(idx).reduce(_ || _)
      info.hitVec(idx) && !priorMatch
    })
    val matched = firstMatch.asUInt.orR
    val matchedCfg = Mux(matched, Mux1H(firstMatch, info.cfgVec), 0.U(8.W))
    val matchedContainsAccess = Mux(matched, Mux1H(firstMatch, info.containsVec), false.B)
    val matchedLocked = matched && matchedCfg(7)
    val permR = matched && matchedCfg(0)
    val permW = matched && matchedCfg(1) && matchedCfg(0)
    val permX = matched && matchedCfg(2)
    val pmpPermission = MuxLookup(info.access, true.B)(Seq(
      MmuAccessType.fetch -> permX,
      MmuAccessType.load -> permR,
      MmuAccessType.store -> permW
    ))
    val isMachineMode = info.privMode === superscalar.backend.csr.PrivMode.M
    val matchedAllow = matchedContainsAccess &&
      Mux(isMachineMode && !matchedLocked, true.B, pmpPermission)
    Mux(matched, matchedAllow, isMachineMode) && info.accessInAddressSpace
  }
}

object PmpAddressMask {
  /** Build the byte-address compare mask used by NAPOT matching. */
  def apply(cfgByte: UInt, pmpaddr: UInt, pAddrBits: Int): UInt = {
    val rawWidth = pAddrBits - 2
    val encodedAddr = Cat(pmpaddr(rawWidth - 1, 0), cfgByte(3))
    // The low one bits of the NAPOT encoding identify the ignored address
    // bits. Keep the addition at the encoded width so an all-ones encoding
    // wraps and produces a mask covering the complete physical address space.
    val encodedMask = encodedAddr & ~(encodedAddr + 1.U(encodedAddr.getWidth.W))
    Cat(encodedMask(rawWidth - 1, 0), "b11".U(2.W))
  }
}

class SfenceReq(implicit p: Parameters) extends SSBundle {
  val addr = UInt(ssParams.vaddrBitsExtended.W)
  val asid = UInt(MmuConstants.asidBits.W)
  val rs1Zero = Bool()
  val rs2Zero = Bool()
}

class TranslationReq(implicit p: Parameters) extends SSBundle {
  val vaddr = UInt(ssParams.vaddrBitsExtended.W)
  val asid = UInt(MmuConstants.asidBits.W)
  val cmd = UInt(freechips.rocketchip.rocket.M_SZ.W)
  val size = UInt(MmuConstants.accessSizeWidth.W)
  val access = UInt(MmuAccessType.width.W)
  val isPaddr = Bool()
}

class TranslationResp(implicit p: Parameters) extends SSBundle {
  val paddr = UInt(PAddrBits.W)
  val miss = Bool()
  val exception = Bool()
  val excCause = UInt(ssParams.xlen.W)
  val cacheable = Bool()
  val mmio = Bool()
  // PMP/PMA result. The TLB may return it one cycle after translation so a
  // consumer can keep address translation and permission checks in separate
  // stages.
  val pmpValid = Bool()
  val pmpException = Bool()
  val pmpCacheable = Bool()
  val pmpMmio = Bool()
}

class ITLBReq(implicit p: Parameters) extends SSBundle {
  val req = Decoupled(new Bundle {
    val vaddr = UInt(ssParams.vaddrBitsExtended.W)
  })

  val resp = Input(new Bundle {
    val paddr = UInt(PAddrBits.W)
    val miss = Bool()
    val exception = Bool()
    val excCause = UInt(ssParams.xlen.W)
    val cacheable = Bool()
    val mmio = Bool()
    val pmpValid = Bool()
    val pmpException = Bool()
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
  val pageFault = Bool()
  val accessFault = Bool()
}

class PTWReq(implicit p: Parameters) extends SSBundle {
  val vaddr = UInt(ssParams.vaddrBitsExtended.W)
  val access = UInt(MmuAccessType.width.W)
  val targetIsInst = Bool()
}

class PTWMemReq(implicit p: Parameters) extends SSBundle {
  val paddr = UInt(PAddrBits.W)
}

class PTWMemResp(implicit p: Parameters) extends SSBundle {
  val data = UInt(64.W)
  val miss = Bool()
  val replay = Bool()
  val mshr_id = UInt(log2Ceil(superscalar.lsu.dcache.NonBlockingDCacheParams().nMSHRs).W)
}

class PTWResp(implicit p: Parameters) extends SSBundle {
  val targetIsInst = Bool()
  val refill = new TLBRefill
}

class TLBWakeup(implicit p: Parameters) extends SSBundle {
  val vpn = UInt(MmuConstants.vpnBits.W)
}
