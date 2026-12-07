package superscalar.mmu

import chisel3._
import chiseltest._
import org.chipsalliance.cde.config.Parameters
import org.scalatest.flatspec.AnyFlatSpec
import superscalar.backend.csr.PrivMode
import superscalar.common._

class PmpAddressMaskTestHarness extends Module {
  private val pAddrBits = MmuConstants.ppnBits + MmuConstants.pageOffsetBits
  val io = IO(new Bundle {
    val cfg_byte = Input(UInt(8.W))
    val pmpaddr = Input(UInt(64.W))
    val mask = Output(UInt(pAddrBits.W))
  })

  io.mask := PmpAddressMask(io.cfg_byte, io.pmpaddr, pAddrBits)
}

class PmaPmpCheckerTest extends AnyFlatSpec with ChiselScalatestTester {
  implicit val p: Parameters = Parameters.empty.alterPartial {
    case SSCoreParamsKey => SSCoreParams()
  }

  private val napot64K = BigInt("00801fff", 16)
  private val testAddr = BigInt("02004000", 16)
  private val testDram = Seq(PmaRegion.dram(BigInt("80000000", 16), BigInt("100000", 16)))
  private val pAddrBits = MmuConstants.ppnBits + MmuConstants.pageOffsetBits

  private def init(dut: PmaPmpChecker): Unit = {
    dut.io.paddr.poke(testAddr.U)
    dut.io.size.poke(0.U)
    dut.io.access.poke(MmuAccessType.store)
    dut.io.priv_mode.poke(PrivMode.M)
    dut.io.pmpcfg.foreach(_.poke(0.U))
    dut.io.pmpaddr.foreach(_.poke(0.U))
    dut.io.pmpmask.foreach(_.poke(0.U))
  }

  private def napotMask(pmpaddr: BigInt, cfgByte: Int): BigInt = {
    val rawWidth = pAddrBits - 2
    val encodedWidth = rawWidth + 1
    val encodedMask = (BigInt(1) << encodedWidth) - 1
    val encodedAddr = ((pmpaddr & ((BigInt(1) << rawWidth) - 1)) << 1) | ((cfgByte >> 3) & 1)
    val matchMask = encodedAddr & (~(encodedAddr + 1) & encodedMask)
    ((matchMask & ((BigInt(1) << rawWidth) - 1)) << 2) | 3
  }

  private def configureEntry(dut: PmaPmpChecker, index: Int, cfg: Int): Unit = {
    val cfgWord = dut.io.pmpcfg(0).peek().litValue
    val cfgMask = BigInt(0xff) << (8 * index)
    dut.io.pmpcfg(0).poke(((cfgWord & ~cfgMask) | (BigInt(cfg) << (8 * index))).U)
    dut.io.pmpaddr(index).poke(napot64K.U)
    dut.io.pmpmask(index).poke(napotMask(napot64K, cfg).U)
  }

  behavior of "PmaPmpChecker"

  it should "predecode NAPOT masks including minimum and full-space regions" in {
    test(new PmpAddressMaskTestHarness) { dut =>
      dut.io.cfg_byte.poke(0x19.U)
      dut.io.pmpaddr.poke(BigInt("20000000", 16).U)
      dut.io.mask.expect(7.U) // 8-byte NAPOT region

      dut.io.pmpaddr.poke(BigInt("20000001", 16).U)
      dut.io.mask.expect(15.U) // 16-byte NAPOT region

      dut.io.pmpaddr.poke(((BigInt(1) << (pAddrBits - 2)) - 1).U)
      dut.io.mask.expect("hffffffff".U) // all physical address bits ignored
    }
  }

  it should "allow M-mode to bypass an unlocked matching entry" in {
    test(new PmaPmpChecker) { dut =>
      init(dut)
      configureEntry(dut, 0, 0x18) // NAPOT, no R/W/X, unlocked
      dut.io.allow.expect(true.B)

      dut.io.priv_mode.poke(PrivMode.S)
      dut.io.allow.expect(false.B)
    }
  }

  it should "apply permissions to M-mode when the matching entry is locked" in {
    test(new PmaPmpChecker) { dut =>
      init(dut)
      configureEntry(dut, 0, 0x98) // locked NAPOT, no R/W/X
      dut.io.allow.expect(false.B)
    }
  }

  it should "deny an address outside PMP entries in S-mode" in {
    test(new PmaPmpChecker) { dut =>
      init(dut)
      dut.io.allow.expect(true.B)

      dut.io.priv_mode.poke(PrivMode.S)
      dut.io.allow.expect(false.B)
    }
  }

  it should "match the eighth PMP entry" in {
    test(new PmaPmpChecker) { dut =>
      init(dut)
      dut.io.priv_mode.poke(PrivMode.S)
      dut.io.pmpcfg(0).poke(BigInt("1800000000000000", 16).U)
      dut.io.pmpaddr(7).poke(napot64K.U)
      dut.io.pmpmask(7).poke(napotMask(napot64K, 0x18).U)
      dut.io.allow.expect(false.B)

      dut.io.pmpcfg(0).poke(BigInt("1b00000000000000", 16).U)
      dut.io.allow.expect(true.B)
    }
  }

  it should "use the lowest-numbered matching entry" in {
    test(new PmaPmpChecker) { dut =>
      init(dut)
      dut.io.priv_mode.poke(PrivMode.S)
      dut.io.pmpaddr(0).poke(napot64K.U)
      dut.io.pmpaddr(1).poke(napot64K.U)
      dut.io.pmpmask(0).poke(napotMask(napot64K, 0x18).U)
      dut.io.pmpmask(1).poke(napotMask(napot64K, 0x1f).U)
      dut.io.pmpcfg(0).poke(BigInt("00001f18", 16).U)

      // Entry 0 matches first and denies the store; entry 1 must not override it.
      dut.io.allow.expect(false.B)
    }
  }

  it should "reject an access that crosses an NA4 PMP boundary" in {
    val pma = Seq(PmaRegion.dram(BigInt("80000000", 16), BigInt("100000", 16)))
    test(new PmaPmpChecker(pma)) { dut =>
      init(dut)
      dut.io.paddr.poke(BigInt("80006000", 16).U)
      dut.io.access.poke(MmuAccessType.load)
      dut.io.priv_mode.poke(PrivMode.S)

      // Entry 0: NA4 at 0x80006000, readable and unlocked.
      dut.io.pmpcfg(0).poke(BigInt("11", 16).U)
      dut.io.pmpaddr(0).poke(BigInt("20001800", 16).U)

      dut.io.size.poke(2.U) // 4-byte load fits in the 4-byte region.
      dut.io.allow.expect(true.B)

      dut.io.size.poke(3.U) // 8-byte load crosses [0x80006000, 0x80006004).
      dut.io.allow.expect(false.B)
    }
  }

  it should "detect an NA4 overlap when the access endpoints are both outside the region" in {
    val pma = Seq(PmaRegion.dram(BigInt("80000000", 16), BigInt("100000", 16)))
    test(new PmaPmpChecker(pma)) { dut =>
      init(dut)
      dut.io.paddr.poke(BigInt("80005ffe", 16).U)
      dut.io.size.poke(3.U) // [0x80005ffe, 0x80006006) covers the NA4 region.
      dut.io.access.poke(MmuAccessType.load)
      dut.io.priv_mode.poke(PrivMode.S)
      dut.io.pmpcfg(0).poke(BigInt("11", 16).U) // NA4 at 0x80006000, readable.
      dut.io.pmpaddr(0).poke(BigInt("20001800", 16).U)

      dut.io.pmp_match.hit_vec(0).expect(true.B)
      dut.io.pmp_match.contains_vec(0).expect(false.B)
      dut.io.allow.expect(false.B)
    }
  }

  it should "not combine permissions from two PMP entries" in {
    val pma = Seq(PmaRegion.dram(BigInt("80000000", 16), BigInt("100000", 16)))
    test(new PmaPmpChecker(pma)) { dut =>
      init(dut)
      dut.io.paddr.poke(BigInt("80006000", 16).U)
      dut.io.access.poke(MmuAccessType.load)
      dut.io.priv_mode.poke(PrivMode.S)

      // Two adjacent readable NA4 entries must not be combined for one load.
      dut.io.pmpcfg(0).poke(BigInt("1111", 16).U)
      dut.io.pmpaddr(0).poke(BigInt("20001800", 16).U)
      dut.io.pmpaddr(1).poke(BigInt("20001801", 16).U)

      dut.io.size.poke(2.U)
      dut.io.allow.expect(true.B)
      dut.io.size.poke(3.U)
      dut.io.allow.expect(false.B)
    }
  }

  it should "not let a later entry rescue an earlier partial match" in {
    test(new PmaPmpChecker(testDram)) { dut =>
      init(dut)
      dut.io.paddr.poke(BigInt("80006000", 16).U)
      dut.io.size.poke(3.U)
      dut.io.access.poke(MmuAccessType.load)
      dut.io.priv_mode.poke(PrivMode.S)

      // Entry 0 overlaps only the first four bytes; entry 1 covers all eight.
      // The earlier partial match owns the access, so entry 1 cannot rescue it.
      dut.io.pmpcfg(0).poke(BigInt("1911", 16).U)
      dut.io.pmpaddr(0).poke(BigInt("20001800", 16).U)
      dut.io.pmpaddr(1).poke(BigInt("20001800", 16).U)
      dut.io.pmpmask(1).poke(napotMask(BigInt("20001800", 16), 0x19).U)
      dut.io.allow.expect(false.B)
    }
  }

  it should "check an 8-byte NAPOT region by access interval" in {
    test(new PmaPmpChecker(testDram)) { dut =>
      init(dut)
      dut.io.paddr.poke(BigInt("80000000", 16).U)
      dut.io.size.poke(3.U)
      dut.io.access.poke(MmuAccessType.load)
      dut.io.priv_mode.poke(PrivMode.S)
      dut.io.pmpcfg(0).poke(0x19.U) // NAPOT, readable
      dut.io.pmpaddr(0).poke(BigInt("20000000", 16).U) // [0x80000000, 0x80000008)
      dut.io.pmpmask(0).poke(napotMask(BigInt("20000000", 16), 0x19).U)

      dut.io.allow.expect(true.B)
      dut.io.size.poke(0.U)
      dut.io.paddr.poke(BigInt("80000007", 16).U)
      dut.io.allow.expect(true.B)

      dut.io.size.poke(3.U)
      dut.io.paddr.poke(BigInt("80000001", 16).U)
      // An 8-byte access starting one byte into the region straddles its end.
      dut.io.allow.expect(false.B)
      dut.io.size.poke(0.U)
      dut.io.paddr.poke(BigInt("80000008", 16).U)
      dut.io.allow.expect(false.B)
    }
  }

  it should "check a 16-byte NAPOT region and its upper boundary" in {
    test(new PmaPmpChecker(testDram)) { dut =>
      init(dut)
      dut.io.paddr.poke(BigInt("80000000", 16).U)
      dut.io.access.poke(MmuAccessType.load)
      dut.io.priv_mode.poke(PrivMode.S)
      dut.io.pmpcfg(0).poke(0x19.U) // NAPOT, readable
      dut.io.pmpaddr(0).poke(BigInt("20000001", 16).U) // [0x80000000, 0x80000010)
      dut.io.pmpmask(0).poke(napotMask(BigInt("20000001", 16), 0x19).U)

      dut.io.paddr.poke(BigInt("8000000e", 16).U)
      dut.io.size.poke(1.U)
      dut.io.allow.expect(true.B)

      dut.io.paddr.poke(BigInt("8000000f", 16).U)
      dut.io.allow.expect(false.B)
      dut.io.paddr.poke(BigInt("80000010", 16).U)
      dut.io.size.poke(0.U)
      dut.io.allow.expect(false.B)
    }
  }

  it should "detect a NAPOT overlap when the access starts below the region" in {
    val pma = Seq(PmaRegion.dram(BigInt("7fff0000", 16), BigInt("20000", 16)))
    test(new PmaPmpChecker(pma)) { dut =>
      init(dut)
      dut.io.paddr.poke(BigInt("7ffffff9", 16).U)
      dut.io.size.poke(3.U)
      dut.io.access.poke(MmuAccessType.load)
      dut.io.priv_mode.poke(PrivMode.S)
      dut.io.pmpcfg(0).poke(0x19.U) // NAPOT region begins at 0x80000000
      dut.io.pmpaddr(0).poke(BigInt("20000000", 16).U)
      dut.io.pmpmask(0).poke(7.U)

      // The final byte overlaps the protected region, but the access is not
      // wholly contained by it and therefore must fault.
      dut.io.allow.expect(false.B)
    }
  }

  it should "allow a four-byte NA4 access ending at the physical address limit" in {
    val topOfAddressSpace = Seq(
      PmaRegion.dram(BigInt("fffff000", 16), BigInt("1000", 16))
    )
    test(new PmaPmpChecker(topOfAddressSpace)) { dut =>
      init(dut)
      dut.io.paddr.poke(BigInt("fffffffc", 16).U)
      dut.io.size.poke(2.U)
      dut.io.access.poke(MmuAccessType.load)
      dut.io.priv_mode.poke(PrivMode.S)
      dut.io.pmpcfg(0).poke(0x11.U) // NA4, readable
      dut.io.pmpaddr(0).poke(BigInt("3fffffff", 16).U)
      dut.io.allow.expect(true.B)

      // The same start with an 8-byte access exceeds the implemented PA space.
      dut.io.size.poke(3.U)
      dut.io.allow.expect(false.B)
    }
  }

  it should "preserve byte-wise permissions across adjacent equal-attribute PMA regions" in {
    val adjacentDram = Seq(
      PmaRegion.dram(BigInt("80000000", 16), 4),
      PmaRegion.dram(BigInt("80000004", 16), 4)
    )
    test(new PmaPmpChecker(adjacentDram)) { dut =>
      init(dut)
      dut.io.paddr.poke(BigInt("80000000", 16).U)
      dut.io.size.poke(3.U)
      dut.io.access.poke(MmuAccessType.load)

      dut.io.allow.expect(true.B)
      dut.io.cacheable.expect(true.B)
      dut.io.mmio.expect(false.B)
    }
  }
}
