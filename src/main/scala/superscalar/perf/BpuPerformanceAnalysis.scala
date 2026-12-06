package superscalar.perf

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.frontend.FtqPtr

/** Passive S2 observation, before BTB/type/mask/first-taken selection. */
class BpuPerformancePrediction(implicit p: Parameters) extends SSBundle {
  val ftqPtr = new FtqPtr
  val pc = UInt(ssParams.vaddrBitsExtended.W)
  val rawValid = UInt(ssParams.bankWidth.W)
  val rawTaken = UInt(ssParams.bankWidth.W)
  val btbHits = UInt(ssParams.bankWidth.W)
  val btbBranches = UInt(ssParams.bankWidth.W)
  val fetchMask = UInt(ssParams.bankWidth.W)
  val selectedTaken = Bool()
  val selectedIndex = UInt(log2Ceil(ssParams.bankWidth).W)
}

class BpuPerformanceCommit(implicit p: Parameters) extends SSBundle {
  val valid = Bool() // Resolved, non-walk committed CFI.
  val conditional = Bool()
  val ftqPtr = new FtqPtr
  val pc = UInt(ssParams.vaddrBitsExtended.W)
  val slot = UInt(log2Ceil(ssParams.bankWidth).W)
  val taken = Bool()
  val isRVC = Bool()
  val trainingSelected = Bool()
}

object BpuCommitPerformanceMonitor {
  val predictionName = "superscalar_bpu_performance_prediction"
  val eventNames = Seq(
    "cfi_commits", "conditional_commits", "conditional_with_snapshot",
    "conditional_without_snapshot", "raw_direction_correct", "s2_direction_correct",
    "raw_correct_s2_wrong", "raw_wrong_s2_correct", "btb_misses",
    "btb_type_misses", "raw_correct_taken_btb_miss", "raw_correct_taken_type_miss",
    "raw_correct_taken_fetch_masked", "raw_correct_taken_fetch_masked_before_start",
    "raw_correct_taken_fetch_masked_last_parcel",
    "raw_correct_taken_fetch_masked_last_parcel_rvc",
    "raw_correct_taken_fetch_masked_last_parcel_rvi",
    "raw_correct_taken_fetch_masked_other", "raw_correct_taken_not_selected",
    "other_adoption_losses", "taken_conditional_commits",
    "cfi_training_selected", "conditional_training_selected",
    "conditional_training_omitted"
  ) ++ (0 until 8).map(i => s"raw_correct_taken_fetch_masked_slot_$i") ++
    Seq("multi_cfi_commit_cycles")
}

/** Simulation-only shadow state; never feeds predictor or pipeline control. */
class BpuCommitPerformanceMonitor(implicit p: Parameters) extends SSModule {
  import BpuCommitPerformanceMonitor._
  val io = IO(new Bundle {
    val allocate = Input(Valid(new FtqPtr))
    val prediction = Input(Valid(new BpuPerformancePrediction))
    val commits = Input(Vec(ssParams.commitWidth, new BpuPerformanceCommit))
    val events = Output(Vec(eventNames.size, UInt(8.W)))
  })
  private val snapshots = Reg(Vec(ssParams.ftqSize, new BpuPerformancePrediction))
  private val snapshotValid = RegInit(VecInit(Seq.fill(ssParams.ftqSize)(false.B)))
  when (io.allocate.valid) {
    snapshotValid(io.allocate.bits.value) := false.B
  }
  when (io.prediction.valid) {
    snapshots(io.prediction.bits.ftqPtr.value) := io.prediction.bits
    snapshotValid(io.prediction.bits.ftqPtr.value) := true.B
  }

  val laneEvents = io.commits.map { c =>
    val s = snapshots(c.ftqPtr.value)
    val blockMask = (~(ssParams.fetchBytes - 1).U(ssParams.vaddrBitsExtended.W))
    val conditional = c.valid && c.conditional
    val known = conditional && snapshotValid(c.ftqPtr.value) &&
      s.ftqPtr === c.ftqPtr && (s.pc & blockMask) === (c.pc & blockMask) && s.rawValid(c.slot)
    val rawCorrect = s.rawTaken(c.slot) === c.taken
    val s2Taken = s.selectedTaken && s.selectedIndex === c.slot
    val s2Correct = s2Taken === c.taken
    val loss = known && rawCorrect && !s2Correct
    val takenLoss = loss && c.taken
    val btbMiss = takenLoss && !s.btbHits(c.slot)
    val typeMiss = takenLoss && s.btbHits(c.slot) && !s.btbBranches(c.slot)
    val masked = takenLoss && s.btbHits(c.slot) && s.btbBranches(c.slot) && !s.fetchMask(c.slot)
    val notSelected = takenLoss && s.btbHits(c.slot) && s.btbBranches(c.slot) && s.fetchMask(c.slot)
    val startSlot = s.pc(
      log2Ceil(ssParams.bankWidth) + log2Ceil(ssParams.coreInstBytes) - 1,
      log2Ceil(ssParams.coreInstBytes)
    )
    val maskedBeforeStart = masked && c.slot < startSlot
    val maskedLastParcel = masked && c.slot === (ssParams.bankWidth - 1).U
    val maskedLastParcelRvc = maskedLastParcel && c.isRVC
    val maskedLastParcelRvi = maskedLastParcel && !c.isRVC
    val maskedOther = masked && !maskedBeforeStart && !maskedLastParcel
    val maskedSlots = (0 until 8).map(i => masked && c.slot === i.U)
    Seq(
      c.valid, conditional, known, conditional && !known,
      known && rawCorrect, known && s2Correct, loss, known && !rawCorrect && s2Correct,
      known && !s.btbHits(c.slot), known && s.btbHits(c.slot) && !s.btbBranches(c.slot),
      btbMiss, typeMiss, masked, maskedBeforeStart, maskedLastParcel,
      maskedLastParcelRvc, maskedLastParcelRvi, maskedOther, notSelected,
      loss && !(btbMiss || typeMiss || masked || notSelected),
      conditional && c.taken, c.valid && c.trainingSelected,
      conditional && c.trainingSelected, conditional && !c.trainingSelected
    ) ++ maskedSlots
  }
  for (i <- eventNames.indices.dropRight(1)) {
    io.events(i) := PopCount(laneEvents.map(_(i)))
  }
  io.events(eventNames.size - 1) := (PopCount(io.commits.map(_.valid)) > 1.U).asUInt
}
