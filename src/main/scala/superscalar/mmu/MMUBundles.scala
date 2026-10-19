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
