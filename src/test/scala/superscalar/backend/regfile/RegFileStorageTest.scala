package superscalar.backend.regfile

import chiseltest._
import org.chipsalliance.cde.config.Parameters
import org.scalatest.flatspec.AnyFlatSpec
import superscalar.common._

class RegFileStorageTest extends AnyFlatSpec with ChiselScalatestTester {
  private def runStorageTest(storageType: StorageType): Unit = {
    implicit val p: Parameters = Parameters.empty.alterPartial {
      case SSCoreParamsKey => SSCoreParams(numPregs = 8, storageType = storageType)
    }

    test(new RegFile(numReadPorts = 1, numWritePorts = 1)) { dut =>
      dut.io.read_ports(0).t0_addr.poke(1.U)
      dut.io.write_ports(0).valid.poke(false.B)
      dut.clock.step()
      dut.io.read_ports(0).t1_data.expect(0.U)

      dut.io.write_ports(0).valid.poke(true.B)
      dut.io.write_ports(0).addr.poke(1.U)
      dut.io.write_ports(0).data.poke("h55aa".U)
      dut.clock.step()

      // The write is visible through the existing one-cycle read interface.
      dut.io.write_ports(0).valid.poke(false.B)
      dut.clock.step()
      dut.io.read_ports(0).t1_data.expect("h55aa".U)

      dut.io.read_ports(0).t0_addr.poke(0.U)
      dut.clock.step()
      dut.io.read_ports(0).t1_data.expect(0.U)
    }
  }

  behavior of "RegFile storage independence"

  it should "use the register implementation in reg mode" in {
    runStorageTest(StorageType.Reg)
  }

  it should "keep the register implementation in sram mode" in {
    runStorageTest(StorageType.Sram)
  }
}
