package superscalar.frontend.BPU

import chisel3._
import chisel3.util._
import superscalar._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.frontend.BPU.{BranchPredictionUpdate, BranchPrediction}

case class uBTBParams(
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
class uBTB(params: uBTBParams)(implicit p: Parameters) extends SSModule {
  val io = IO(new Bundle {
    val bpuReq = new Bundle {
      val s0_valid = Input(Bool())
      val s0_vpc = Input(UInt(ssParams.vaddrBitsExtended.W))
    }
    val update = Flipped(Valid(new BranchPredictionUpdate))
    val bpuResp = Vec(ssParams.bankWidth, new BranchPrediction)
    val meta = UInt(ssParams.bpuMaxMetaLength.W)
    val doing_reset = Output(Bool())
    val portReady = Output(Bool())
    val stageFire = Input(Vec(2, Bool()))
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
    val isCfi = Bool()
    val isBranch = Bool()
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
  private val replacementWay = RegInit(0.U(log2Ceil(nWays).W))

  val s0FetchTag = io.bpuReq.s0_vpc >> fetchBlockShift
  val s0RequestValid = io.bpuReq.s0_valid && io.stageFire(0)

  // Request state is captured at S0; the parallel tag compare and payload
  // selection happen in S1. There is no memory read in this path.
  val s1Tag = RegEnable(s0FetchTag, 0.U(tagSz.W), s0RequestValid)
  val s1Pc = RegEnable(io.bpuReq.s0_vpc, 0.U(ssParams.vaddrBitsExtended.W), s0RequestValid)
  val s1Valid = RegInit(false.B)
  when (io.flush) {
    s1Valid := false.B
  }.elsewhen (s0RequestValid) {
    s1Valid := true.B
  }.elsewhen (io.stageFire(1)) {
    s1Valid := false.B
  }

  val s1HitVec = VecInit(table.map(entry => s1Valid && entry.valid && entry.tag === s1Tag))
  val s1Hit = s1HitVec.reduce(_ || _)
  val s1HitEntry = Mux1H(s1HitVec, table)

  for (bank <- 0 until bankWidth) {
    val branchHit = s1Hit && s1HitEntry.banks(bank).isCfi && s1HitEntry.banks(bank).isBranch
    io.bpuResp(bank) := 0.U.asTypeOf(new BranchPrediction)
    io.bpuResp(bank).stage := 1.U
    when (branchHit) {
      io.bpuResp(bank).valid := true.B
      io.bpuResp(bank).taken := s1HitEntry.banks(bank).counter(1)
      io.bpuResp(bank).is_br := true.B
      io.bpuResp(bank).predicted_pc :=
        (s1Pc.asSInt + (bank << 1).S + s1HitEntry.banks(bank).offset).asUInt
    }
  }

  val predictionCounters = Wire(Vec(bankWidth, UInt(2.W)))
  for (bank <- 0 until bankWidth) {
    predictionCounters(bank) := Mux(s1Hit, s1HitEntry.banks(bank).counter, 0.U)
  }
  io.meta := predictionCounters.asUInt
  io.doing_reset := false.B
  io.portReady := true.B

  // Training is delayed one cycle to match the existing predictor update
  // contract. A tag hit updates in place; a new tag takes the round-robin
  // way, like BOOM's FA micro-BTB replacement path.
  val delayedUpdate = RegNext(
    io.update,
    0.U.asTypeOf(Valid(new BranchPredictionUpdate))
  )
  val updateFetchTag = delayedUpdate.bits.pc >> fetchBlockShift
  val updateHitVec = VecInit(table.map(entry =>
    entry.valid && entry.tag === updateFetchTag
  ))
  val updateHit = updateHitVec.reduce(_ || _)
  val updateWay = Mux(updateHit, PriorityEncoder(updateHitVec), replacementWay)
  val updateBase = Mux(updateHit, table(updateWay), 0.U.asTypeOf(new Entry))
  val updatedEntry = Wire(new Entry)
  updatedEntry := updateBase
  updatedEntry.valid := true.B
  updatedEntry.tag := updateFetchTag

  val updateOffset = (delayedUpdate.bits.target.asSInt -
    (delayedUpdate.bits.pc + (delayedUpdate.bits.cfi_idx.bits << 1)).asSInt)
  for (bank <- 0 until bankWidth) {
    val isSelectedCfi = delayedUpdate.bits.cfi_idx.valid &&
      delayedUpdate.bits.cfi_idx.bits === bank.U
    val isBranch = delayedUpdate.bits.br_mask(bank)
    val isCfi = isBranch || (isSelectedCfi &&
      (delayedUpdate.bits.cfi_is_jal || delayedUpdate.bits.cfi_is_jalr))
    val wasTaken = isSelectedCfi && (
      (delayedUpdate.bits.cfi_is_br && delayedUpdate.bits.cfi_taken) ||
      delayedUpdate.bits.cfi_is_jal || delayedUpdate.bits.cfi_is_jalr
    )
    val oldCounter = Mux(updateHit, updateBase.banks(bank).counter, 0.U)
    val newCounter = Mux(updateHit, ctrUpdate(oldCounter, wasTaken),
      Mux(wasTaken, 3.U, 0.U))

    // A committed update describes the complete fetch block. Clearing an
    // unmentioned bank prevents a displaced CFI from surviving under the new
    // tag, while preserving all fields when no update is being written.
    updatedEntry.banks(bank).isCfi := isCfi
    updatedEntry.banks(bank).isBranch := isBranch
    updatedEntry.banks(bank).counter := newCounter
    updatedEntry.banks(bank).offset := Mux(
      isSelectedCfi && delayedUpdate.bits.cfi_taken && delayedUpdate.bits.is_commit_update,
      updateOffset,
      Mux(updateHit, updateBase.banks(bank).offset, 0.S(offsetSz.W))
    )
  }

  when (delayedUpdate.valid && delayedUpdate.bits.is_commit_update) {
    table(updateWay) := updatedEntry
    when (!updateHit) {
      replacementWay := replacementWay + 1.U
    }
  }
}

object uBTB {
  def apply()(implicit p: Parameters): uBTB = new uBTB(uBTBParams())
}
