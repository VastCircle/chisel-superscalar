package superscalar.mmu

import chisel3._
import chiseltest._
import org.scalatest.flatspec.AnyFlatSpec
import org.chipsalliance.cde.config.Parameters
import superscalar.common._

class SimpleMMUTest extends AnyFlatSpec with ChiselScalatestTester {
  implicit val p: Parameters = Parameters.empty.alterPartial {
    case SSCoreParamsKey => SSCoreParams()
  }

  behavior of "SimpleMMU"

  private def issueReq(dut: SimpleMMU, vaddr: BigInt, cmd: UInt, isPaddr: Boolean = false): Unit = {
    dut.io.ports(0).req.valid.poke(true.B)
    dut.io.ports(0).req.bits.vaddr.poke(vaddr.U)
    dut.io.ports(0).req.bits.cmd.poke(cmd)
    dut.io.ports(0).req.bits.is_paddr.poke(isPaddr.B)
    dut.clock.step()
    dut.io.ports(0).req.valid.poke(false.B)
  }

  it should "allow cacheable DRAM loads" in {
    test(new SimpleMMU(1)) { dut =>
      issueReq(dut, BigInt("80000040", 16), freechips.rocketchip.rocket.M_XRD)
      dut.io.ports(0).resp.paddr.expect(BigInt("80000040", 16).U)
      dut.io.ports(0).resp.exception.expect(false.B)
      dut.io.ports(0).resp.cacheable.expect(true.B)
      dut.io.ports(0).resp.mmio.expect(false.B)
    }
  }

  it should "raise access fault for addresses outside configured PMA regions" in {
    test(new SimpleMMU(1)) { dut =>
      issueReq(dut, BigInt("40000000", 16), freechips.rocketchip.rocket.M_XWR)
      dut.io.ports(0).resp.exception.expect(true.B)
      dut.io.ports(0).resp.exc_cause.expect(freechips.rocketchip.rocket.Causes.store_access.U)
      dut.io.ports(0).resp.cacheable.expect(false.B)
    }
  }

  it should "identify MMIO regions and stop them from being treated as cacheable" in {
    val regions = Seq(
      SimpleMMURegion.dram(BigInt("80000000", 16), 2L * 1024 * 1024 * 1024),
      SimpleMMURegion.mmio(BigInt("10000000", 16), 0x1000)
    )

    test(new SimpleMMU(1, regions)) { dut =>
      issueReq(dut, BigInt("10000040", 16), freechips.rocketchip.rocket.M_XRD)
      dut.io.ports(0).resp.mmio.expect(true.B)
      dut.io.ports(0).resp.cacheable.expect(false.B)
      dut.io.ports(0).resp.exception.expect(true.B)
      dut.io.ports(0).resp.exc_cause.expect(freechips.rocketchip.rocket.Causes.load_access.U)
    }
  }
}
