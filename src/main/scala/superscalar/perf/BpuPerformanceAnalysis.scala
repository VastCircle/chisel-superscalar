package superscalar.perf

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.frontend.FtqPtr

/** Passive S2 observation, before BTB/type/mask/first-taken selection. */
class BpuPerformancePrediction(implicit p: Parameters) extends SSBundle {
  val ftq_ptr = new FtqPtr
  val pc = UInt(ssParams.vaddrBitsExtended.W)
  val raw_valid = UInt(ssParams.bankWidth.W)
  val raw_taken = UInt(ssParams.bankWidth.W)
  val btb_hits = UInt(ssParams.bankWidth.W)
  val btb_branches = UInt(ssParams.bankWidth.W)
  val fetch_mask = UInt(ssParams.bankWidth.W)
  val selected_taken = Bool()
  val selected_index = UInt(log2Ceil(ssParams.bankWidth).W)
}

class BpuPerformanceCommit(implicit p: Parameters) extends SSBundle {
  val valid = Bool() // Resolved, non-walk committed CFI.
  val conditional = Bool()
  val ftq_ptr = new FtqPtr
  val pc = UInt(ssParams.vaddrBitsExtended.W)
  val slot = UInt(log2Ceil(ssParams.bankWidth).W)
  val taken = Bool()
  val is_rvc = Bool()
  val training_selected = Bool()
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
  private val snapshot_valid = RegInit(VecInit(Seq.fill(ssParams.ftqSize)(false.B)))
  when (io.allocate.valid) {
    snapshot_valid(io.allocate.bits.value) := false.B
  }

  when (io.prediction.valid) {
    snapshots(io.prediction.bits.ftq_ptr.value) := io.prediction.bits
    snapshot_valid(io.prediction.bits.ftq_ptr.value) := true.B
  }

  val lane_events = io.commits.map { c =>
    val s = snapshots(c.ftq_ptr.value)
    val block_mask = (~(ssParams.fetchBytes - 1).U(ssParams.vaddrBitsExtended.W))

    // Compare raw direction with the prediction adopted by the frontend.
    val conditional = c.valid && c.conditional
    val known = conditional && snapshot_valid(c.ftq_ptr.value) &&
      s.ftq_ptr === c.ftq_ptr && (s.pc & block_mask) === (c.pc & block_mask) && s.raw_valid(c.slot)
    val raw_correct = s.raw_taken(c.slot) === c.taken
    val s2_taken = s.selected_taken && s.selected_index === c.slot
    val s2_correct = s2_taken === c.taken

    // Attribute lost correct predictions to BTB, masking or selection.
    val loss = known && raw_correct && !s2_correct
    val taken_loss = loss && c.taken
    val btb_miss = taken_loss && !s.btb_hits(c.slot)
    val type_miss = taken_loss && s.btb_hits(c.slot) && !s.btb_branches(c.slot)
    val masked = taken_loss && s.btb_hits(c.slot) && s.btb_branches(c.slot) && !s.fetch_mask(c.slot)
    val not_selected = taken_loss && s.btb_hits(c.slot) && s.btb_branches(c.slot) && s.fetch_mask(c.slot)

    val start_slot = s.pc(
      log2Ceil(ssParams.bankWidth) + log2Ceil(ssParams.coreInstBytes) - 1,
      log2Ceil(ssParams.coreInstBytes)
    )
    val masked_before_start = masked && c.slot < start_slot
    val masked_last_parcel = masked && c.slot === (ssParams.bankWidth - 1).U
    val masked_last_parcel_rvc = masked_last_parcel && c.is_rvc
    val masked_last_parcel_rvi = masked_last_parcel && !c.is_rvc
    val masked_other = masked && !masked_before_start && !masked_last_parcel
    val masked_slots = (0 until 8).map(i => masked && c.slot === i.U)

    Seq(
      c.valid, conditional, known, conditional && !known,
      known && raw_correct, known && s2_correct, loss, known && !raw_correct && s2_correct,
      known && !s.btb_hits(c.slot), known && s.btb_hits(c.slot) && !s.btb_branches(c.slot),
      btb_miss, type_miss, masked, masked_before_start, masked_last_parcel,
      masked_last_parcel_rvc, masked_last_parcel_rvi, masked_other, not_selected,
      loss && !(btb_miss || type_miss || masked || not_selected),
      conditional && c.taken, c.valid && c.training_selected,
      conditional && c.training_selected, conditional && !c.training_selected
    ) ++ masked_slots
  }

  for (i <- eventNames.indices.dropRight(1)) {
    io.events(i) := PopCount(lane_events.map(_(i)))
  }
  io.events(eventNames.size - 1) := (PopCount(io.commits.map(_.valid)) > 1.U).asUInt
}
