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
    val paddr = Input(UInt(PAddrBits.W)) // 本次访问的物理起始地址
    // Log2 of the number of bytes covered by this access.
    val size = Input(UInt(MmuConstants.accessSizeWidth.W)) // 访问字节数的对数
    val access = Input(UInt(MmuAccessType.width.W))  // 访问类型：取指、读、写
    val privMode = Input(UInt(2.W)) // 本次访问的特权模式：M、S、U
    val pmpcfg = Input(Vec(4, UInt(ssParams.xlen.W))) //
    val pmpaddr = Input(Vec(8, UInt(ssParams.xlen.W)))
    val pmpmask = Input(Vec(8, UInt(PAddrBits.W)))

    val allow = Output(Bool())
    val pmpAllow = Output(Bool())
    val pmaAllow = Output(Bool())
    val pmpMatch = Output(new PmpMatchInfo)
    val cacheable = Output(Bool())
    val mmio = Output(Bool())
  })

  private def inRegion(addr: UInt, region: PmaRegion): Bool = { // 判断地址是否在PMA区域内
    val base = region.base.U(PAddrBits.W)
    val upper = region.base + region.size
    if (upper >= (BigInt(1) << PAddrBits)) {
      addr >= base
    } else {
      addr >= base && addr < upper.U(PAddrBits.W)
    }
  }

  private def pmaSignals(addr: UInt): (Bool, Bool, Bool) = { // 并行检查区域，再选择命中区域的属性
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

  private val accessBytes = MuxLookup(io.size, 1.U(4.W))(Seq(
    0.U -> 1.U(4.W),
    1.U -> 2.U(4.W),
    2.U -> 4.U(4.W),
    3.U -> 8.U(4.W)
  ))
  private val accessLastOffset = MuxLookup(io.size, 0.U(3.W))(Seq(
    0.U -> 0.U(3.W),
    1.U -> 1.U(3.W),
    2.U -> 3.U(3.W),
    3.U -> 7.U(3.W)
  ))
  private val accessStart = Cat(0.U(1.W), io.paddr)
  private val accessLast = accessStart + accessLastOffset
  private val accessInAddressSpace = !accessLast(PAddrBits)

  private def rangeOverlaps(lower: UInt, upper: UInt): Bool = {
    lower < upper && accessStart < upper && lower <= accessLast
  }

  private def rangeContainsAccess(lower: UInt, upper: UInt): Bool = {
    lower < upper && lower <= accessStart && accessLast < upper
  }

  private def torRange(idx: Int): (UInt, UInt) = {
    val lower = if (idx == 0) 0.U(PAddrBits.W) else Cat(io.pmpaddr(idx - 1)(PAddrBits - 3, 0), 0.U(2.W))
    val upper = Cat(io.pmpaddr(idx)(PAddrBits - 3, 0), 0.U(2.W))
    (Cat(0.U(1.W), lower), Cat(0.U(1.W), upper))
  }

  private def na4Range(idx: Int): (UInt, UInt) = {
    val base = Cat(io.pmpaddr(idx)(PAddrBits - 3, 0), 0.U(2.W))
    val lower = Cat(0.U(1.W), base)
    val upper = lower + 4.U((PAddrBits + 1).W)
    (lower, upper)
  }

  // NAPOT decode is maintained with the PMP CSR state, following XiangShan's
  // PMPEntry.mask. Matching both endpoints preserves overlap/containment for
  // accesses up to 8 bytes without rebuilding the NAPOT range on this path.
  private def napotHit(addr: UInt, idx: Int): Bool = {
    val base = Cat(0.U(1.W), io.pmpaddr(idx)(PAddrBits - 3, 0), 0.U(2.W))
    val mask = Cat(0.U(1.W), io.pmpmask(idx))
    (((addr ^ base) & ~mask) === 0.U((PAddrBits + 1).W))
  }

  private def pmpAccessMatch(idx: Int): (Bool, Bool) = {
    val (torLower, torUpper) = torRange(idx)
    val (na4Lower, na4Upper) = na4Range(idx)
    val napotStartHit = napotHit(accessStart, idx)
    val napotLastHit = napotHit(accessLast, idx)
    val mode = pmpMode(cfgByte(idx))
    val overlap = MuxLookup(mode, false.B)(Seq(
      1.U -> rangeOverlaps(torLower, torUpper),
      2.U -> rangeOverlaps(na4Lower, na4Upper),
      3.U -> (napotStartHit || napotLastHit)
    ))
    val contains = MuxLookup(mode, false.B)(Seq(
      1.U -> rangeContainsAccess(torLower, torUpper),
      2.U -> rangeContainsAccess(na4Lower, na4Upper),
      3.U -> (napotStartHit && napotLastHit)
    ))
    (overlap, contains)
  }

  // PMA is still checked per byte because static PMA regions are independent
  // of PMP's 4-byte minimum grain and an access may cross their boundaries.
  private val byteChecks = (0 until MmuConstants.maxAccessBytes).map { offset =>
    val byteAddr = Wire(UInt(PAddrBits.W))
    byteAddr := io.paddr + offset.U(PAddrBits.W)
    val active = offset.U(4.W) < accessBytes
    val (pmaAllow, cacheable, mmio) = pmaSignals(byteAddr)
    (active, pmaAllow, cacheable, mmio)
  }

  // The lowest-numbered PMP region that overlaps any part of the access owns
  // it; that same region must contain the entire access.  Export this compact
  // candidate state so callers can register it before priority/permission muxing.
  private val pmpAccessMatches = (0 until 8).map(pmpAccessMatch)
  val pmpHitAny = VecInit(pmpAccessMatches.map(_._1))
  val pmpContainsAccess = VecInit(pmpAccessMatches.map(_._2))
  io.pmpMatch.hitVec := pmpHitAny
  io.pmpMatch.containsVec := pmpContainsAccess
  io.pmpMatch.cfgVec := VecInit((0 until 8).map(cfgByte))
  io.pmpMatch.access := io.access
  io.pmpMatch.privMode := io.privMode
  io.pmpMatch.accessInAddressSpace := accessInAddressSpace
  io.pmpAllow := PmpMatchInfo.allow(io.pmpMatch)
  io.pmaAllow := byteChecks.map { case (active, allow, _, _) => !active || allow }.reduce(_ && _)
  io.allow := io.pmaAllow && io.pmpAllow
  io.cacheable := byteChecks.map {
    case (active, _, cacheable, mmio) => !active || (cacheable && !mmio)
  }.reduce(_ && _)
  io.mmio := byteChecks.map { case (active, _, _, mmio) => active && mmio }.reduce(_ || _)
}
