package superscalar.backend.datapath

import chisel3._
import chisel3.stage.ChiselStage
import chiseltest._
import org.chipsalliance.cde.config.Parameters
import org.scalatest.flatspec.AnyFlatSpec
import superscalar.common.SSCoreConfig

class DataPathIntegrationTest extends AnyFlatSpec with ChiselScalatestTester {
  implicit val p: Parameters = new SSCoreConfig().toInstance

  behavior of "DataPath"

  it should "elaborate with the current backend configuration" in {
    ChiselStage.emitCHIRRTL(new DataPath)
    succeed
  }

  it should "accept an idle cycle with all inputs quiesced" in {
    test(new DataPath) { dut =>
      dut.io.redirect.valid.poke(false.B)
      for (iq <- dut.io.from_issue_queues) {
        for (port <- iq) {
          port.valid.poke(false.B)
        }
      }
      for (wb <- dut.io.write_back) {
        wb.valid.poke(false.B)
      }
      for (i <- 0 until 32) {
        dut.io.arch_reg_read(i).addr.poke(0.U)
      }
      dut.clock.step(1)
    }
  }
}
