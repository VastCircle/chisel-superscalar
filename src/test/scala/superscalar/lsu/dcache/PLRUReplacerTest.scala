package superscalar.lsu.dcache

import chisel3._
import chiseltest._
import org.chipsalliance.cde.config.Parameters
import org.scalatest.flatspec.AnyFlatSpec
import superscalar.common.{SSCoreParams, SSCoreParamsKey}

class PLRUReplacerTest extends AnyFlatSpec with ChiselScalatestTester {
  implicit val p: Parameters = Parameters.empty.alterPartial {
    case SSCoreParamsKey => SSCoreParams(enableDifftest = false)
  }

  behavior of "PLRUReplacer"

  it should "include a load hit in the next victim decision" in {
    test(new PLRUReplacer(numSets = 64, numWays = 4)) { dut =>
      dut.io.access.valid.poke(false.B)
      dut.io.access.set.poke(0.U)
      dut.io.access.way.poke(0.U)
      dut.io.victim.set.poke(0.U)

      for (way <- 0 until 4) {
        dut.io.access.valid.poke(true.B)
        dut.io.access.way.poke(way.U)
        dut.clock.step()
      }
      dut.io.access.valid.poke(false.B)
      dut.io.victim.way.expect(0.U)

      // This is the update emitted by a load hit. Once way 0 is recent,
      // tree-PLRU must choose way 2 from the initialized state.
      dut.io.access.valid.poke(true.B)
      dut.io.access.way.poke(0.U)
      dut.clock.step()
      dut.io.access.valid.poke(false.B)
      dut.io.victim.way.expect(2.U)
    }
  }
}
