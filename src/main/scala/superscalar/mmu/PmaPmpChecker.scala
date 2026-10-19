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
    // Log2 of the number of bytes covered by this access.
    val size = Input(UInt(MmuConstants.accessSizeWidth.W))
    val access = Input(UInt(MmuAccessType.width.W))
    val privMode = Input(UInt(2.W))
    val pmpcfg = Input(Vec(4, UInt(ssParams.xlen.W)))
    val pmpaddr = Input(Vec(8, UInt(ssParams.xlen.W)))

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

  private def pmaSignals(addr: UInt): (Bool, Bool, Bool) = {
    val regionHits = VecInit(regions.map(region => inRegion(addr, region)))
    val pmaHit = regionHits.reduce(_ || _)
    val regionCacheable = Mux(pmaHit, Mux1H(regionHits, VecInit(regions.map(_.cacheable.B))), false.B)
    val regionMmio = Mux(pmaHit, Mux1H(regionHits, VecInit(regions.map(_.mmio.B))), false.B)
    val regionReadable = Mux(pmaHit, Mux1H(regionHits, VecInit(regions.map(_.readable.B))), false.B)
    val regionWritable = Mux(pmaHit, Mux1H(regionHits, VecInit(regions.map(_.writable.B))), false.B)
    val regionExecutable = pmaHit && regionReadable && !regionMmio
    val pmaAllow = MuxLookup(io.access, false.B)(Seq(
      MmuAccessType.fetch -> regionExecutable,
      MmuAccessType.load -> regionReadable,
      MmuAccessType.store -> regionWritable
    ))
    (pmaAllow, regionCacheable, regionMmio)
  }

  // On RV64, pmpcfg0 contains the configuration byte for entries 0..7.
  private def cfgByte(idx: Int): UInt = io.pmpcfg(0)(idx * 8 + 7, idx * 8)

  private def pmpMode(cfg: UInt): UInt = cfg(4, 3)

  private def torHit(addr: UInt, idx: Int): Bool = {
    val lower = if (idx == 0) 0.U(PAddrBits.W) else Cat(io.pmpaddr(idx - 1)(PAddrBits - 3, 0), 0.U(2.W))
    val upper = Cat(io.pmpaddr(idx)(PAddrBits - 3, 0), 0.U(2.W))
    addr >= lower && addr < upper
  }

  private def na4Hit(addr: UInt, idx: Int): Bool = {
    val base = Cat(io.pmpaddr(idx)(PAddrBits - 3, 0), 0.U(2.W))
    addr >= base && addr < (base + 4.U)
  }

  private def napotHit(addr: UInt, idx: Int): Bool = {
    val raw = io.pmpaddr(idx)(PAddrBits - 3, 0)
    val highBit = PAddrBits - 3
    val wordAddr = addr(PAddrBits - 1, 2)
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

  private def pmpMatchAt(addr: UInt): Vec[Bool] = {
    VecInit((0 until 8).map { idx =>
      val mode = pmpMode(cfgByte(idx))
      MuxLookup(mode, false.B)(Seq(
        0.U -> false.B,
        1.U -> torHit(addr, idx),
        2.U -> na4Hit(addr, idx),
        3.U -> napotHit(addr, idx)
      ))
    })
  }

  // The PMP rule applies to every byte of an access, not only its first byte.
  // This catches an aligned 8-byte load that crosses a 4-byte TOR/NA4 region.
  private val accessBytes = MuxLookup(io.size, 1.U(4.W))(Seq(
    0.U -> 1.U(4.W),
    1.U -> 2.U(4.W),
    2.U -> 4.U(4.W),
    3.U -> 8.U(4.W)
  ))
  private val byteChecks = (0 until MmuConstants.maxAccessBytes).map { offset =>
    val byteAddr = Wire(UInt(PAddrBits.W))
    byteAddr := io.paddr + offset.U(PAddrBits.W)
    val active = offset.U(4.W) < accessBytes
    val (pmaAllow, cacheable, mmio) = pmaSignals(byteAddr)
    (active, pmaAllow, cacheable, mmio, pmpMatchAt(byteAddr))
  }

  // A PMP entry that matches any byte owns the whole access.  The access is
  // legal only when that first matching entry also contains every active byte;
  // a later entry cannot rescue a request that straddles two PMP regions.
  val pmpHitAny = VecInit((0 until 8).map { idx =>
    byteChecks.map { case (active, _, _, _, matches) => active && matches(idx) }.reduce(_ || _)
  })
  val pmpFirstMatchVec = VecInit((0 until 8).map { idx =>
    val priorMatch = if (idx == 0) false.B else pmpHitAny.take(idx).reduce(_ || _)
    pmpHitAny(idx) && !priorMatch
  })
  val pmpMatched = pmpFirstMatchVec.reduce(_ || _)
  val pmpMatchedCfg = Mux(pmpMatched,
    Mux1H(pmpFirstMatchVec, VecInit((0 until 8).map(cfgByte))),
    0.U(8.W))
  val pmpMatchedAligned = Mux(pmpMatched,
    Mux1H(pmpFirstMatchVec, VecInit((0 until 8).map { idx =>
      byteChecks.map { case (active, _, _, _, matches) => !active || matches(idx) }.reduce(_ && _)
    })),
    false.B)
  val pmpMatchedLocked = pmpMatched && pmpMatchedCfg(7)
  val pmpPermR = pmpMatched && pmpMatchedCfg(0)
  // RISC-V reserves W=1 with R=0.  CSRFile canonicalizes this combination,
  // and the explicit conjunction keeps the checker conservative for inputs
  // supplied directly by a test or another implementation.
  val pmpPermW = pmpMatched && pmpMatchedCfg(1) && pmpMatchedCfg(0)
  val pmpPermX = pmpMatched && pmpMatchedCfg(2)
  val pmpAllow = MuxLookup(io.access, true.B)(Seq(
    MmuAccessType.fetch -> pmpPermX,
    MmuAccessType.load -> pmpPermR,
    MmuAccessType.store -> pmpPermW
  ))

  // M-mode bypasses permissions of an unlocked matching entry, but it does
  // not bypass the requirement that a multi-byte access stay in that entry.
  // In S/U-mode, an address not covered by any active entry is denied by the
  // RISC-V PMP default rule.
  val isMachineMode = io.privMode === PrivMode.M
  val pmpAccessAllow = Mux(
    pmpMatched,
    pmpMatchedAligned && Mux(isMachineMode && !pmpMatchedLocked, true.B, pmpAllow),
    isMachineMode
  )

  io.allow := byteChecks.map { case (active, allow, _, _, _) => !active || allow }.reduce(_ && _) &&
    pmpAccessAllow
  io.cacheable := byteChecks.map {
    case (active, _, cacheable, mmio, _) => !active || (cacheable && !mmio)
  }.reduce(_ && _)
  io.mmio := byteChecks.map { case (active, _, _, mmio, _) => active && mmio }.reduce(_ || _)
}
