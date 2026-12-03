package superscalar.perf

import chisel3._
import chiseltest._
import org.chipsalliance.cde.config.Parameters
import org.scalatest.flatspec.AnyFlatSpec
import superscalar.common._

class BpuPerformanceAnalysisTest extends AnyFlatSpec with ChiselScalatestTester {
  behavior of "BpuCommitPerformanceMonitor"

  it should "separate direction, adoption and training with FTQ reuse and multiple commit lanes" in {
    implicit val p: Parameters = Parameters.empty.alterPartial {
      case SSCoreParamsKey => SSCoreParams()
    }
    test(new BpuCommitPerformanceMonitor) { d =>
      def idle(): Unit = {
        d.io.allocate.valid.poke(false.B)
        d.io.allocate.bits.flag.poke(false.B)
        d.io.allocate.bits.value.poke(3.U)
        d.io.prediction.valid.poke(false.B)
        val s = d.io.prediction.bits
        s.ftqPtr.flag.poke(false.B); s.ftqPtr.value.poke(3.U)
        s.pc.poke("h80000000".U)
        s.rawValid.poke(15.U); s.rawTaken.poke(1.U)
        s.btbHits.poke(0.U); s.btbBranches.poke(0.U)
        s.fetchMask.poke(7.U); s.selectedTaken.poke(false.B); s.selectedIndex.poke(0.U)
        for (c <- d.io.commits) {
          c.valid.poke(false.B); c.conditional.poke(true.B)
          c.ftqPtr.flag.poke(false.B); c.ftqPtr.value.poke(3.U)
          c.pc.poke("h80000000".U); c.slot.poke(0.U)
          c.taken.poke(true.B); c.trainingSelected.poke(false.B)
        }
      }
      def event(name: String, value: Int): Unit =
        d.io.events(BpuCommitPerformanceMonitor.eventNames.indexOf(name)).expect(value.U)
      idle(); d.clock.step()
      d.io.prediction.valid.poke(true.B); d.clock.step()
      d.io.prediction.valid.poke(false.B)
      d.io.commits(0).valid.poke(true.B); d.io.commits(0).trainingSelected.poke(true.B)
      event("conditional_with_snapshot", 1); event("raw_direction_correct", 1)
      event("s2_direction_correct", 0); event("raw_correct_taken_btb_miss", 1)
      event("conditional_training_selected", 1)

      d.io.commits(0).valid.poke(false.B)
      d.io.prediction.valid.poke(true.B)
      d.io.prediction.bits.btbHits.poke(1.U); d.io.prediction.bits.btbBranches.poke(1.U)
      d.io.prediction.bits.selectedTaken.poke(true.B); d.clock.step()
      d.io.prediction.valid.poke(false.B); d.io.commits(0).valid.poke(true.B)
      event("raw_direction_correct", 1); event("s2_direction_correct", 1)
      event("raw_correct_s2_wrong", 0)

      idle(); d.io.prediction.valid.poke(true.B)
      d.io.prediction.bits.rawTaken.poke(8.U)
      d.io.prediction.bits.btbHits.poke(8.U); d.io.prediction.bits.btbBranches.poke(8.U)
      d.clock.step(); d.io.prediction.valid.poke(false.B)
      d.io.commits(0).valid.poke(true.B); d.io.commits(0).pc.poke("h80000006".U)
      d.io.commits(0).slot.poke(3.U)
      event("raw_correct_taken_fetch_masked", 1); event("raw_correct_taken_btb_miss", 0)

      d.io.commits(1).valid.poke(true.B); d.io.commits(1).taken.poke(false.B)
      d.io.commits(0).trainingSelected.poke(true.B)
      event("cfi_commits", 2); event("conditional_training_omitted", 1)
      event("multi_cfi_commit_cycles", 1)
      d.io.commits(1).conditional.poke(false.B)
      event("conditional_commits", 1); event("conditional_training_omitted", 0)

      idle(); d.io.allocate.valid.poke(true.B); d.clock.step()
      d.io.allocate.valid.poke(false.B); d.io.commits(0).valid.poke(true.B)
      event("conditional_without_snapshot", 1); event("raw_direction_correct", 0)
      d.io.commits(0).valid.poke(false.B); d.io.prediction.valid.poke(true.B); d.clock.step()
      d.io.prediction.valid.poke(false.B); d.io.commits(0).valid.poke(true.B)
      d.io.commits(0).ftqPtr.flag.poke(true.B)
      event("conditional_without_snapshot", 1)
      d.io.commits(0).ftqPtr.flag.poke(false.B); d.io.commits(0).pc.poke("h80000008".U)
      event("conditional_without_snapshot", 1)
      d.io.commits(0).pc.poke("h80000000".U); d.io.commits(0).taken.poke(false.B)
      event("raw_wrong_s2_correct", 1); event("raw_direction_correct", 0)
    }
  }
}
