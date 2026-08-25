package superscalar.mmu

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.backend.csr.PrivMode

class PmaPmpChecker(
  regions: Seq[PmaRegion] = PmaDefaults.regions
)(implicit p: Parameters) extends SSModule {
  require(regions.nonEmpty, "PMA checker requires at least one region")

  val io = IO(new Bundle {
    val paddr = Input(UInt(PAddrBits.W))
    val access = Input(UInt(MmuAccessType.width.W))
    val privMode = Input(UInt(2.W))
    val pmpcfg = Input(Vec(4, UInt(ssParams.xlen.W)))
    val pmpaddr = Input(Vec(4, UInt(ssParams.xlen.W)))

    val allow = Output(Bool())
    val cacheable = Output(Bool())
    val mmio = Output(Bool())
  })

  private def inRegion(addr: UInt, region: PmaRegion): Bool = {
    val base = region.base.U(PAddrBits.W)
    val upper = region.base + region.size
    if (upper >= (BigInt(1) << PAddrBits)) {
      addr >= base
    } else {
      addr >= base && addr < upper.U(PAddrBits.W)
    }
  }

  private val regionHits = VecInit(regions.map(region => inRegion(io.paddr, region)))
  private val pmaHit = regionHits.reduce(_ || _)
  private val regionCacheable = Mux(pmaHit, Mux1H(regionHits, VecInit(regions.map(_.cacheable.B))), false.B)
  private val regionMmio = Mux(pmaHit, Mux1H(regionHits, VecInit(regions.map(_.mmio.B))), false.B)
  private val regionReadable = Mux(pmaHit, Mux1H(regionHits, VecInit(regions.map(_.readable.B))), false.B)
  private val regionWritable = Mux(pmaHit, Mux1H(regionHits, VecInit(regions.map(_.writable.B))), false.B)
  private val regionExecutable = pmaHit && regionReadable && !regionMmio

  private val pmaAllow = MuxLookup(io.access, false.B)(Seq(
    MmuAccessType.fetch -> regionExecutable,
    MmuAccessType.load -> regionReadable,
    MmuAccessType.store -> regionWritable
  ))

  private val wordAddr = io.paddr(PAddrBits - 1, 2)

  // On RV64, pmpcfg0 contains the configuration byte for entries 0..7.
  // This design implements four entries, so all active bytes come from
  // pmpcfg0 rather than from four independent low bytes.
  private def cfgByte(idx: Int): UInt = io.pmpcfg(0)(idx * 8 + 7, idx * 8)

  private def pmpMode(cfg: UInt): UInt = cfg(4, 3)

  private def torHit(idx: Int): Bool = {
    val lower = if (idx == 0) 0.U(PAddrBits.W) else Cat(io.pmpaddr(idx - 1)(PAddrBits - 3, 0), 0.U(2.W))
    val upper = Cat(io.pmpaddr(idx)(PAddrBits - 3, 0), 0.U(2.W))
    io.paddr >= lower && io.paddr < upper
  }

  private def na4Hit(idx: Int): Bool = {
    val base = Cat(io.pmpaddr(idx)(PAddrBits - 3, 0), 0.U(2.W))
    io.paddr >= base && io.paddr < (base + 4.U)
  }

  private def napotHit(idx: Int): Bool = {
    val raw = io.pmpaddr(idx)(PAddrBits - 3, 0)
    val highBit = PAddrBits - 3
    val hitVec = (0 to highBit).map { k =>
      val lowMask = (BigInt(1) << (k + 1)) - 1
      val patternOk =
        if (k == highBit) {
          raw.andR
        } else {
          raw(k, 0) === lowMask.U((k + 1).W) && !raw(k + 1)
        }
      val upperMatch =
        if (k == highBit) {
          true.B
        } else {
          wordAddr(highBit, k + 1) === raw(highBit, k + 1)
        }
      patternOk && upperMatch
    }
    hitVec.reduce(_ || _)
  }

  private val pmpMatchVec = VecInit((0 until 4).map { idx =>
    val mode = pmpMode(cfgByte(idx))
    MuxLookup(mode, false.B)(Seq(
      0.U -> false.B,
      1.U -> torHit(idx),
      2.U -> na4Hit(idx),
      3.U -> napotHit(idx)
    ))
  })

  // PMP entries are searched in ascending index order.  Only the first
  // matching entry supplies permissions; later entries must not override it.
  private val pmpFirstMatchVec = VecInit((0 until 4).map { idx =>
    val priorMatch = if (idx == 0) false.B else pmpMatchVec.take(idx).reduce(_ || _)
    pmpMatchVec(idx) && !priorMatch
  })
  private val pmpMatched = pmpFirstMatchVec.reduce(_ || _)
  private val pmpMatchedCfg = Mux(pmpMatched,
    Mux1H(pmpFirstMatchVec, VecInit((0 until 4).map(cfgByte))),
    0.U(8.W))
  private val pmpMatchedLocked = pmpMatched && pmpMatchedCfg(7)
  private val pmpPermR = pmpMatched && pmpMatchedCfg(0)
  // RISC-V reserves W=1 with R=0.  CSRFile canonicalizes this combination,
  // and the explicit conjunction keeps the checker conservative for inputs
  // supplied directly by a test or another implementation.
  private val pmpPermW = pmpMatched && pmpMatchedCfg(1) && pmpMatchedCfg(0)
  private val pmpPermX = pmpMatched && pmpMatchedCfg(2)

  private val pmpAllow = MuxLookup(io.access, true.B)(Seq(
    MmuAccessType.fetch -> pmpPermX,
    MmuAccessType.load -> pmpPermR,
    MmuAccessType.store -> pmpPermW
  ))

  // M-mode bypasses permissions of an unlocked matching entry.  This platform
  // follows the NEMU configuration used for difftest (`pmp check: disable`):
  // an address not covered by any configured entry is allowed for every mode.
  // A matching locked entry still constrains M-mode and S/U-mode.
  private val isMachineMode = io.privMode === PrivMode.M
  private val pmpAllowForPriv = Mux(
    pmpMatched,
    Mux(isMachineMode && !pmpMatchedLocked, true.B, pmpAllow),
    true.B
  )

  io.allow := pmaAllow && pmpAllowForPriv
  io.cacheable := regionCacheable
  io.mmio := regionMmio
}
