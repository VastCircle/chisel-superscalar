package superscalar.perf

import chisel3._
import chisel3.util._
import chiseltest._
import org.scalatest.flatspec.AnyFlatSpec

class WindowCounterHarness extends Module {
  val io = IO(new Bundle {
    val uart = Flipped(Valid(UInt(8.W)))
    val terminal = Input(Bool())
    val increment = Input(UInt(8.W))
    val active = Output(Bool())
    val dump = Output(Bool())
    val complete = Output(Bool())
    val snapshot = Output(UInt(64.W))
  })
  val window = Module(new PerformanceWindowController(emitPrints = false))
  val bank = Module(new PerformanceCounterBank(1))
  window.io.uart := io.uart
  window.io.terminal := io.terminal
  bank.io.control := window.io.control
  bank.io.increments(0) := io.increment
  io.active := window.io.control.active
  io.dump := window.io.control.dump
  io.complete := window.io.complete
  io.snapshot := bank.io.snapshot(0)
}

class PerformanceAnalysisTest extends AnyFlatSpec with ChiselScalatestTester {
  behavior of "PerformanceCounterBank"

  it should "match independent reference accounting across clear, dump, inactive cycles and wrap" in {
    test(new PerformanceCounterBank(3, counterWidth = 8, incrementWidth = 4)) { dut =>
      val random = new scala.util.Random(20261201)
      var expected = Vector.fill(3)(BigInt(0))
      dut.io.control.window_id.poke(1.U)
      for (cycle <- 0 until 160) {
        val clear = cycle % 23 == 0
        val active = cycle < 35 || random.nextBoolean()
        val dump = cycle % 9 == 0
        val increments = Vector.fill(3)(random.nextInt(16))
        dut.io.control.clear.poke(clear.B)
        dut.io.control.active.poke(active.B)
        dut.io.control.dump.poke(dump.B)
        increments.zipWithIndex.foreach { case (n, i) => dut.io.increments(i).poke(n.U) }
        expected.zipWithIndex.foreach { case (n, i) => dut.io.totals(i).expect(n.U) }
        val next = expected.zip(increments).map { case (old, inc) =>
          if (clear) BigInt(0) else if (active) (old + inc) & 255 else old
        }
        next.zipWithIndex.foreach { case (n, i) => dut.io.snapshot(i).expect(n.U) }
        dut.clock.step()
        expected = next
        expected.zipWithIndex.foreach { case (n, i) => dut.io.totals(i).expect(n.U) }
      }
      // Force overflow rather than relying on random increments between clears.
      dut.io.control.clear.poke(true.B)
      dut.clock.step()
      dut.io.control.clear.poke(false.B)
      dut.io.control.active.poke(true.B)
      for (i <- 0 until 3) dut.io.increments(i).poke(15.U)
      dut.clock.step(17)
      for (i <- 0 until 3) dut.io.totals(i).expect(255.U)
      dut.clock.step()
      for (i <- 0 until 3) dut.io.totals(i).expect(14.U)
    }
  }

  behavior of "PerformanceWindowController"

  it should "ignore stray/nested markers and distinguish complete windows from terminal snapshots" in {
    test(new PerformanceWindowController(emitPrints = false)) { dut =>
      dut.io.uart.valid.poke(false.B)
      dut.io.uart.bits.poke(0.U)
      dut.io.terminal.poke(false.B)
      dut.clock.step(2)
      dut.io.uart.valid.poke(true.B)
      dut.io.uart.bits.poke(3.U)
      dut.io.control.dump.expect(false.B)
      dut.clock.step()
      dut.io.uart.bits.poke(2.U)
      dut.io.control.clear.expect(true.B)
      dut.clock.step()
      dut.io.control.active.expect(true.B)
      dut.io.control.window_id.expect(1.U)
      dut.io.control.clear.expect(false.B) // A held/nested start cannot clear counters.
      dut.clock.step()
      dut.io.control.window_id.expect(1.U)
      dut.io.uart.valid.poke(false.B)
      dut.clock.step(4)
      dut.io.span_cycles.expect(6.U)
      dut.io.uart.valid.poke(true.B)
      dut.io.uart.bits.poke(3.U)
      dut.io.control.dump.expect(true.B)
      dut.io.complete.expect(true.B)
      dut.clock.step()
      dut.io.control.active.expect(false.B)
      dut.io.uart.bits.poke(2.U)
      dut.clock.step()
      dut.io.control.window_id.expect(2.U)
      dut.io.uart.valid.poke(false.B)
      dut.io.terminal.poke(true.B)
      dut.io.control.dump.expect(true.B)
      dut.io.complete.expect(false.B)
      dut.clock.step()
      dut.io.control.active.expect(false.B)
      dut.io.control.dump.expect(false.B)
    }
  }

  it should "exclude the start marker and include the final dump cycle exactly once" in {
    test(new WindowCounterHarness) { dut =>
      dut.io.uart.valid.poke(false.B)
      dut.io.uart.bits.poke(0.U)
      dut.io.terminal.poke(false.B)
      dut.io.increment.poke(100.U)
      dut.clock.step(3)
      dut.io.snapshot.expect(0.U)
      dut.io.uart.valid.poke(true.B)
      dut.io.uart.bits.poke(2.U)
      dut.io.snapshot.expect(0.U)
      dut.clock.step()
      dut.io.uart.valid.poke(false.B)
      dut.io.increment.poke(3.U)
      dut.clock.step()
      dut.io.uart.valid.poke(true.B)
      dut.io.uart.bits.poke(3.U)
      dut.io.increment.poke(4.U)
      dut.io.dump.expect(true.B)
      dut.io.complete.expect(true.B)
      dut.io.snapshot.expect(7.U)
      dut.clock.step()
      dut.io.uart.valid.poke(false.B)
      dut.io.increment.poke(200.U)
      dut.io.snapshot.expect(7.U)
      dut.clock.step(3)
      dut.io.snapshot.expect(7.U)
    }
  }
}
