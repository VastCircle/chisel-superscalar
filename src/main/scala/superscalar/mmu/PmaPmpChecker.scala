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
    val paddr = Input(UInt(pAddrBits.W)) // 本次访问的物理起始地址
    // Log2 of the number of bytes covered by this access.
    val size = Input(UInt(MmuConstants.accessSizeWidth.W)) // 访问字节数的对数
    val access = Input(UInt(MmuAccessType.width.W))  // 访问类型：取指、读、写
    val priv_mode = Input(UInt(2.W)) // 本次访问的特权模式：M、S、U
    val pmpcfg = Input(Vec(4, UInt(ssParams.xlen.W))) //
    val pmpaddr = Input(Vec(8, UInt(ssParams.xlen.W)))
    val pmpmask = Input(Vec(8, UInt(pAddrBits.W)))

    val allow = Output(Bool())
    val pmp_allow = Output(Bool())
    val pma_allow = Output(Bool())
    val pmp_match = Output(new PmpMatchInfo)
    val cacheable = Output(Bool())
    val mmio = Output(Bool())
  })

  // On RV64, pmpcfg0 contains the configuration byte for entries 0..7.
  private def cfgByte(idx: Int): UInt = io.pmpcfg(0)(idx * 8 + 7, idx * 8)

  private def pmpMode(cfg: UInt): UInt = cfg(4, 3)

  private val access_last_offset = MuxLookup(io.size, 0.U(3.W))(Seq(
    0.U -> 0.U(3.W),
    1.U -> 1.U(3.W),
    2.U -> 3.U(3.W),
    3.U -> 7.U(3.W)
  ))
  private val access_start = Cat(0.U(1.W), io.paddr)
  private val access_last = access_start + access_last_offset
  private val access_in_address_space = !access_last(pAddrBits)

  private def rangeOverlaps(lower: UInt, upper: UInt): Bool = {
    lower < upper && access_start < upper && lower <= access_last
  }

  private def rangeContainsAccess(lower: UInt, upper: UInt): Bool = {
    lower < upper && lower <= access_start && access_last < upper
  }

  private def torRange(idx: Int): (UInt, UInt) = {
    val lower = if (idx == 0) 0.U(pAddrBits.W) else Cat(io.pmpaddr(idx - 1)(pAddrBits - 3, 0), 0.U(2.W))
    val upper = Cat(io.pmpaddr(idx)(pAddrBits - 3, 0), 0.U(2.W))
    (Cat(0.U(1.W), lower), Cat(0.U(1.W), upper))
  }

  // NA4 is one 4-byte PMP block; compare block indices without forming its upper bound.
  private val access_start_pmp_block = access_start(pAddrBits, 2)
  private val access_last_pmp_block = access_last(pAddrBits, 2)

  private def na4Block(idx: Int): UInt =
    Cat(0.U(1.W), io.pmpaddr(idx)(pAddrBits - 3, 0))

  private def na4Overlaps(idx: Int): Bool = {
    val block = na4Block(idx)
    access_start_pmp_block <= block && block <= access_last_pmp_block
  }

  private def na4ContainsAccess(idx: Int): Bool = {
    val block = na4Block(idx)
    access_start_pmp_block === block && access_last_pmp_block === block
  }

  // NAPOT decode is maintained with the PMP CSR state, following XiangShan's
  // PMPEntry.mask. Matching both endpoints preserves overlap/containment for
  // accesses up to 8 bytes without rebuilding the NAPOT range on this path.
  private def napotHit(addr: UInt, idx: Int): Bool = {
    val base = Cat(0.U(1.W), io.pmpaddr(idx)(pAddrBits - 3, 0), 0.U(2.W))
    val mask = Cat(0.U(1.W), io.pmpmask(idx))
    (((addr ^ base) & ~mask) === 0.U((pAddrBits + 1).W))
  }

  private def pmpAccessMatch(idx: Int): (Bool, Bool) = {
    val (tor_lower, tor_upper) = torRange(idx)
    val napot_start_hit = napotHit(access_start, idx)
    val napot_last_hit = napotHit(access_last, idx)
    val mode = pmpMode(cfgByte(idx))
    val overlap = MuxLookup(mode, false.B)(Seq(
      1.U -> rangeOverlaps(tor_lower, tor_upper),
      2.U -> na4Overlaps(idx),
      3.U -> (napot_start_hit || napot_last_hit)
    ))
    val contains = MuxLookup(mode, false.B)(Seq(
      1.U -> rangeContainsAccess(tor_lower, tor_upper),
      2.U -> na4ContainsAccess(idx),
      3.U -> (napot_start_hit && napot_last_hit)
    ))
    (overlap, contains)
  }

  private val pmaAddressLimit = BigInt(1) << pAddrBits
  private def intervalsWhere(include: PmaRegion => Boolean): Seq[(BigInt, BigInt)] = {
    val sorted = regions.filter(include).flatMap { region =>
      val lower = region.base.max(BigInt(0))
      val upper = (region.base + region.size).min(pmaAddressLimit)
      if (lower < upper) Some((lower, upper)) else None
    }.sortBy(_._1)

    sorted.foldLeft(Seq.empty[(BigInt, BigInt)]) {
      case (acc, (lower, upper)) if acc.nonEmpty && lower <= acc.last._2 =>
        acc.dropRight(1) :+ (acc.last._1, acc.last._2.max(upper))
      case (acc, interval) => acc :+ interval
    }
  }

  private def intervalContainsAccess(intervals: Seq[(BigInt, BigInt)]): Bool = {
    if (intervals.isEmpty) false.B
    else VecInit(intervals.map { case (lower, upper) =>
      val lower_ext = lower.U((pAddrBits + 1).W)
      val upper_ext = upper.U((pAddrBits + 1).W)
      lower_ext <= access_start && access_last < upper_ext
    }).asUInt.orR
  }

  private def intervalOverlapsAccess(intervals: Seq[(BigInt, BigInt)]): Bool = {
    if (intervals.isEmpty) false.B
    else VecInit(intervals.map { case (lower, upper) =>
      val lower_ext = lower.U((pAddrBits + 1).W)
      val upper_ext = upper.U((pAddrBits + 1).W)
      access_start < upper_ext && lower_ext <= access_last
    }).asUInt.orR
  }

  // Merge adjacent intervals with identical per-byte attributes at elaboration
  // time. The runtime checks then compare the access endpoints against a small
  // set of ranges instead of adding every byte offset to the full PADDR.
  private val readableRanges = intervalsWhere(_.readable)
  private val writableRanges = intervalsWhere(_.writable)
  private val executableRanges = intervalsWhere(r => r.readable && !r.mmio)
  private val cacheableRanges = intervalsWhere(r => r.cacheable && !r.mmio)
  private val mmioRanges = intervalsWhere(_.mmio)
  private val pma_allow = MuxLookup(io.access, false.B)(Seq(
    MmuAccessType.fetch -> intervalContainsAccess(executableRanges),
    MmuAccessType.load -> intervalContainsAccess(readableRanges),
    MmuAccessType.store -> intervalContainsAccess(writableRanges)
  ))

  // The lowest-numbered PMP region that overlaps any part of the access owns
  // it; that same region must contain the entire access.  Export this compact
  // candidate state so callers can register it before priority/permission muxing.
  private val pmp_access_matches = (0 until 8).map(pmpAccessMatch)
  val pmp_hit_any = VecInit(pmp_access_matches.map(_._1))
  val pmp_contains_access = VecInit(pmp_access_matches.map(_._2))
  io.pmp_match.hit_vec := pmp_hit_any
  io.pmp_match.contains_vec := pmp_contains_access
  io.pmp_match.cfg_vec := VecInit((0 until 8).map(cfgByte))
  io.pmp_match.access := io.access
  io.pmp_match.priv_mode := io.priv_mode
  io.pmp_match.access_in_address_space := access_in_address_space
  io.pmp_allow := PmpMatchInfo.allow(io.pmp_match)
  io.pma_allow := pma_allow && access_in_address_space
  io.allow := io.pma_allow && io.pmp_allow
  io.cacheable := intervalContainsAccess(cacheableRanges) && access_in_address_space
  io.mmio := intervalOverlapsAccess(mmioRanges) && access_in_address_space
}
