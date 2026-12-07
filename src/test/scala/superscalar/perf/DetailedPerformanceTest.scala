package superscalar.perf

import chisel3._
import chiseltest._
import org.chipsalliance.cde.config.Parameters
import org.scalatest.flatspec.AnyFlatSpec
import superscalar.common._

class DetailedPerformanceTest extends AnyFlatSpec with ChiselScalatestTester {
  private def clear(data: Data): Unit = data match {
    case x: Bool => x.poke(false.B)
    case x: UInt => x.poke(0.U)
    case x: SInt => x.poke(0.S)
    case x: Record => x.elements.values.foreach(clear)
    case x: Vec[_] => x.foreach(clear)
  }

  behavior of "PerformanceDistribution"

  it should "count three simultaneous samples and include the terminal cycle without clamping" in {
    test(new PerformanceDistribution(3, 16, Seq(0, 1, 2, 4, 8))) { dut =>
      clear(dut.io.control)
      clear(dut.io.samples)
      dut.io.control.clear.poke(true.B)
      dut.clock.step()
      dut.io.control.clear.poke(false.B)
      dut.io.control.active.poke(true.B)
      Seq(0, 1, 1000).zipWithIndex.foreach { case (v, i) =>
        dut.io.samples(i).valid.poke(true.B)
        dut.io.samples(i).bits.poke(v.U)
      }
      dut.clock.step()
      clear(dut.io.samples)
      dut.io.samples(0).valid.poke(true.B)
      dut.io.samples(0).bits.poke(8.U)
      dut.io.control.dump.poke(true.B)
      dut.io.snapshot(0).expect(4.U)
      dut.io.snapshot(1).expect(1009.U)
      dut.io.snapshot(2).expect(1000.U)
      dut.io.snapshot(3).expect(0.U)
      Seq(1, 1, 0, 0, 2).zipWithIndex.foreach { case (v, i) => dut.io.snapshot(4 + i).expect(v.U) }
      dut.clock.step()
      dut.io.control.active.poke(false.B)
      dut.io.samples(0).bits.poke(65535.U)
      dut.io.snapshot(1).expect(1009.U)
      dut.io.control.clear.poke(true.B)
      dut.io.snapshot.foreach(_.expect(0.U))
    }
  }

  it should "report wide sum overflow explicitly rather than losing the high bits silently" in {
    test(new PerformanceDistribution(3, 8, Seq(0, 128), counterWidth = 8)) { dut =>
      clear(dut.io.control)
      dut.io.control.active.poke(true.B)
      dut.io.samples.foreach { s => s.valid.poke(true.B); s.bits.poke(200.U) }
      dut.io.snapshot(0).expect(3.U)
      dut.io.snapshot(1).expect(88.U)
      dut.io.snapshot(2).expect(200.U)
      dut.io.snapshot(3).expect(1.U)
      dut.io.snapshot(5).expect(3.U)
    }
  }

  behavior of "PipelineTimeline"

  private def config: Parameters = Parameters.empty.alterPartial {
    case SSCoreParamsKey => SSCoreConfigs("three-wide-fetch8").copy(robSize = 8, robEntries = 8, enableDifftest = false)
  }

  private def initialize(dut: PipelineTimeline): Unit = {
    clear(dut.io.control)
    clear(dut.io.allocate)
    clear(dut.io.stages)
    clear(dut.io.retire)
    clear(dut.io.redirect)
    clear(dut.io.head)
    dut.io.head_waiting.poke(false.B)
  }

  it should "retain per-instruction timestamps through a window clear and retire three lanes independently" in {
    implicit val p: Parameters = config
    test(new PipelineTimeline(Seq.fill(7)(3))) { dut =>
      initialize(dut)
      dut.io.control.active.poke(true.B)
      dut.io.control.window_id.poke(1.U)
      for (i <- 0 until 3) {
        dut.io.allocate(i).valid.poke(true.B)
        dut.io.allocate(i).bits.rob_ptr.value.poke(i.U)
        dut.io.allocate(i).bits.fu_class.poke(i.U)
      }
      dut.clock.step()
      clear(dut.io.allocate)
      for (stage <- 0 until 7) {
        clear(dut.io.stages)
        dut.io.control.clear.poke((stage == 3).B)
        for (i <- 0 until 3) {
          dut.io.stages(stage)(i).valid.poke(true.B)
          dut.io.stages(stage)(i).bits.rob_ptr.value.poke(i.U)
        }
        dut.clock.step()
      }
      clear(dut.io.stages)
      dut.io.control.clear.poke(false.B)
      dut.io.control.window_id.poke(2.U)
      for (i <- 0 until 3) {
        dut.io.retire(i).valid.poke(true.B)
        dut.io.retire(i).bits.rob_ptr.value.poke(i.U)
        dut.io.samples(i).valid.expect(true.B)
        dut.io.samples(i).fu_class.expect(i.U)
        dut.io.samples(i).born_in_window.expect(false.B)
        dut.io.samples(i).latencies.take(8).foreach(_.expect(1.U))
        dut.io.samples(i).latencies(8).expect(8.U)
      }
      dut.io.unmatched_events.expect(0.U)
      dut.io.allocation_overlaps.expect(0.U)
      dut.clock.step()
      dut.io.samples.foreach(_.observed.expect(false.B))
    }
  }

  it should "reject redirected and reused owners and preserve zero-cycle boundaries" in {
    implicit val p: Parameters = config
    test(new PipelineTimeline(Seq.fill(7)(1))) { dut =>
      initialize(dut)
      dut.io.allocate(0).valid.poke(true.B)
      dut.io.allocate(0).bits.rob_ptr.value.poke(3.U)
      dut.clock.step()
      clear(dut.io.allocate)
      dut.io.redirect.valid.poke(true.B)
      dut.io.redirect.bits.rob_ptr.value.poke(2.U)
      dut.clock.step()
      clear(dut.io.redirect)
      dut.io.stages(0)(0).valid.poke(true.B)
      dut.io.stages(0)(0).bits.rob_ptr.value.poke(3.U)
      dut.io.unmatched_events.expect(0.U)
      dut.io.cancelled_late_events.expect(1.U)
      dut.io.allocate(0).valid.poke(true.B)
      dut.io.allocate(0).bits.rob_ptr.value.poke(3.U)
      dut.io.allocate(0).bits.rob_ptr.flag.poke(true.B)
      dut.clock.step()
      clear(dut.io.allocate)
      dut.io.unmatched_events.expect(0.U)
      dut.io.cancelled_late_events.expect(1.U)
      dut.clock.step()
      dut.io.stages(0)(0).bits.rob_ptr.value.poke(5.U)
      dut.io.unmatched_events.expect(1.U) // Never allocated or cancelled: real integrity failure.
      for (stage <- 0 until 7) {
        dut.io.stages(stage)(0).valid.poke(true.B)
        dut.io.stages(stage)(0).bits.rob_ptr.value.poke(3.U)
        dut.io.stages(stage)(0).bits.rob_ptr.flag.poke(true.B)
      }
      dut.clock.step()
      clear(dut.io.stages)
      dut.io.retire(0).valid.poke(true.B)
      dut.io.retire(0).bits.rob_ptr.value.poke(3.U)
      dut.io.retire(0).bits.rob_ptr.flag.poke(true.B)
      dut.io.samples(0).valid.expect(true.B)
      dut.io.samples(0).latencies(0).expect(2.U)
      dut.io.samples(0).latencies.slice(1, 7).foreach(_.expect(0.U))
      dut.io.samples(0).latencies(7).expect(1.U)
      dut.io.samples(0).latencies(8).expect(3.U)
    }
  }

  it should "retain cancellation identity above the first generation in a non-power-of-two ROB" in {
    implicit val p: Parameters = config.alterPartial {
      case SSCoreParamsKey => SSCoreConfigs("three-wide-fetch8").copy(robSize = 6, robEntries = 6, enableDifftest = false)
    }
    test(new PipelineTimeline(Seq.fill(7)(1))) { dut =>
      initialize(dut)
      dut.io.allocate(0).valid.poke(true.B)
      dut.io.allocate(0).bits.rob_ptr.value.poke(5.U)
      dut.io.allocate(0).bits.rob_ptr.flag.poke(true.B)
      dut.clock.step()
      clear(dut.io.allocate)
      dut.io.redirect.valid.poke(true.B)
      dut.io.redirect.bits.rob_ptr.value.poke(4.U)
      dut.io.redirect.bits.rob_ptr.flag.poke(true.B)
      dut.clock.step()
      clear(dut.io.redirect)
      dut.io.stages(0)(0).valid.poke(true.B)
      dut.io.stages(0)(0).bits.rob_ptr.value.poke(5.U)
      dut.io.stages(0)(0).bits.rob_ptr.flag.poke(true.B)
      dut.io.unmatched_events.expect(0.U)
      dut.io.cancelled_late_events.expect(1.U)
      dut.io.allocate(0).valid.poke(true.B)
      dut.io.allocate(0).bits.rob_ptr.value.poke(5.U)
      dut.io.allocate(0).bits.rob_ptr.flag.poke(false.B)
      dut.clock.step()
      clear(dut.io.allocate)
      dut.io.unmatched_events.expect(0.U)
      dut.io.cancelled_late_events.expect(1.U)
    }
  }

  it should "classify post-retirement store data without modifying retired samples or hiding unknown owners" in {
    implicit val p: Parameters = config
    test(new PipelineTimeline(Seq.fill(7)(1))) { dut =>
      initialize(dut)
      dut.io.allocate(0).valid.poke(true.B)
      dut.io.allocate(0).bits.rob_ptr.value.poke(2.U)
      dut.io.allocate(0).bits.fu_class.poke(3.U)
      dut.clock.step()
      clear(dut.io.allocate)
      dut.io.retire(0).valid.poke(true.B)
      dut.io.retire(0).bits.rob_ptr.value.poke(2.U)
      dut.clock.step()
      clear(dut.io.retire)
      dut.io.stages(4)(0).valid.poke(true.B)
      dut.io.stages(4)(0).bits.rob_ptr.value.poke(2.U)
      dut.io.unmatched_events.expect(0.U)
      dut.io.retired_late_events.expect(1.U)
      dut.io.retired_by_class(3).expect(1.U)
      dut.io.allocate(0).valid.poke(true.B)
      dut.io.allocate(0).bits.rob_ptr.value.poke(2.U)
      dut.io.allocate(0).bits.rob_ptr.flag.poke(true.B)
      dut.clock.step()
      clear(dut.io.allocate)
      dut.io.retired_late_events.expect(1.U)
      dut.io.stages(4)(0).bits.rob_ptr.value.poke(5.U)
      dut.io.unmatched_events.expect(1.U)
      dut.io.retired_late_events.expect(0.U)
    }
  }
}
