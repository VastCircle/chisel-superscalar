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
  val window_id = UInt(32.W)
}

/** Count (start, stop] CPU cycles, including events on the stop cycle. */
class PerformanceCounterBank(
  entries: Int,
  counterWidth: Int = 64,
  incrementWidth: Int = 8
) extends Module {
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
    val span_cycles = Output(UInt(64.W))
  })

  val active = RegInit(false.B)
  val window_id = RegInit(0.U(32.W))
  val cycles = RegInit(0.U(64.W))
  val begin = RegInit(0.U(64.W))

  cycles := cycles + 1.U

  val start_marker = io.uart.valid && io.uart.bits === 2.U
  val stop_marker = io.uart.valid && io.uart.bits === 3.U
  val start = start_marker && !active && !io.terminal
  val dump = active && (stop_marker || io.terminal)

  when (start) {
    active := true.B
    window_id := window_id + 1.U
    begin := cycles
  }.elsewhen (dump) {
    active := false.B
  }

  io.control.active := active
  io.control.clear := start
  io.control.dump := dump
  io.control.window_id := window_id
  io.complete := stop_marker && active
  io.span_cycles := Mux(active, cycles - begin, 0.U)

  if (emitPrints) {
    when (start) {
      printf(p"[PERF_BEGIN] id=${window_id + 1.U} cycle=$cycles\n")
    }

    when (dump) {
      printf(p"[PERF_WINDOW] id=$window_id begin=$begin end=$cycles cycles=${cycles - begin} complete=${io.complete}\n")
    }

    when (start_marker && active) {
      printf(p"[PERF_WARNING] id=$window_id nested_start_ignored\n")
    }

    when (stop_marker && !active) {
      printf(p"[PERF_WARNING] id=$window_id stop_without_start\n")
    }
  }
}

object PerformanceAnalysis {
  val controlName = "superscalar_performance_window_control"

  def observe(scope: String, events: Seq[(String, UInt)])(implicit p: Parameters): Unit = {
    observeWithWidth(scope, events, 8)
  }

  /** Wide sums (for example multiple retirement latencies); never truncate to 8 bits. */
  def observeWide(scope: String, events: Seq[(String, UInt)])(implicit p: Parameters): Unit = {
    observeWithWidth(scope, events, 64)
  }

  private def observeWithWidth(scope: String, events: Seq[(String, UInt)], width: Int)
    (implicit p: Parameters): Unit = {
    if (p(PerformanceAnalysisEnabledKey)) {
      require(events.nonEmpty && events.map(_._1).distinct.size == events.size)
      require((scope +: events.map(_._1)).forall(_.matches("[A-Za-z0-9_.]+")))
      val control = WireDefault(0.U.asTypeOf(new PerformanceWindowControl))
      BoringUtils.addSink(control, controlName, disableDedup = true)
      val bank = Module(new PerformanceCounterBank(events.size, incrementWidth = width))

      bank.io.control := control
      for (((_, event), index) <- events.zipWithIndex) {
        require(event.getWidth <= width, s"performance event $scope.${events(index)._1} exceeds $width bits")
        bank.io.increments(index) := event
      }

      when (control.dump) {
        for (((name, _), index) <- events.zipWithIndex) {
          printf(p"[PERF_EVENT] id=${control.window_id} scope=$scope name=$name value=${bank.io.snapshot(index)}\n")
        }
      }
    }
  }

  def histogram(scope: String, samples: Seq[Valid[UInt]], boundaries: Seq[Int])
    (implicit p: Parameters): Unit = {
    if (p(PerformanceAnalysisEnabledKey)) {
      val control = WireDefault(0.U.asTypeOf(new PerformanceWindowControl))
      BoringUtils.addSink(control, controlName, disableDedup = true)
      val bank = Module(new PerformanceDistribution(
        samples.size,
        samples.map(_.bits.getWidth).max,
        boundaries
      ))

      bank.io.control := control
      bank.io.samples.zip(samples).foreach { case (port, sample) => port := sample }
      when(control.dump) {
        bank.names.zip(bank.io.snapshot).foreach { case (name, value) =>
          printf(p"[PERF_EVENT] id=${control.window_id} scope=$scope name=$name value=$value\n")
        }
      }
    }
  }
}

/** Multiple samples per cycle, including dump-cycle samples. Last bin is unbounded. */
class PerformanceDistribution(lanes: Int, sampleWidth: Int, boundaries: Seq[Int], counterWidth: Int = 64)
  extends Module {
  require(lanes > 0 && sampleWidth > 0 && counterWidth >= sampleWidth)
  require(
    boundaries.nonEmpty && boundaries.head == 0 &&
      boundaries.sliding(2).forall(x => x.size < 2 || x(0) < x(1))
  )
  val binNames = boundaries.indices.map { i =>
    if (i + 1 == boundaries.size) s"bin_${boundaries(i)}_inf"
    else s"bin_${boundaries(i)}_${boundaries(i + 1)}"
  }

  val names = Seq("samples", "sum", "max", "sum_overflow") ++ binNames
  val io = IO(new Bundle {
    val control = Input(new PerformanceWindowControl)
    val samples = Flipped(Vec(lanes, Valid(UInt(sampleWidth.W))))
    val snapshot = Output(Vec(names.size, UInt(counterWidth.W)))
  })

  val totals = RegInit(VecInit(Seq.fill(names.size)(0.U(counterWidth.W))))
  val next = WireInit(totals)
  val count = PopCount(io.samples.map(_.valid))
  val sum = io.samples.map(s => Mux(s.valid, s.bits, 0.U).pad(counterWidth)).reduce(_ +& _)
  val max = io.samples.map(s => Mux(s.valid, s.bits, 0.U)).reduce((a, b) => Mux(a > b, a, b))
  val sum_next = totals(1) +& sum
  when(io.control.active) {
    next(0) := totals(0) + count
    next(1) := sum_next
    next(2) := Mux(max > totals(2), max, totals(2))
    next(3) := totals(3) + (sum_next >> counterWidth).orR
    for (i <- boundaries.indices) {
      val hits = io.samples.map { s =>
        s.valid && s.bits >= boundaries(i).U &&
          (if (i + 1 == boundaries.size) true.B else s.bits < boundaries(i + 1).U)
      }
      next(4 + i) := totals(4 + i) + PopCount(hits)
    }
  }

  when(io.control.clear) {
    next.foreach(_ := 0.U)
  }
  totals := next
  io.snapshot := next
}
