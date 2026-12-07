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
    val isRVC = Bool()
    val rvcKnown = Bool()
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
  val s0BlockPc = io.bpuReq.s0_vpc &
    (~((ssParams.fetchBytes - 1).U(ssParams.vaddrBitsExtended.W)))
  val s1Pc = RegEnable(s0BlockPc, 0.U(ssParams.vaddrBitsExtended.W), s0RequestValid)
  val s1Valid = RegInit(false.B)
  when (io.flush) {
    s1Valid := false.B
  }.elsewhen (s0RequestValid) {
    s1Valid := true.B
  }.elsewhen (io.stageFire(1)) {
    s1Valid := false.B
  }

  val s1HitVec = VecInit(table.map(entry => s1Valid && entry.valid && entry.tag === s1Tag))
  val liveHit = s1HitVec.reduce(_ || _)
  val liveEntry = Mux1H(s1HitVec, table)
  // A training write can modify the register table while FTQ holds this
  // request. Freeze the selected response, not just its PC and valid bit.
  val heldValid = RegInit(false.B)
  val heldHit = RegInit(false.B)
  val heldEntry = RegInit(0.U.asTypeOf(new Entry))
  when (io.flush || io.stageFire(1)) {
    heldValid := false.B
  }.elsewhen (s1Valid && !heldValid) {
    heldEntry := liveEntry
    heldHit := liveHit
    heldValid := true.B
  }
  val s1Hit = s1Valid && Mux(heldValid, heldHit, liveHit)
  val s1HitEntry = Mux(heldValid, heldEntry, liveEntry)

  for (bank <- 0 until bankWidth) {
    val cfiHit = s1Hit && s1HitEntry.banks(bank).isCfi
    val branchHit = cfiHit && s1HitEntry.banks(bank).isBranch
    io.bpuResp(bank) := 0.U.asTypeOf(new BranchPrediction)
    io.bpuResp(bank).stage := 1.U
    when (s1Hit) {
      io.bpuResp(bank).isRVC := s1HitEntry.banks(bank).isRVC
      io.bpuResp(bank).rvcKnown := s1HitEntry.banks(bank).rvcKnown
    }
    when (cfiHit) {
      io.bpuResp(bank).valid := true.B
      io.bpuResp(bank).taken := Mux(branchHit, s1HitEntry.banks(bank).counter(1), true.B)
      io.bpuResp(bank).is_br := branchHit
      io.bpuResp(bank).is_jal := !branchHit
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
    val invalidateBank = delayedUpdate.bits.invalidate && isSelectedCfi
    val isBranch = delayedUpdate.bits.br_mask(bank)
    val isJal = isSelectedCfi &&
      (delayedUpdate.bits.cfi_is_jal || delayedUpdate.bits.cfi_is_jalr)
    val isMentioned = isBranch || isJal
    val lengthMentioned = delayedUpdate.bits.rvcKnownMask(bank)
    val wasTaken = isSelectedCfi && (
      (delayedUpdate.bits.cfi_is_br && delayedUpdate.bits.cfi_taken) ||
      isJal
    )
    val oldBank = updateBase.banks(bank)
    val oldCounter = oldBank.counter
    val knownBranch = updateHit && oldBank.isCfi && oldBank.isBranch && isBranch
    val newCounter = Mux(knownBranch, ctrUpdate(oldCounter, wasTaken),
      Mux(wasTaken, 3.U, 0.U))

    val updatedBank = Wire(new BankEntry)
    updatedBank := oldBank
    when (invalidateBank) {
      updatedBank.isCfi := false.B
      updatedBank.isBranch := false.B
      updatedBank.counter := 0.U
      updatedBank.offset := 0.S
    }.elsewhen (isMentioned || lengthMentioned) {
      when (isMentioned) {
        updatedBank.isCfi := true.B
        updatedBank.isBranch := isBranch
        updatedBank.counter := newCounter
        updatedBank.offset := Mux(
          isSelectedCfi && delayedUpdate.bits.cfi_taken && delayedUpdate.bits.is_commit_update,
          updateOffset,
          oldBank.offset
        )
      }
      when (lengthMentioned) {
        updatedBank.isRVC := delayedUpdate.bits.rvcMask(bank)
        updatedBank.rvcKnown := true.B
      }
    }.elsewhen (!updateHit) {
      // A new tag starts with an empty row. An existing tag keeps every
      // unmentioned CFI because FTQ sends a per-commit mask.
      updatedBank := 0.U.asTypeOf(new BankEntry)
    }
    updatedEntry.banks(bank) := updatedBank
  }

  when (delayedUpdate.valid && (delayedUpdate.bits.is_commit_update ||
    (delayedUpdate.bits.invalidate && updateHit))) {
    table(updateWay) := updatedEntry
    when (!updateHit && delayedUpdate.bits.is_commit_update) {
      replacementWay := replacementWay + 1.U
    }
  }
}

object uBTB {
  def apply()(implicit p: Parameters): uBTB = new uBTB(uBTBParams())
}
