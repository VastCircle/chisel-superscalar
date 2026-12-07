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
  val latencyNames = Seq("enqueue_ready", "ready_select", "select_iq_accept", "iq_rf_accept",
    "rf_exu_accept", "execute", "result_completion", "completion_retire", "enqueue_retire")
  val classes = Seq("alu", "bru", "load", "store", "mgu", "other")
  val latencyBins = Seq(0, 1, 2, 4, 8, 16, 32, 64, 128, 256, 512)

  def fuClass(uop: MicroOp): UInt = MuxCase(5.U(3.W), Seq(
    uop.uses_ldq -> 2.U, uop.uses_stq -> 3.U,
    (uop.fu_code(FC_MUL) || uop.fu_code(FC_DIV)) -> 4.U,
    uop.fu_code(FC_BRU) -> 1.U, uop.fu_code(FC_ALU) -> 0.U))
}

class DispatchResourceObservation extends Bundle {
  val rob = Bool()
  val recovering = Bool()
  val iq = Bool()
  val ldq = Bool()
  val sq = Bool()
  val unique = Bool()
  val iqType = UInt(4.W)
}

/** A real observation, never a request to the pipeline being measured. */
class PipelineObservation(implicit p: Parameters) extends SSBundle {
  val robPtr = new RobPtr
}

class PipelineAllocation(implicit p: Parameters) extends PipelineObservation {
  val fuClass = UInt(3.W)
}

/** Passive, ROB-owned instruction timeline. Observer lives across window clears. */
class PipelineTimeline(stagePorts: Seq[Int])(implicit p: Parameters) extends SSModule {
  import PipelinePerformance._
  require(stagePorts.size == stageNames.size && stagePorts.forall(_ > 0))
  val io = IO(new Bundle {
    val control = Input(new PerformanceWindowControl)
    val allocate = Flipped(Vec(ssParams.dispatchWidth, Valid(new PipelineAllocation)))
    val stages = Flipped(MixedVec(stagePorts.map(n => Vec(n, Valid(new PipelineObservation)))))
    val retire = Flipped(Vec(ssParams.commitWidth, Valid(new PipelineObservation)))
    val redirect = Flipped(Valid(new RedirectBundle))
    val head = Input(new RobPtr)
    val headWaiting = Input(Bool())
    val samples = Output(Vec(ssParams.commitWidth, new Bundle {
      val observed = Bool()
      val valid = Bool()
      val fuClass = UInt(3.W)
      val bornInWindow = Bool()
      val latencies = Vec(latencyNames.size, UInt(32.W))
    }))
    val headClass = Output(UInt(3.W))
    val headState = Output(UInt(4.W))
    val unmatchedEvents = Output(UInt(16.W))
    val cancelledLateEvents = Output(UInt(16.W))
    val retiredLateEvents = Output(UInt(16.W))
    val unmatchedByStage = Output(Vec(stageNames.size, UInt(16.W)))
    val cancelledByStage = Output(Vec(stageNames.size, UInt(16.W)))
    val retiredByStage = Output(Vec(stageNames.size, UInt(16.W)))
    val retiredByClass = Output(Vec(6, UInt(16.W)))
    val allocationOverlaps = Output(UInt(8.W))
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
  val retiredClass = Reg(Vec(2 * ssParams.robSize, UInt(3.W)))
  def identity(ptr: RobPtr): UInt = {
    val width = log2Ceil(2 * ssParams.robSize)
    val value = ptr.value.pad(width)
    Mux(ptr.flag, ssParams.robSize.U(width.W) + value, value)
  }
  val classes = Reg(Vec(ssParams.robSize, UInt(3.W)))
  val births = Reg(Vec(ssParams.robSize, UInt(32.W)))
  val birthWindows = Reg(Vec(ssParams.robSize, UInt(32.W)))
  val seen = Seq.fill(stageNames.size)(RegInit(VecInit(Seq.fill(ssParams.robSize)(false.B))))
  val times = Seq.fill(stageNames.size)(Reg(Vec(ssParams.robSize, UInt(32.W))))

  def matches(ptr: RobPtr): Bool = live(ptr.value) && owners(ptr.value) === ptr
  val retireMatches = io.retire.map(r => r.valid && matches(r.bits.robPtr))
  for (i <- 0 until ssParams.robSize) {
    when(live(i) && owners(i).needFlush(io.redirect)) {
      live(i) := false.B
      when(owners(i).flag) { killed(ssParams.robSize + i) := true.B }
        .otherwise { killed(i) := true.B }
    }
  }
  for (r <- io.retire) {
    when(r.valid && matches(r.bits.robPtr)) {
      live(r.bits.robPtr.value) := false.B
      retired(identity(r.bits.robPtr)) := true.B
      retiredClass(identity(r.bits.robPtr)) := classes(r.bits.robPtr.value)
    }
  }
  for ((ports, stage) <- io.stages.zipWithIndex; event <- ports) {
    val idx = event.bits.robPtr.value
    when(event.valid && matches(event.bits.robPtr) && !event.bits.robPtr.needFlush(io.redirect) && !seen(stage)(idx)) {
      seen(stage)(idx) := true.B
      times(stage)(idx) := timer
    }
  }
  // Allocation wins over old bookkeeping. Same-cycle old events never seed a new owner.
  for (a <- io.allocate) {
    val idx = a.bits.robPtr.value
    when(a.valid && !a.bits.robPtr.needFlush(io.redirect)) {
      live(idx) := true.B
      killed(identity(a.bits.robPtr)) := false.B
      retired(identity(a.bits.robPtr)) := false.B
      owners(idx) := a.bits.robPtr
      classes(idx) := a.bits.fuClass
      births(idx) := timer
      birthWindows(idx) := Mux(io.control.active && !io.control.clear, io.control.windowId, 0.U)
      seen.foreach(_(idx) := false.B)
    }
  }
  for ((ports, stage) <- io.stages.zipWithIndex) {
    io.unmatchedByStage(stage) := PopCount(ports.map(e =>
      e.valid && !e.bits.robPtr.needFlush(io.redirect) && !matches(e.bits.robPtr) &&
        !killed(identity(e.bits.robPtr)) && !retired(identity(e.bits.robPtr))))
    io.cancelledByStage(stage) := PopCount(ports.map(e =>
      e.valid && !e.bits.robPtr.needFlush(io.redirect) && !matches(e.bits.robPtr) && killed(identity(e.bits.robPtr))))
    io.retiredByStage(stage) := PopCount(ports.map(e =>
      e.valid && !e.bits.robPtr.needFlush(io.redirect) && !matches(e.bits.robPtr) &&
        !killed(identity(e.bits.robPtr)) && retired(identity(e.bits.robPtr))))
  }
  io.unmatchedEvents := io.unmatchedByStage.reduce(_ +& _)
  io.cancelledLateEvents := io.cancelledByStage.reduce(_ +& _)
  io.retiredLateEvents := io.retiredByStage.reduce(_ +& _)
  for (cls <- 0 until 6) {
    io.retiredByClass(cls) := PopCount(io.stages.flatMap(_.toSeq).map(e =>
      e.valid && !e.bits.robPtr.needFlush(io.redirect) && !matches(e.bits.robPtr) &&
        !killed(identity(e.bits.robPtr)) && retired(identity(e.bits.robPtr)) &&
        retiredClass(identity(e.bits.robPtr)) === cls.U))
  }
  io.allocationOverlaps := PopCount(io.allocate.map(a => a.valid && live(a.bits.robPtr.value) &&
    !owners(a.bits.robPtr.value).needFlush(io.redirect) &&
    !io.retire.map(r => r.valid && r.bits.robPtr === owners(a.bits.robPtr.value)).reduce(_ || _)))
  for ((r, lane) <- io.retire.zipWithIndex) {
    val idx = r.bits.robPtr.value
    val out = io.samples(lane)
    val ordered = (births(idx) +: times.map(_(idx))).sliding(2).map { x =>
      // Unsigned modular intervals are unambiguous for lifetimes < 2^31 cycles.
      !(x(1) - x(0))(31)
    }.reduce(_ && _)
    out.observed := retireMatches(lane)
    out.valid := retireMatches(lane) && seen.map(_(idx)).reduce(_ && _) && ordered && !(timer - births(idx))(31)
    out.fuClass := classes(idx)
    out.bornInWindow := birthWindows(idx) === io.control.windowId && birthWindows(idx) =/= 0.U
    val points = births(idx) +: times.map(_(idx)) :+ timer
    for (j <- 0 until latencyNames.size - 1) { out.latencies(j) := points(j + 1) - points(j) }
    out.latencies.last := timer - births(idx)
  }
  val headKnown = matches(io.head)
  io.headClass := Mux(headKnown, classes(io.head.value), 5.U)
  // The first missing boundary identifies the head's current measured region.
  io.headState := Mux(!headKnown, 8.U, PriorityEncoder(VecInit(seen.map(s => !s(io.head.value)) :+ true.B)))
}
