package superscalar.frontend.BPU

import chisel3._
import chiseltest._
import org.chipsalliance.cde.config.Parameters
import org.scalatest.flatspec.AnyFlatSpec
import superscalar.common._

class BpuHistoryHarness(implicit p: Parameters) extends BPU {
  val committed_history = IO(Output(UInt(ssParams.bpuGHRWidth.W)))
  val speculative_history = IO(Output(UInt(ssParams.bpuGHRWidth.W)))
  committed_history := ghr.io.current_ghr
  speculative_history := ghr.io.compare_ghr
}

class BpuHistoryContractTest extends AnyFlatSpec with ChiselScalatestTester {
  implicit val p: Parameters = Parameters.empty.alterPartial {
    case SSCoreParamsKey => SSCoreParams(enableDifftest = false, bpuGShareSize = 8)
  }
  private def clear(data: Data): Unit = data match {
    case x if chisel3.reflect.DataMirror.directionOf(x) == ActualDirection.Output => ()
    case x: Bool => x.poke(false.B)
    case x: UInt => x.poke(0.U)
    case x: Record => x.elements.values.foreach(clear)
    case x: Vec[_] => x.foreach(clear)
  }

  it should "separate real committed history from delayed training and use the owner checkpoint on redirect" in {
    test(new BpuHistoryHarness) { dut =>
      clear(dut.io.from_ftq)
      dut.io.start.poke(false.B)
      dut.io.init_pc.poke(0x1000.U)
      dut.io.to_ftq.s1.ready.poke(false.B)
      dut.io.to_ftq.s2.ready.poke(false.B)
      dut.clock.step(2)
      dut.io.from_ftq.commit_history.valid.poke(true.B)
      dut.io.from_ftq.commit_history.bits.branch_mask.poke(3.U)
      dut.io.from_ftq.commit_history.bits.taken_bits.poke(1.U) // T, NT
      dut.io.from_ftq.commit_history.bits.br_num.poke(2.U)
      dut.clock.step()
      dut.io.from_ftq.commit_history.valid.poke(false.B)
      dut.committed_history.expect(2.U)

      // Predictor-table training may drain much later than ROB retirement.
      // It must not append either branch outcome to committed history again.
      dut.io.from_ftq.update.valid.poke(true.B)
      dut.io.from_ftq.update.bits.is_commit_update.poke(true.B)
      dut.io.from_ftq.update.bits.cfi_is_br.poke(true.B)
      dut.io.from_ftq.update.bits.br_mask.poke(1.U)
      dut.io.from_ftq.update.bits.cfi_taken.poke(true.B)
      dut.clock.step()
      dut.io.from_ftq.update.valid.poke(false.B)
      dut.committed_history.expect(2.U)

      dut.io.from_ftq.redirect.valid.poke(true.B)
      dut.io.from_ftq.redirect.bits.target.poke(0x2000.U)
      dut.io.from_ftq.redirect.bits.cfi_type.poke(CFI_BR)
      dut.io.from_ftq.redirect.bits.taken.poke(true.B)
      dut.io.from_ftq.redirect_history.valid.poke(true.B)
      dut.io.from_ftq.redirect_history.bits.poke(0x35.U)
      dut.clock.step()
      dut.speculative_history.expect(0x35.U)
      dut.committed_history.expect(2.U)
    }
  }
}
