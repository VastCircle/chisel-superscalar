package superscalar.frontend

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._

/**
 * Assemble fixed-width 16-bit fetch parcels into sparse logical instruction
 * slots. Slot indices deliberately remain parcel offsets within an FTQ entry.
 */
class RVCPreDecodeResp(implicit p: Parameters) extends SSBundle {
  val pc = Vec(ssParams.fetchWidth, UInt(ssParams.vaddrBitsExtended.W))
  val rawInst = Vec(ssParams.fetchWidth, UInt(32.W))
  val instMask = Vec(ssParams.fetchWidth, Bool())
  val isRVC = Vec(ssParams.fetchWidth, Bool())
  val trailingRVI = Bool()
}

class RVCPreDecode(implicit p: Parameters) extends SSModule {
  val io = IO(new Bundle {
    val basePC = Input(UInt(ssParams.vaddrBitsExtended.W))
    val fetchMask = Input(UInt(ssParams.fetchWidth.W))
    val cfiIdx = Input(Valid(UInt(log2Ceil(ssParams.fetchWidth).W)))
    val parcels = Input(Vec(ssParams.fetchWidth, UInt(16.W)))
    // A prior fetch packet ended with the low half of an RVI instruction.
    // Slot zero completes that older instruction; the current packet starts
    // decoding at parcel one.
    val hasPrevHalf = Input(Bool())
    val prevHalf = Input(UInt(16.W))
    val prevPC = Input(UInt(ssParams.vaddrBitsExtended.W))
    val out = Output(new RVCPreDecodeResp)
  })

  val rawInst = VecInit.tabulate(ssParams.fetchWidth) { i =>
    if (i == ssParams.fetchWidth - 1) {
      Cat(0.U(16.W), io.parcels(i))
    } else {
      Cat(io.parcels(i + 1), io.parcels(i))
    }
  }
  // `fetchMask` is indexed by physical halfword position in the aligned
  // ICache row. A redirect may enter at any position in that row. When slot
  // zero completes a saved half, its parcel cannot also start the new entry.
  val currentFetchMask = Mux(
    io.hasPrevHalf,
    io.fetchMask & ~1.U(ssParams.fetchWidth.W),
    io.fetchMask
  )
  val firstCurrentParcel = PriorityEncoder(currentFetchMask)

  val isRVC = VecInit.tabulate(ssParams.fetchWidth) { i =>
    if (i == 0) Mux(io.hasPrevHalf, false.B, rawInst(i)(1, 0) =/= 3.U)
    else rawInst(i)(1, 0) =/= 3.U
  }
  val currentCfiValid = io.cfiIdx.valid && currentFetchMask(io.cfiIdx.bits)

  for (i <- 0 until ssParams.fetchWidth) {
    val startsCurrentPacket = currentFetchMask(i) && firstCurrentParcel === i.U
    val followsRVC = if (i == 0) {
      false.B
    } else if (i == 1) {
      !io.hasPrevHalf && io.out.instMask(i - 1) && isRVC(i - 1)
    } else {
      io.out.instMask(i - 1) && isRVC(i - 1)
    }
    val followsRVI = if (i < 2) {
      false.B
    } else if (i == 2) {
      !io.hasPrevHalf && io.out.instMask(i - 2) && !isRVC(i - 2)
    } else {
      io.out.instMask(i - 2) && !isRVC(i - 2)
    }
    val afterPredictedCfi = currentCfiValid && io.cfiIdx.bits < i.U

    io.out.pc(i) := (if (i == 0) Mux(io.hasPrevHalf, io.prevPC, io.basePC) else io.basePC + (i * 2).U)
    io.out.rawInst(i) := (if (i == 0) Mux(io.hasPrevHalf, Cat(io.parcels(0), io.prevHalf), rawInst(i)) else rawInst(i))
    io.out.isRVC(i) := isRVC(i)
    io.out.instMask(i) := (if (i == 0) {
      Mux(io.hasPrevHalf, true.B,
        currentFetchMask(i) && (startsCurrentPacket || followsRVC || followsRVI) && !afterPredictedCfi)
    } else {
      currentFetchMask(i) && (startsCurrentPacket || followsRVC || followsRVI) && !afterPredictedCfi
    })
  }

  val last = ssParams.fetchWidth - 1
  io.out.trailingRVI := io.out.instMask(last) && !io.out.isRVC(last)
}
