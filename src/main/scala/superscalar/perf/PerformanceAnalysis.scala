package superscalar.perf

import chisel3._
import chisel3.util._
import chisel3.util.experimental.BoringUtils
import org.chipsalliance.cde.config.{Field, Parameters}

// Opt-in simulation observability; architectural HPM CSR behavior is unchanged.
case object PerformanceAnalysisEnabledKey extends Field[Boolean](false)

class PerformanceWindowControl extends Bundle {
  val active = Bool()
  val clear = Bool()
  val dump = Bool()
  val windowId = UInt(32.W)
}

/** Count (start, stop] CPU cycles, including events on the stop cycle. */
class PerformanceCounterBank(entries: Int, counterWidth: Int = 64, incrementWidth: Int = 8) extends Module {
  require(entries > 0 && counterWidth >= incrementWidth && incrementWidth > 0)
  val io = IO(new Bundle {
    val control = Input(new PerformanceWindowControl)
    val increments = Input(Vec(entries, UInt(incrementWidth.W)))
    val totals = Output(Vec(entries, UInt(counterWidth.W)))
    val snapshot = Output(Vec(entries, UInt(counterWidth.W)))
  })
  val counters = RegInit(VecInit(Seq.fill(entries)(0.U(counterWidth.W))))
  val next = Wire(Vec(entries, UInt(counterWidth.W)))
  for (i <- 0 until entries) {
    next(i) := counters(i)
    when (io.control.clear) {
      next(i) := 0.U
    }.elsewhen (io.control.active) {
      next(i) := counters(i) + io.increments(i)
    }
  }
  counters := next
  io.totals := counters
  io.snapshot := next
}

/** UART STX/ETX delimit algorithm windows; terminal dumps are partial. */
class PerformanceWindowController(emitPrints: Boolean = true) extends Module {
  val io = IO(new Bundle {
    val uart = Flipped(Valid(UInt(8.W)))
    val terminal = Input(Bool())
    val control = Output(new PerformanceWindowControl)
    val complete = Output(Bool())
    val spanCycles = Output(UInt(64.W))
  })
  val active = RegInit(false.B)
  val windowId = RegInit(0.U(32.W))
  val cycles = RegInit(0.U(64.W))
  val begin = RegInit(0.U(64.W))
  cycles := cycles + 1.U
  val startMarker = io.uart.valid && io.uart.bits === 2.U
  val stopMarker = io.uart.valid && io.uart.bits === 3.U
  val start = startMarker && !active && !io.terminal
  val dump = active && (stopMarker || io.terminal)
  when (start) {
    active := true.B
    windowId := windowId + 1.U
    begin := cycles
  }.elsewhen (dump) {
    active := false.B
  }
  io.control.active := active
  io.control.clear := start
  io.control.dump := dump
  io.control.windowId := windowId
  io.complete := stopMarker && active
  io.spanCycles := Mux(active, cycles - begin, 0.U)
  if (emitPrints) {
    when (start) {
      printf(p"[PERF_BEGIN] id=${windowId + 1.U} cycle=$cycles\n")
    }
    when (dump) {
      printf(p"[PERF_WINDOW] id=$windowId begin=$begin end=$cycles cycles=${cycles - begin} complete=${io.complete}\n")
    }
    when (startMarker && active) {
      printf(p"[PERF_WARNING] id=$windowId nested_start_ignored\n")
    }
    when (stopMarker && !active) {
      printf(p"[PERF_WARNING] id=$windowId stop_without_start\n")
    }
  }
}

object PerformanceAnalysis {
  val controlName = "superscalar_performance_window_control"

  def observe(scope: String, events: Seq[(String, UInt)])(implicit p: Parameters): Unit = {
    if (p(PerformanceAnalysisEnabledKey)) {
      require(events.nonEmpty && events.map(_._1).distinct.size == events.size)
      require((scope +: events.map(_._1)).forall(_.matches("[A-Za-z0-9_.]+")))
      val control = WireDefault(0.U.asTypeOf(new PerformanceWindowControl))
      BoringUtils.addSink(control, controlName, disableDedup = true)
      val bank = Module(new PerformanceCounterBank(events.size))
      bank.io.control := control
      for (((_, event), index) <- events.zipWithIndex) {
        require(event.getWidth <= 8, s"performance event $scope.${events(index)._1} exceeds 8 bits")
        bank.io.increments(index) := event
      }
      when (control.dump) {
        for (((name, _), index) <- events.zipWithIndex) {
          printf(p"[PERF_EVENT] id=${control.windowId} scope=$scope name=$name value=${bank.io.snapshot(index)}\n")
        }
      }
    }
  }
}
