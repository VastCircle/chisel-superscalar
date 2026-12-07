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
class JalPredictionChecker(enableConditional: Boolean = false)(implicit p: Parameters) extends SSModule {
  val io = IO(new Bundle {
    val validMask = Input(UInt(ssParams.fetchWidth.W))
    val exceptions = Input(Vec(ssParams.fetchWidth, Bool()))
    val pc = Input(Vec(ssParams.fetchWidth, UInt(ssParams.vaddrBitsExtended.W)))
    val isRVC = Input(Vec(ssParams.fetchWidth, Bool()))
    val branches = Input(Vec(ssParams.fetchWidth, new BranchDecodeSignals))
    val predTaken = Input(Vec(ssParams.fetchWidth, Bool()))
    val predTarget = Input(Vec(ssParams.fetchWidth, UInt(ssParams.vaddrBitsExtended.W)))
    val rawPrediction = if (enableConditional) Some(Input(new Bundle {
      val valid = UInt(ssParams.fetchWidth.W)
      val taken = UInt(ssParams.fetchWidth.W)
    })) else None
    val hasCfi = Output(Bool())
    val cfiSlot = Output(UInt(log2Ceil(ssParams.fetchWidth).W))
    val cfiTarget = Output(UInt(ssParams.vaddrBitsExtended.W))
    val cfiType = Output(UInt(CFI_SZ.W))
    val hasJal = Output(Bool())
    val jalSlot = Output(UInt(log2Ceil(ssParams.fetchWidth).W))
    val jalTarget = Output(UInt(ssParams.vaddrBitsExtended.W))
    val missingPrediction = Output(Bool())
    val wrongTarget = Output(Bool())
    val falsePrediction = Output(Bool())
    val correctedMask = Output(UInt(ssParams.fetchWidth.W))
    val correctedTaken = Output(Vec(ssParams.fetchWidth, Bool()))
    val correctedTarget = Output(Vec(ssParams.fetchWidth, UInt(ssParams.vaddrBitsExtended.W)))
  })

  val actualCfiCandidates = VecInit((0 until ssParams.fetchWidth).map { i =>
    val earlierStop = (0 until i).map(j =>
      io.validMask(j) && (io.exceptions(j) || io.predTaken(j))
    ).foldLeft(false.B)(_ || _)
    val conditionalTaken = if (enableConditional) {
      io.branches(i).cfi_type === CFI_BR &&
        (io.predTaken(i) || (io.rawPrediction.get.valid(i) && io.rawPrediction.get.taken(i)))
    } else false.B
    io.validMask(i) && !io.exceptions(i) && !earlierStop &&
      (io.branches(i).cfi_type === CFI_JAL || conditionalTaken)
  })
  val falseHitCandidates = VecInit((0 until ssParams.fetchWidth).map { i =>
    io.validMask(i) && !io.exceptions(i) && io.predTaken(i) &&
      io.branches(i).cfi_type === CFI_X
  })
  val candidates = VecInit((0 until ssParams.fetchWidth).map(i =>
    actualCfiCandidates(i) || falseHitCandidates(i)
  ))
  io.hasCfi := candidates.asUInt.orR
  io.cfiSlot := PriorityEncoder(candidates)
  val selectedFalseHit = io.hasCfi && falseHitCandidates(io.cfiSlot)
  io.falsePrediction := selectedFalseHit
  io.cfiType := Mux(io.hasCfi && !selectedFalseHit, io.branches(io.cfiSlot).cfi_type, CFI_X)
  val sequentialTarget = io.pc(io.cfiSlot) + Mux(io.isRVC(io.cfiSlot), 2.U, 4.U)
  io.cfiTarget := Mux(io.hasCfi,
    Mux(selectedFalseHit, sequentialTarget, io.branches(io.cfiSlot).target), 0.U)
  io.hasJal := io.hasCfi && io.cfiType === CFI_JAL
  io.jalSlot := io.cfiSlot
  io.jalTarget := Mux(io.hasJal, io.cfiTarget, 0.U)
  io.missingPrediction := io.hasCfi && !selectedFalseHit && !io.predTaken(io.cfiSlot)
  io.wrongTarget := io.hasCfi && !selectedFalseHit && io.predTaken(io.cfiSlot) &&
    io.predTarget(io.cfiSlot) =/= io.cfiTarget
  val correctedMask = VecInit((0 until ssParams.fetchWidth).map(i =>
    io.validMask(i) && (!io.hasCfi || i.U <= io.cfiSlot)
  ))
  io.correctedMask := correctedMask.asUInt
  for (i <- 0 until ssParams.fetchWidth) {
    val selected = io.hasCfi && io.cfiSlot === i.U
    io.correctedTaken(i) := correctedMask(i) &&
      Mux(selected, !selectedFalseHit, io.predTaken(i))
    io.correctedTarget(i) := Mux(selected, io.cfiTarget, io.predTarget(i))
  }
}
