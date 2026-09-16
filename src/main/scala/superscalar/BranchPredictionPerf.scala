package superscalar

import chisel3._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._

class BranchPredictionPerfEvents(implicit p: Parameters) extends SSBundle {
  val predictionRequests = UInt(8.W)
  val s1TakenPredictions = UInt(8.W)
  val s2Overrides = UInt(8.W)
  val cfiResolved = UInt(8.W)
  val conditionalResolved = UInt(8.W)
  val directionMispredicts = UInt(8.W)
  val targetMispredicts = UInt(8.W)
  val totalMispredicts = UInt(8.W)
  val correctPredictions = UInt(8.W)
  val conditionalDirectionCorrect = UInt(8.W)
}

object BranchPredictionPerfEvents {
  def zero(implicit p: Parameters): BranchPredictionPerfEvents =
    0.U.asTypeOf(new BranchPredictionPerfEvents)
}
