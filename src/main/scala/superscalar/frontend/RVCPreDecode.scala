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
  val raw_inst = Vec(ssParams.fetchWidth, UInt(32.W))
  val inst_mask = Vec(ssParams.fetchWidth, Bool())
  val is_rvc = Vec(ssParams.fetchWidth, Bool())
  val trailing_rvi = Bool()
}

class RVCPreDecode(implicit p: Parameters) extends SSModule {
  val io = IO(new Bundle {
    val base_pc = Input(UInt(ssParams.vaddrBitsExtended.W))
    val fetch_mask = Input(UInt(ssParams.fetchWidth.W))
    val cfi_idx = Input(Valid(UInt(log2Ceil(ssParams.fetchWidth).W)))
    val parcels = Input(Vec(ssParams.fetchWidth, UInt(16.W)))
    // A prior fetch packet ended with the low half of an RVI instruction.
    // Slot zero completes that older instruction; the current packet starts
    // decoding at parcel one.
    val has_prev_half = Input(Bool())
    val prev_half = Input(UInt(16.W))
    val prev_pc = Input(UInt(ssParams.vaddrBitsExtended.W))
    val out = Output(new RVCPreDecodeResp)
  })

  val raw_inst = VecInit.tabulate(ssParams.fetchWidth) { i =>
    if (i == ssParams.fetchWidth - 1) {
      Cat(0.U(16.W), io.parcels(i))
    } else {
      Cat(io.parcels(i + 1), io.parcels(i))
    }
  }
  // `fetchMask` is indexed by physical halfword position in the aligned
  // ICache row. A redirect may enter at any position in that row. When slot
  // zero completes a saved half, its parcel cannot also start the new entry.
  val current_fetch_mask = Mux(
    io.has_prev_half,
    io.fetch_mask & ~1.U(ssParams.fetchWidth.W),
    io.fetch_mask
  )
  val first_current_parcel = PriorityEncoder(current_fetch_mask)

  val is_rvc = VecInit.tabulate(ssParams.fetchWidth) { i =>
    if (i == 0) Mux(io.has_prev_half, false.B, raw_inst(i)(1, 0) =/= 3.U)
    else raw_inst(i)(1, 0) =/= 3.U
  }
  val current_cfi_valid = io.cfi_idx.valid && current_fetch_mask(io.cfi_idx.bits)

  for (i <- 0 until ssParams.fetchWidth) {
    val starts_current_packet = current_fetch_mask(i) && first_current_parcel === i.U
    val follows_rvc = if (i == 0) {
      false.B
    } else if (i == 1) {
      !io.has_prev_half && io.out.inst_mask(i - 1) && is_rvc(i - 1)
    } else {
      io.out.inst_mask(i - 1) && is_rvc(i - 1)
    }
    val follows_rvi = if (i < 2) {
      false.B
    } else if (i == 2) {
      !io.has_prev_half && io.out.inst_mask(i - 2) && !is_rvc(i - 2)
    } else {
      io.out.inst_mask(i - 2) && !is_rvc(i - 2)
    }
    val after_predicted_cfi = current_cfi_valid && io.cfi_idx.bits < i.U

    io.out.pc(i) := (if (i == 0) Mux(io.has_prev_half, io.prev_pc, io.base_pc) else io.base_pc + (i * 2).U)
    io.out.raw_inst(i) := (if (i == 0) Mux(io.has_prev_half, Cat(io.parcels(0), io.prev_half), raw_inst(i)) else raw_inst(i))
    io.out.is_rvc(i) := is_rvc(i)
    io.out.inst_mask(i) := (if (i == 0) {
      Mux(io.has_prev_half, true.B,
        current_fetch_mask(i) && (starts_current_packet || follows_rvc || follows_rvi) && !after_predicted_cfi)
    } else {
      current_fetch_mask(i) && (starts_current_packet || follows_rvc || follows_rvi) && !after_predicted_cfi
    })
  }

  val last = ssParams.fetchWidth - 1
  io.out.trailing_rvi := io.out.inst_mask(last) && !io.out.is_rvc(last)
}
