package superscalar.frontend

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._

/** Confirm predicted CFIs after assembly/expansion. Conditional mode also adopts
  * the original direction when an early BTB/mask could not redirect safely,
  * and detects a stale BTB hit on a non-CFI instruction.
  * Default mode retains the existing direct-JAL checker interface.
  */
class JalPredictionChecker(enableConditional: Boolean = false)(implicit p: Parameters)
    extends SSModule {
  val io = IO(new Bundle {
    // Assembled instructions and predecode results.
    val valid_mask = Input(UInt(ssParams.fetchWidth.W))
    val exceptions = Input(Vec(ssParams.fetchWidth, Bool()))
    val pc = Input(Vec(ssParams.fetchWidth, UInt(ssParams.vaddrBitsExtended.W)))
    val is_rvc = Input(Vec(ssParams.fetchWidth, Bool()))
    val branches = Input(Vec(ssParams.fetchWidth, new BranchDecodeSignals))

    // Adopted predictions and optional raw conditional predictions.
    val pred_taken = Input(Vec(ssParams.fetchWidth, Bool()))
    val pred_target = Input(Vec(ssParams.fetchWidth, UInt(ssParams.vaddrBitsExtended.W)))
    val raw_prediction = if (enableConditional) Some(Input(new Bundle {
      val valid = UInt(ssParams.fetchWidth.W)
      val taken = UInt(ssParams.fetchWidth.W)
    })) else None

    // Selected CFI or stale-prediction slot and target.
    val has_cfi = Output(Bool())
    val cfi_slot = Output(UInt(log2Ceil(ssParams.fetchWidth).W))
    val cfi_target = Output(UInt(ssParams.vaddrBitsExtended.W))
    val cfi_type = Output(UInt(CFI_SZ.W))

    // Direct-JAL compatibility interface.
    val has_jal = Output(Bool())
    val jal_slot = Output(UInt(log2Ceil(ssParams.fetchWidth).W))
    val jal_target = Output(UInt(ssParams.vaddrBitsExtended.W))

    // Error classification and repaired packet predictions.
    val missing_prediction = Output(Bool())
    val wrong_target = Output(Bool())
    val false_prediction = Output(Bool())
    val corrected_mask = Output(UInt(ssParams.fetchWidth.W))
    val corrected_taken = Output(Vec(ssParams.fetchWidth, Bool()))
    val corrected_target = Output(Vec(ssParams.fetchWidth, UInt(ssParams.vaddrBitsExtended.W)))
  })

  // Build CFI and stale-hit candidate masks.
  val actual_cfi_candidates = VecInit((0 until ssParams.fetchWidth).map { i =>
    val earlier_stop = (0 until i).map(j =>
      io.valid_mask(j) && (io.exceptions(j) || io.pred_taken(j))
    ).foldLeft(false.B)(_ || _)

    val conditional_taken = if (enableConditional) {
      io.branches(i).cfi_type === CFI_BR &&
        (io.pred_taken(i) || (io.raw_prediction.get.valid(i) && io.raw_prediction.get.taken(i)))
    } else false.B

    io.valid_mask(i) && !io.exceptions(i) && !earlier_stop &&
      (io.branches(i).cfi_type === CFI_JAL || conditional_taken)
  })

  val false_hit_candidates = VecInit((0 until ssParams.fetchWidth).map { i =>
    io.valid_mask(i) && !io.exceptions(i) && io.pred_taken(i) &&
      io.branches(i).cfi_type === CFI_X
  })

  val candidates = VecInit((0 until ssParams.fetchWidth).map(i =>
    actual_cfi_candidates(i) || false_hit_candidates(i)
  ))

  // Select the earliest candidate; a stale hit resumes sequential execution.
  io.has_cfi := candidates.asUInt.orR
  io.cfi_slot := PriorityEncoder(candidates)

  val selected_false_hit = io.has_cfi && false_hit_candidates(io.cfi_slot)

  io.false_prediction := selected_false_hit
  io.cfi_type := Mux(
    io.has_cfi && !selected_false_hit,
    io.branches(io.cfi_slot).cfi_type,
    CFI_X
  )

  val sequential_target = io.pc(io.cfi_slot) + Mux(io.is_rvc(io.cfi_slot), 2.U, 4.U)

  io.cfi_target := Mux(
    io.has_cfi,
    Mux(selected_false_hit, sequential_target, io.branches(io.cfi_slot).target),
    0.U
  )

  io.has_jal := io.has_cfi && io.cfi_type === CFI_JAL
  io.jal_slot := io.cfi_slot
  io.jal_target := Mux(io.has_jal, io.cfi_target, 0.U)

  // Classify the selected prediction error.
  io.missing_prediction := io.has_cfi && !selected_false_hit && !io.pred_taken(io.cfi_slot)
  io.wrong_target := io.has_cfi && !selected_false_hit && io.pred_taken(io.cfi_slot) &&
    io.pred_target(io.cfi_slot) =/= io.cfi_target

  // Trim the packet at the selected slot and repair that slot's prediction.
  val corrected_mask = VecInit((0 until ssParams.fetchWidth).map(i =>
    io.valid_mask(i) && (!io.has_cfi || i.U <= io.cfi_slot)
  ))

  io.corrected_mask := corrected_mask.asUInt

  for (i <- 0 until ssParams.fetchWidth) {
    val selected = io.has_cfi && io.cfi_slot === i.U

    io.corrected_taken(i) := corrected_mask(i) &&
      Mux(selected, !selected_false_hit, io.pred_taken(i))
    io.corrected_target(i) := Mux(selected, io.cfi_target, io.pred_target(i))
  }
}
