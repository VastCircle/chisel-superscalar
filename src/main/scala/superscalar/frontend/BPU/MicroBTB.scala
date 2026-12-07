package superscalar.frontend.BPU

import chisel3._
import chisel3.util._
import superscalar._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.frontend.BPU.{BranchPredictionUpdate, BranchPrediction}

case class MicroBTBParams(
  nWays: Int = 16,
  offsetSz: Int = 40
)

/**
  * Small fully-associative register micro-BTB.
  *
  * The table is deliberately separate from the SRAM-capable L1BTB. A
  * parallel tag match over a small number of entries keeps the first
  * prediction stage free of an SRAM Q-to-next-PC path; L1BTB remains the
  * capacity/accuracy predictor in S2.
  */
class MicroBTB(params: MicroBTBParams)(implicit p: Parameters) extends SSModule {
  val io = IO(new Bundle {
    val bpu_req = new Bundle {
      val s0_valid = Input(Bool())
      val s0_vpc = Input(UInt(ssParams.vaddrBitsExtended.W))
    }
    val update = Flipped(Valid(new BranchPredictionUpdate))
    val bpu_resp = Vec(ssParams.bankWidth, new BranchPrediction)
    val meta = UInt(ssParams.bpuMaxMetaLength.W)
    val doing_reset = Output(Bool())
    val port_ready = Output(Bool())
    val stage_fire = Input(Vec(2, Bool()))
    val flush = Input(Bool())
  })

  private val bankWidth = ssParams.bankWidth
  private val nWays = params.nWays
  private val offsetSz = params.offsetSz
  private val fetchBlockShift = log2Ceil(ssParams.fetchWidth) + 1
  private val tagSz = ssParams.vaddrBitsExtended - fetchBlockShift

  require(nWays > 1 && isPow2(nWays), "uBTB way count must be a power of two")
  require(tagSz > 0, "uBTB tag must retain at least one address bit")

  class BankEntry extends Bundle {
    val is_cfi = Bool()
    val is_branch = Bool()
    val is_rvc = Bool()
    val rvc_known = Bool()
    val counter = UInt(2.W)
    val offset = SInt(offsetSz.W)
  }

  class Entry extends Bundle {
    val valid = Bool()
    val tag = UInt(tagSz.W)
    val banks = Vec(bankWidth, new BankEntry)
  }

  def ctrUpdate(value: UInt, taken: Bool): UInt = {
    Mux(value === 3.U && taken, 3.U,
      Mux(value === 0.U && !taken, 0.U,
        Mux(taken, value + 1.U, value - 1.U)))
  }

  // BOOM's FA uBTB uses a small register array and a replacement way. The
  // explicit valid bits avoid reset/X aliases with address zero.
  private val table = RegInit(VecInit(Seq.fill(nWays)(0.U.asTypeOf(new Entry))))
  private val replacement_way = RegInit(0.U(log2Ceil(nWays).W))

  val s0_fetch_tag = io.bpu_req.s0_vpc >> fetchBlockShift
  val s0_request_valid = io.bpu_req.s0_valid && io.stage_fire(0)

  // Request state is captured at S0; the parallel tag compare and payload
  // selection happen in S1. There is no memory read in this path.
  val s1_tag = RegEnable(s0_fetch_tag, 0.U(tagSz.W), s0_request_valid)
  val s0_block_pc = io.bpu_req.s0_vpc &
    (~((ssParams.fetchBytes - 1).U(ssParams.vaddrBitsExtended.W)))
  val s1_pc = RegEnable(s0_block_pc, 0.U(ssParams.vaddrBitsExtended.W), s0_request_valid)
  val s1_valid = RegInit(false.B)
  when (io.flush) {
    s1_valid := false.B
  }.elsewhen (s0_request_valid) {
    s1_valid := true.B
  }.elsewhen (io.stage_fire(1)) {
    s1_valid := false.B
  }

  val s1_hit_vec = VecInit(table.map(entry => s1_valid && entry.valid && entry.tag === s1_tag))
  val live_hit = s1_hit_vec.reduce(_ || _)
  val live_entry = Mux1H(s1_hit_vec, table)
  // A training write can modify the register table while FTQ holds this
  // request. Freeze the selected response, not just its PC and valid bit.
  val held_valid = RegInit(false.B)
  val held_hit = RegInit(false.B)
  val held_entry = RegInit(0.U.asTypeOf(new Entry))
  when (io.flush || io.stage_fire(1)) {
    held_valid := false.B
  }.elsewhen (s1_valid && !held_valid) {
    held_entry := live_entry
    held_hit := live_hit
    held_valid := true.B
  }
  val s1_hit = s1_valid && Mux(held_valid, held_hit, live_hit)
  val s1_hit_entry = Mux(held_valid, held_entry, live_entry)

  for (bank <- 0 until bankWidth) {
    val cfi_hit = s1_hit && s1_hit_entry.banks(bank).is_cfi
    val branch_hit = cfi_hit && s1_hit_entry.banks(bank).is_branch
    io.bpu_resp(bank) := 0.U.asTypeOf(new BranchPrediction)
    io.bpu_resp(bank).stage := 1.U
    when (s1_hit) {
      io.bpu_resp(bank).is_rvc := s1_hit_entry.banks(bank).is_rvc
      io.bpu_resp(bank).rvc_known := s1_hit_entry.banks(bank).rvc_known
    }
    when (cfi_hit) {
      io.bpu_resp(bank).valid := true.B
      io.bpu_resp(bank).taken := Mux(branch_hit, s1_hit_entry.banks(bank).counter(1), true.B)
      io.bpu_resp(bank).is_br := branch_hit
      io.bpu_resp(bank).is_jal := !branch_hit
      io.bpu_resp(bank).predicted_pc :=
        (s1_pc.asSInt + (bank << 1).S + s1_hit_entry.banks(bank).offset).asUInt
    }
  }

  val prediction_counters = Wire(Vec(bankWidth, UInt(2.W)))
  for (bank <- 0 until bankWidth) {
    prediction_counters(bank) := Mux(s1_hit, s1_hit_entry.banks(bank).counter, 0.U)
  }
  io.meta := prediction_counters.asUInt
  io.doing_reset := false.B
  io.port_ready := true.B

  // Training is delayed one cycle to match the existing predictor update
  // contract. A tag hit updates in place; a new tag takes the round-robin
  // way, like BOOM's FA micro-BTB replacement path.
  val delayed_update = RegNext(
    io.update,
    0.U.asTypeOf(Valid(new BranchPredictionUpdate))
  )
  val update_fetch_tag = delayed_update.bits.pc >> fetchBlockShift
  val update_hit_vec = VecInit(table.map(entry =>
    entry.valid && entry.tag === update_fetch_tag
  ))
  val update_hit = update_hit_vec.reduce(_ || _)
  val update_way = Mux(update_hit, PriorityEncoder(update_hit_vec), replacement_way)
  val update_base = Mux(update_hit, table(update_way), 0.U.asTypeOf(new Entry))
  val updated_entry = Wire(new Entry)
  updated_entry := update_base
  updated_entry.valid := true.B
  updated_entry.tag := update_fetch_tag

  val update_offset = (delayed_update.bits.target.asSInt -
    (delayed_update.bits.pc + (delayed_update.bits.cfi_idx.bits << 1)).asSInt)
  for (bank <- 0 until bankWidth) {
    val is_selected_cfi = delayed_update.bits.cfi_idx.valid &&
      delayed_update.bits.cfi_idx.bits === bank.U
    val invalidate_bank = delayed_update.bits.invalidate && is_selected_cfi
    val is_branch = delayed_update.bits.br_mask(bank)
    val is_jal = is_selected_cfi &&
      (delayed_update.bits.cfi_is_jal || delayed_update.bits.cfi_is_jalr)
    val is_mentioned = is_branch || is_jal
    val length_mentioned = delayed_update.bits.rvc_known_mask(bank)
    val was_taken = is_selected_cfi && (
      (delayed_update.bits.cfi_is_br && delayed_update.bits.cfi_taken) ||
      is_jal
    )
    val old_bank = update_base.banks(bank)
    val old_counter = old_bank.counter
    val known_branch = update_hit && old_bank.is_cfi && old_bank.is_branch && is_branch
    val new_counter = Mux(known_branch, ctrUpdate(old_counter, was_taken),
      Mux(was_taken, 3.U, 0.U))

    val updated_bank = Wire(new BankEntry)
    updated_bank := old_bank
    when (invalidate_bank) {
      updated_bank.is_cfi := false.B
      updated_bank.is_branch := false.B
      updated_bank.counter := 0.U
      updated_bank.offset := 0.S
    }.elsewhen (is_mentioned || length_mentioned) {
      when (is_mentioned) {
        updated_bank.is_cfi := true.B
        updated_bank.is_branch := is_branch
        updated_bank.counter := new_counter
        updated_bank.offset := Mux(
          is_selected_cfi && delayed_update.bits.cfi_taken && delayed_update.bits.is_commit_update,
          update_offset,
          old_bank.offset
        )
      }
      when (length_mentioned) {
        updated_bank.is_rvc := delayed_update.bits.rvc_mask(bank)
        updated_bank.rvc_known := true.B
      }
    }.elsewhen (!update_hit) {
      // A new tag starts with an empty row. An existing tag keeps every
      // unmentioned CFI because FTQ sends a per-commit mask.
      updated_bank := 0.U.asTypeOf(new BankEntry)
    }
    updated_entry.banks(bank) := updated_bank
  }

  when (delayed_update.valid && (delayed_update.bits.is_commit_update ||
    (delayed_update.bits.invalidate && update_hit))) {
    table(update_way) := updated_entry
    when (!update_hit && delayed_update.bits.is_commit_update) {
      replacement_way := replacement_way + 1.U
    }
  }
}

object MicroBTB {
  def apply()(implicit p: Parameters): MicroBTB = new MicroBTB(MicroBTBParams())
}
