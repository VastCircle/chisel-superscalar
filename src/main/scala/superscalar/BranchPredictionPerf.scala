package superscalar

import chisel3._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._

class BranchPredictionPerfEvents(implicit p: Parameters) extends SSBundle {
  val prediction_requests = UInt(8.W)
  val s1_taken_predictions = UInt(8.W)
  val s2_overrides = UInt(8.W)
  val cfi_resolved = UInt(8.W)
  val conditional_resolved = UInt(8.W)
  val direction_mispredicts = UInt(8.W)
  val target_mispredicts = UInt(8.W)
  val total_mispredicts = UInt(8.W)
  val correct_predictions = UInt(8.W)
  val conditional_direction_correct = UInt(8.W)
}

object BranchPredictionPerfEvents {
  def zero(implicit p: Parameters): BranchPredictionPerfEvents =
    0.U.asTypeOf(new BranchPredictionPerfEvents)
}
