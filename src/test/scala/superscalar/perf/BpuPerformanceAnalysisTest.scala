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
        s.ftq_ptr.flag.poke(false.B); s.ftq_ptr.value.poke(3.U)
        s.pc.poke("h80000000".U)
        s.raw_valid.poke(15.U); s.raw_taken.poke(1.U)
        s.btb_hits.poke(0.U); s.btb_branches.poke(0.U)
        s.fetch_mask.poke(7.U); s.selected_taken.poke(false.B); s.selected_index.poke(0.U)
        for (c <- d.io.commits) {
          c.valid.poke(false.B); c.conditional.poke(true.B)
          c.ftq_ptr.flag.poke(false.B); c.ftq_ptr.value.poke(3.U)
          c.pc.poke("h80000000".U); c.slot.poke(0.U)
          c.taken.poke(true.B); c.training_selected.poke(false.B)
        }
      }
      def event(name: String, value: Int): Unit =
        d.io.events(BpuCommitPerformanceMonitor.eventNames.indexOf(name)).expect(value.U)
      idle(); d.clock.step()
      d.io.prediction.valid.poke(true.B); d.clock.step()
      d.io.prediction.valid.poke(false.B)
      d.io.commits(0).valid.poke(true.B); d.io.commits(0).training_selected.poke(true.B)
      event("conditional_with_snapshot", 1); event("raw_direction_correct", 1)
      event("s2_direction_correct", 0); event("raw_correct_taken_btb_miss", 1)
      event("conditional_training_selected", 1)

      d.io.commits(0).valid.poke(false.B)
      d.io.prediction.valid.poke(true.B)
      d.io.prediction.bits.btb_hits.poke(1.U); d.io.prediction.bits.btb_branches.poke(1.U)
      d.io.prediction.bits.selected_taken.poke(true.B); d.clock.step()
      d.io.prediction.valid.poke(false.B); d.io.commits(0).valid.poke(true.B)
      event("raw_direction_correct", 1); event("s2_direction_correct", 1)
      event("raw_correct_s2_wrong", 0)

      idle(); d.io.prediction.valid.poke(true.B)
      d.io.prediction.bits.raw_taken.poke(8.U)
      d.io.prediction.bits.btb_hits.poke(8.U); d.io.prediction.bits.btb_branches.poke(8.U)
      d.clock.step(); d.io.prediction.valid.poke(false.B)
      d.io.commits(0).valid.poke(true.B); d.io.commits(0).pc.poke("h80000006".U)
      d.io.commits(0).slot.poke(3.U)
      event("raw_correct_taken_fetch_masked", 1); event("raw_correct_taken_btb_miss", 0)

      d.io.commits(1).valid.poke(true.B); d.io.commits(1).taken.poke(false.B)
      d.io.commits(0).training_selected.poke(true.B)
      event("cfi_commits", 2); event("conditional_training_omitted", 1)
      event("multi_cfi_commit_cycles", 1)
      d.io.commits(1).conditional.poke(false.B)
      event("conditional_commits", 1); event("conditional_training_omitted", 0)

      idle(); d.io.allocate.valid.poke(true.B); d.clock.step()
      d.io.allocate.valid.poke(false.B); d.io.commits(0).valid.poke(true.B)
      event("conditional_without_snapshot", 1); event("raw_direction_correct", 0)
      d.io.commits(0).valid.poke(false.B); d.io.prediction.valid.poke(true.B); d.clock.step()
      d.io.prediction.valid.poke(false.B); d.io.commits(0).valid.poke(true.B)
      d.io.commits(0).ftq_ptr.flag.poke(true.B)
      event("conditional_without_snapshot", 1)
      d.io.commits(0).ftq_ptr.flag.poke(false.B); d.io.commits(0).pc.poke("h80000008".U)
      event("conditional_without_snapshot", 1)
      d.io.commits(0).pc.poke("h80000000".U); d.io.commits(0).taken.poke(false.B)
      event("raw_wrong_s2_correct", 1); event("raw_direction_correct", 0)
    }
  }
}
