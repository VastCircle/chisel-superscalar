package superscalar.frontend.BPU

import chisel3._
import chiseltest._
import org.chipsalliance.cde.config.Parameters
import org.scalatest.flatspec.AnyFlatSpec
import superscalar.common._

class BpuHistoryHarness(implicit p: Parameters) extends BPU {
  val committedHistory = IO(Output(UInt(ssParams.bpuGHRWidth.W)))
  val speculativeHistory = IO(Output(UInt(ssParams.bpuGHRWidth.W)))
  committedHistory := ghr.io.currentGHR
  speculativeHistory := ghr.io.compareGHR
}

class BpuHistoryContractTest extends AnyFlatSpec with ChiselScalatestTester {
  implicit val p: Parameters = Parameters.empty.alterPartial {
    case SSCoreParamsKey => SSCoreParams(enableDifftest = false, bpuGShareSize = 8)
  }
  private def clear(data: Data): Unit = data match {
    case x: Bool => x.poke(false.B)
    case x: UInt => x.poke(0.U)
    case x: Record => x.elements.values.foreach(clear)
    case x: Vec[_] => x.foreach(clear)
  }

  it should "separate real committed history from delayed training and use the owner checkpoint on redirect" in {
    test(new BpuHistoryHarness) { dut =>
      clear(dut.io.fromFtq)
      dut.io.start.poke(false.B)
      dut.io.initPC.poke(0x1000.U)
      dut.io.toFtq.s1.ready.poke(false.B)
      dut.io.toFtq.s2.ready.poke(false.B)
      dut.clock.step(2)
      dut.io.fromFtq.commitHistory.valid.poke(true.B)
      dut.io.fromFtq.commitHistory.bits.branchMask.poke(3.U)
      dut.io.fromFtq.commitHistory.bits.takenBits.poke(1.U) // T, NT
      dut.io.fromFtq.commitHistory.bits.brNum.poke(2.U)
      dut.clock.step()
      dut.io.fromFtq.commitHistory.valid.poke(false.B)
      dut.committedHistory.expect(2.U)

      // Predictor-table training may drain much later than ROB retirement.
      // It must not append either branch outcome to committed history again.
      dut.io.fromFtq.update.valid.poke(true.B)
      dut.io.fromFtq.update.bits.is_commit_update.poke(true.B)
      dut.io.fromFtq.update.bits.cfi_is_br.poke(true.B)
      dut.io.fromFtq.update.bits.br_mask.poke(1.U)
      dut.io.fromFtq.update.bits.cfi_taken.poke(true.B)
      dut.clock.step()
      dut.io.fromFtq.update.valid.poke(false.B)
      dut.committedHistory.expect(2.U)

      dut.io.fromFtq.redirect.valid.poke(true.B)
      dut.io.fromFtq.redirect.bits.target.poke(0x2000.U)
      dut.io.fromFtq.redirect.bits.cfi_type.poke(CFI_BR)
      dut.io.fromFtq.redirect.bits.taken.poke(true.B)
      dut.io.fromFtq.redirectHistory.valid.poke(true.B)
      dut.io.fromFtq.redirectHistory.bits.poke(0x35.U)
      dut.clock.step()
      dut.speculativeHistory.expect(0x35.U)
      dut.committedHistory.expect(2.U)
    }
  }
}
