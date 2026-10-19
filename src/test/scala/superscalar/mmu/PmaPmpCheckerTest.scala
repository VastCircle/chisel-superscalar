package superscalar.mmu

import chisel3._
import chiseltest._
import org.chipsalliance.cde.config.Parameters
import org.scalatest.flatspec.AnyFlatSpec
import superscalar.backend.csr.PrivMode
import superscalar.common._

class PmaPmpCheckerTest extends AnyFlatSpec with ChiselScalatestTester {
  implicit val p: Parameters = Parameters.empty.alterPartial {
    case SSCoreParamsKey => SSCoreParams()
  }

  private val napot64K = BigInt("00801fff", 16)
  private val testAddr = BigInt("02004000", 16)

  private def init(dut: PmaPmpChecker): Unit = {
    dut.io.paddr.poke(testAddr.U)
    dut.io.size.poke(0.U)
    dut.io.access.poke(MmuAccessType.store)
    dut.io.privMode.poke(PrivMode.M)
    dut.io.pmpcfg.foreach(_.poke(0.U))
    dut.io.pmpaddr.foreach(_.poke(0.U))
  }

  private def configureEntry(dut: PmaPmpChecker, index: Int, cfg: Int): Unit = {
    dut.io.pmpcfg(0).poke((BigInt(cfg) << (8 * index)).U)
    dut.io.pmpaddr(index).poke(napot64K.U)
  }

  behavior of "PmaPmpChecker"

  it should "allow M-mode to bypass an unlocked matching entry" in {
    test(new PmaPmpChecker) { dut =>
      init(dut)
      configureEntry(dut, 0, 0x18) // NAPOT, no R/W/X, unlocked
      dut.io.allow.expect(true.B)

      dut.io.privMode.poke(PrivMode.S)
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

      dut.io.privMode.poke(PrivMode.S)
      dut.io.allow.expect(false.B)
    }
  }

  it should "match the eighth PMP entry" in {
    test(new PmaPmpChecker) { dut =>
      init(dut)
      dut.io.privMode.poke(PrivMode.S)
      dut.io.pmpcfg(0).poke(BigInt("1800000000000000", 16).U)
      dut.io.pmpaddr(7).poke(napot64K.U)
      dut.io.allow.expect(false.B)

      dut.io.pmpcfg(0).poke(BigInt("1b00000000000000", 16).U)
      dut.io.allow.expect(true.B)
    }
  }

  it should "use the lowest-numbered matching entry" in {
    test(new PmaPmpChecker) { dut =>
      init(dut)
      dut.io.privMode.poke(PrivMode.S)
      dut.io.pmpaddr(0).poke(napot64K.U)
      dut.io.pmpaddr(1).poke(napot64K.U)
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
      dut.io.privMode.poke(PrivMode.S)

      // Entry 0: NA4 at 0x80006000, readable and unlocked.
      dut.io.pmpcfg(0).poke(BigInt("11", 16).U)
      dut.io.pmpaddr(0).poke(BigInt("20001800", 16).U)

      dut.io.size.poke(2.U) // 4-byte load fits in the 4-byte region.
      dut.io.allow.expect(true.B)

      dut.io.size.poke(3.U) // 8-byte load crosses [0x80006000, 0x80006004).
      dut.io.allow.expect(false.B)
    }
  }

  it should "not combine permissions from two PMP entries" in {
    val pma = Seq(PmaRegion.dram(BigInt("80000000", 16), BigInt("100000", 16)))
    test(new PmaPmpChecker(pma)) { dut =>
      init(dut)
      dut.io.paddr.poke(BigInt("80006000", 16).U)
      dut.io.access.poke(MmuAccessType.load)
      dut.io.privMode.poke(PrivMode.S)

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
}
