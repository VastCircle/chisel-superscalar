package superscalar.perf

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.backend.rob.RobPtr
import superscalar.RedirectBundle

object PipelinePerformance {
  val resourceName = "superscalar_perf_dispatch_resources"
  val readyName = "superscalar_perf_iq_ready_"
  val stageNames = Seq("ready", "selected", "iq_accept", "rf_accept", "exu_accept", "result", "completion")
  val latencyNames = Seq(
    "enqueue_ready", "ready_select", "select_iq_accept", "iq_rf_accept",
    "rf_exu_accept", "execute", "result_completion", "completion_retire", "enqueue_retire"
  )
  val classes = Seq("alu", "bru", "load", "store", "mgu", "other")
  val latencyBins = Seq(0, 1, 2, 4, 8, 16, 32, 64, 128, 256, 512)

  def fuClass(uop: MicroOp): UInt = MuxCase(
    5.U(3.W),
    Seq(
      uop.uses_ldq -> 2.U,
      uop.uses_stq -> 3.U,
      (uop.fu_code(FC_MUL) || uop.fu_code(FC_DIV)) -> 4.U,
      uop.fu_code(FC_BRU) -> 1.U,
      uop.fu_code(FC_ALU) -> 0.U
    )
  )
}

class DispatchResourceObservation extends Bundle {
  val rob = Bool()
  val recovering = Bool()
  val iq = Bool()
  val ldq = Bool()
  val sq = Bool()
  val unique = Bool()
  val iq_type = UInt(4.W)
}

/** A real observation, never a request to the pipeline being measured. */
class PipelineObservation(implicit p: Parameters) extends SSBundle {
  val rob_ptr = new RobPtr
}

class PipelineAllocation(implicit p: Parameters) extends PipelineObservation {
  val fu_class = UInt(3.W)
}

/** Passive, ROB-owned instruction timeline. Observer lives across window clears. */
class PipelineTimeline(stagePorts: Seq[Int])(implicit p: Parameters) extends SSModule {
  import PipelinePerformance._

  require(stagePorts.size == stageNames.size && stagePorts.forall(_ > 0))

  val io = IO(new Bundle {
    // Observed pipeline boundaries and ROB ownership.
    val control = Input(new PerformanceWindowControl)
    val allocate = Flipped(Vec(ssParams.dispatchWidth, Valid(new PipelineAllocation)))
    val stages = Flipped(MixedVec(stagePorts.map(n => Vec(n, Valid(new PipelineObservation)))))
    val retire = Flipped(Vec(ssParams.commitWidth, Valid(new PipelineObservation)))
    val redirect = Flipped(Valid(new RedirectBundle))
    val head = Input(new RobPtr)
    val head_waiting = Input(Bool())

    // Retired timelines and head-stall attribution.
    val samples = Output(Vec(ssParams.commitWidth, new Bundle {
      val observed = Bool()
      val valid = Bool()
      val fu_class = UInt(3.W)
      val born_in_window = Bool()
      val latencies = Vec(latencyNames.size, UInt(32.W))
    }))
    val head_class = Output(UInt(3.W))
    val head_state = Output(UInt(4.W))

    // Events that cannot update a live timeline.
    val unmatched_events = Output(UInt(16.W))
    val cancelled_late_events = Output(UInt(16.W))
    val retired_late_events = Output(UInt(16.W))
    val unmatched_by_stage = Output(Vec(stageNames.size, UInt(16.W)))
    val cancelled_by_stage = Output(Vec(stageNames.size, UInt(16.W)))
    val retired_by_stage = Output(Vec(stageNames.size, UInt(16.W)))
    val retired_by_class = Output(Vec(6, UInt(16.W)))
    val allocation_overlaps = Output(UInt(8.W))
  })

  val timer = RegInit(0.U(32.W))

  timer := timer + 1.U

  val live = RegInit(VecInit(Seq.fill(ssParams.robSize)(false.B)))
  val owners = Reg(Vec(ssParams.robSize, new RobPtr))

  // Keep cancellation tombstones for both pointer generations. Late events
  // from an explicitly killed owner are rejected, not mistaken for new work.
  val killed = RegInit(VecInit(Seq.fill(2 * ssParams.robSize)(false.B)))

  // A split store may retire after AGEN while DGEN is still in flight.
  // Preserve the terminal identity separately; late work never updates samples.
  val retired = RegInit(VecInit(Seq.fill(2 * ssParams.robSize)(false.B)))
  val retired_class = Reg(Vec(2 * ssParams.robSize, UInt(3.W)))

  def identity(ptr: RobPtr): UInt = {
    val width = log2Ceil(2 * ssParams.robSize)
    val value = ptr.value.pad(width)

    Mux(ptr.flag, ssParams.robSize.U(width.W) + value, value)
  }

  val classes = Reg(Vec(ssParams.robSize, UInt(3.W)))
  val births = Reg(Vec(ssParams.robSize, UInt(32.W)))
  val birth_windows = Reg(Vec(ssParams.robSize, UInt(32.W)))
  val seen = Seq.fill(stageNames.size)(RegInit(VecInit(Seq.fill(ssParams.robSize)(false.B))))
  val times = Seq.fill(stageNames.size)(Reg(Vec(ssParams.robSize, UInt(32.W))))

  def matches(ptr: RobPtr): Bool = live(ptr.value) && owners(ptr.value) === ptr

  val retire_matches = io.retire.map(r => r.valid && matches(r.bits.rob_ptr))

  // Cancelled and retired owners leave tombstones for delayed observations.
  for (i <- 0 until ssParams.robSize) {
    when(live(i) && owners(i).needFlush(io.redirect)) {
      live(i) := false.B
      when(owners(i).flag) {
        killed(ssParams.robSize + i) := true.B
      }.otherwise {
        killed(i) := true.B
      }
    }
  }

  for (r <- io.retire) {
    when(r.valid && matches(r.bits.rob_ptr)) {
      live(r.bits.rob_ptr.value) := false.B
      retired(identity(r.bits.rob_ptr)) := true.B
      retired_class(identity(r.bits.rob_ptr)) := classes(r.bits.rob_ptr.value)
    }
  }

  // Capture each boundary at most once for the current live owner.
  for ((ports, stage) <- io.stages.zipWithIndex; event <- ports) {
    val idx = event.bits.rob_ptr.value

    when(
      event.valid && matches(event.bits.rob_ptr) &&
        !event.bits.rob_ptr.needFlush(io.redirect) && !seen(stage)(idx)
    ) {
      seen(stage)(idx) := true.B
      times(stage)(idx) := timer
    }
  }

  // Allocation wins over old bookkeeping. Same-cycle old events never seed a new owner.
  for (a <- io.allocate) {
    val idx = a.bits.rob_ptr.value

    when(a.valid && !a.bits.rob_ptr.needFlush(io.redirect)) {
      live(idx) := true.B
      killed(identity(a.bits.rob_ptr)) := false.B
      retired(identity(a.bits.rob_ptr)) := false.B
      owners(idx) := a.bits.rob_ptr
      classes(idx) := a.bits.fu_class
      births(idx) := timer
      birth_windows(idx) := Mux(io.control.active && !io.control.clear, io.control.window_id, 0.U)
      seen.foreach(_(idx) := false.B)
    }
  }

  // Attribute unmatched events without changing pipeline control.
  for ((ports, stage) <- io.stages.zipWithIndex) {
    io.unmatched_by_stage(stage) := PopCount(ports.map(e =>
      e.valid && !e.bits.rob_ptr.needFlush(io.redirect) && !matches(e.bits.rob_ptr) &&
        !killed(identity(e.bits.rob_ptr)) && !retired(identity(e.bits.rob_ptr))))
    io.cancelled_by_stage(stage) := PopCount(ports.map(e =>
      e.valid && !e.bits.rob_ptr.needFlush(io.redirect) && !matches(e.bits.rob_ptr) && killed(identity(e.bits.rob_ptr))))
    io.retired_by_stage(stage) := PopCount(ports.map(e =>
      e.valid && !e.bits.rob_ptr.needFlush(io.redirect) && !matches(e.bits.rob_ptr) &&
        !killed(identity(e.bits.rob_ptr)) && retired(identity(e.bits.rob_ptr))))
  }

  io.unmatched_events := io.unmatched_by_stage.reduce(_ +& _)
  io.cancelled_late_events := io.cancelled_by_stage.reduce(_ +& _)
  io.retired_late_events := io.retired_by_stage.reduce(_ +& _)

  for (cls <- 0 until 6) {
    io.retired_by_class(cls) := PopCount(io.stages.flatMap(_.toSeq).map(e =>
      e.valid && !e.bits.rob_ptr.needFlush(io.redirect) && !matches(e.bits.rob_ptr) &&
        !killed(identity(e.bits.rob_ptr)) && retired(identity(e.bits.rob_ptr)) &&
        retired_class(identity(e.bits.rob_ptr)) === cls.U))
  }

  io.allocation_overlaps := PopCount(io.allocate.map(a => a.valid && live(a.bits.rob_ptr.value) &&
    !owners(a.bits.rob_ptr.value).needFlush(io.redirect) &&
    !io.retire.map(r => r.valid && r.bits.rob_ptr === owners(a.bits.rob_ptr.value)).reduce(_ || _)))

  // Retired samples use only complete, monotonically ordered timelines.
  for ((r, lane) <- io.retire.zipWithIndex) {
    val idx = r.bits.rob_ptr.value
    val out = io.samples(lane)

    val ordered = (births(idx) +: times.map(_(idx))).sliding(2).map { x =>
      // Unsigned modular intervals are unambiguous for lifetimes < 2^31 cycles.
      !(x(1) - x(0))(31)
    }.reduce(_ && _)

    out.observed := retire_matches(lane)
    out.valid := retire_matches(lane) && seen.map(_(idx)).reduce(_ && _) && ordered && !(timer - births(idx))(31)
    out.fu_class := classes(idx)
    out.born_in_window := birth_windows(idx) === io.control.window_id && birth_windows(idx) =/= 0.U

    val points = births(idx) +: times.map(_(idx)) :+ timer

    for (j <- 0 until latencyNames.size - 1) {
      out.latencies(j) := points(j + 1) - points(j)
    }

    out.latencies.last := timer - births(idx)
  }

  val head_known = matches(io.head)

  io.head_class := Mux(head_known, classes(io.head.value), 5.U)

  // The first missing boundary identifies the head's current measured region.
  io.head_state := Mux(
    !head_known,
    8.U,
    PriorityEncoder(VecInit(seen.map(s => !s(io.head.value)) :+ true.B))
  )
}
