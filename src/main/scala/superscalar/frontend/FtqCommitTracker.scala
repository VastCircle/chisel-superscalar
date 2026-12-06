package superscalar.frontend

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import utility._

class FtqCompletionWriteback(implicit p: Parameters) extends SSBundle {
  val ftqPtr = new FtqPtr
  val instructionMask = UInt(ssParams.bankWidth.W)
  val branchMask = UInt(ssParams.bankWidth.W)
  val takenMask = UInt(ssParams.bankWidth.W)
}

class FtqCompletionRedirect(implicit p: Parameters) extends SSBundle {
  val ftqPtr = new FtqPtr
  val offset = UInt(log2Ceil(ssParams.bankWidth).W)
  val flushItself = Bool()
  val cfiType = UInt(CFI_SZ.W)
  val taken = Bool()
}

class FtqCommitEvent(implicit p: Parameters) extends SSBundle {
  val ftqPtr = new FtqPtr
  val pc = UInt(ssParams.vaddrBitsExtended.W)
  val isWalk = Bool()
  val isCfi = Bool()
  val resolved = Bool()
  val cfiType = UInt(CFI_SZ.W)
  val taken = Bool()
  val target = UInt(ssParams.vaddrBitsExtended.W)
}

class FtqTrainingRecord(implicit p: Parameters) extends SSBundle {
  val ftqPtr = new FtqPtr
  val pc = UInt(ssParams.vaddrBitsExtended.W)
  val cfi_idx = UInt(log2Ceil(ssParams.bankWidth).W)
  val cfi_type = UInt(CFI_SZ.W)
  val actual_taken = Bool()
  val actual_target = UInt(ssParams.vaddrBitsExtended.W)
}

/** Per-instruction completion and retained CFI records for one FTQ generation.
  * Unknown parcels prevent retirement before IFU writeback. A split instruction
  * reserves its original last parcel; its second packet cannot complete the
  * older prefix. Training uses the existing scalar write port, without drops.
  */
class FtqCommitTracker(implicit p: Parameters) extends SSModule with HasCircularQueuePtrHelper {
  val io = IO(new Bundle {
    val allocate = Input(Valid(new FtqPtr))
    val allocationHistory = Input(UInt(ssParams.bpuGHRWidth.W))
    val predictionHistory = Input(Valid(new Bundle {
      val ftqPtr = new FtqPtr
      val history = UInt(ssParams.bpuGHRWidth.W)
    }))
    val writebacks = Input(Vec(2, Valid(new FtqCompletionWriteback)))
    val trailingHalf = Input(Valid(new FtqPtr))
    val redirect = Input(Valid(new FtqCompletionRedirect))
    val flushYounger = Input(Valid(new FtqPtr))
    val flushYoungerSlots = Input(Valid(new FtqPtr))
    val commits = Input(Vec(ssParams.commitWidth, Valid(new FtqCommitEvent)))
    val head = Input(new FtqPtr)
    val trainIssue = Input(Bool())
    val retire = Input(Valid(new FtqPtr))
    val headComplete = Output(Bool())
    // Passive attribution of an incomplete head. Unknown has priority when
    // both unknown and waiting parcels are present.
    val headHasUnknown = Output(Bool())
    val headHasWaiting = Output(Bool())
    val training = Output(Valid(new FtqTrainingRecord))
    val redirectHistory = Output(Valid(UInt(ssParams.bpuGHRWidth.W)))
    val done = Output(Vec(ssParams.ftqSize, Vec(ssParams.bankWidth, Bool())))
  })

  val unknown :: empty :: waiting :: committed :: flushed :: Nil = Enum(5)
  val states = RegInit(VecInit(Seq.fill(ssParams.ftqSize)(
    VecInit(Seq.fill(ssParams.bankWidth)(unknown)))))
  val ownerValid = RegInit(VecInit(Seq.fill(ssParams.ftqSize)(false.B)))
  val ownerFlag = RegInit(VecInit(Seq.fill(ssParams.ftqSize)(false.B)))
  val orphanValid = RegInit(VecInit(Seq.fill(ssParams.ftqSize)(false.B)))
  val orphanFlag = RegInit(VecInit(Seq.fill(ssParams.ftqSize)(false.B)))
  val cfiCommitted = RegInit(VecInit(Seq.fill(ssParams.ftqSize)(
    VecInit(Seq.fill(ssParams.bankWidth)(false.B)))))
  val cfiTrained = RegInit(VecInit(Seq.fill(ssParams.ftqSize)(
    VecInit(Seq.fill(ssParams.bankWidth)(false.B)))))
  val records = Reg(Vec(ssParams.ftqSize, Vec(ssParams.bankWidth, new FtqTrainingRecord)))
  val checkpoints = Reg(Vec(ssParams.ftqSize, UInt(ssParams.bpuGHRWidth.W)))
  val branchMasks = RegInit(VecInit(Seq.fill(ssParams.ftqSize)(0.U(ssParams.bankWidth.W))))
  val takenMasks = RegInit(VecInit(Seq.fill(ssParams.ftqSize)(0.U(ssParams.bankWidth.W))))
  val actualMasks = RegInit(VecInit(Seq.fill(ssParams.ftqSize)(0.U(ssParams.bankWidth.W))))
  val actualTakens = RegInit(VecInit(Seq.fill(ssParams.ftqSize)(0.U(ssParams.bankWidth.W))))

  // The combinational next masks also bypass the current IFU writeback and
  // ROB commits into recovery. IFU correction accompanies that writeback.
  val recoveryBranches = Wire(Vec(ssParams.ftqSize, UInt(ssParams.bankWidth.W)))
  val recoveryTakens = Wire(Vec(ssParams.ftqSize, UInt(ssParams.bankWidth.W)))

  for (entry <- 0 until ssParams.ftqSize) {
    val owner = FtqPtr(ownerFlag(entry), entry.U)
    val wbMatches = io.writebacks.map(w => w.valid && w.bits.ftqPtr === owner && ownerValid(entry))
    val wbMask = io.writebacks.zip(wbMatches).map { case (w, hit) =>
      Mux(hit, w.bits.instructionMask, 0.U(ssParams.bankWidth.W))
    }.reduce(_ | _)
    val hasWriteback = wbMatches.reduce(_ || _)
    val trailing = io.trailingHalf.valid && io.trailingHalf.bits === owner && ownerValid(entry)
    val wbBranches = io.writebacks.zip(wbMatches).map { case (w, hit) =>
      Mux(hit, w.bits.branchMask & w.bits.instructionMask, 0.U(ssParams.bankWidth.W))
    }.reduce(_ | _)
    val wbTakens = io.writebacks.zip(wbMatches).map { case (w, hit) =>
      Mux(hit, w.bits.takenMask & w.bits.instructionMask, 0.U(ssParams.bankWidth.W))
    }.reduce(_ | _)
    val committedBranches = VecInit((0 until ssParams.bankWidth).map { slot =>
      io.commits.map(c => c.valid && !c.bits.isWalk && c.bits.ftqPtr === owner &&
        c.bits.pc(log2Ceil(ssParams.bankWidth), 1) === slot.U &&
        c.bits.isCfi && c.bits.resolved && c.bits.cfiType === CFI_BR).reduce(_ || _)
    }).asUInt
    val committedTakens = VecInit((0 until ssParams.bankWidth).map { slot =>
      io.commits.map(c => c.valid && !c.bits.isWalk && c.bits.ftqPtr === owner &&
        c.bits.pc(log2Ceil(ssParams.bankWidth), 1) === slot.U &&
        c.bits.isCfi && c.bits.resolved && c.bits.cfiType === CFI_BR && c.bits.taken).reduce(_ || _)
    }).asUInt
    val decodedBranches = (branchMasks(entry) & ~wbMask) | wbBranches
    val predictedTakens = (takenMasks(entry) & ~wbMask) | wbTakens
    val allActual = actualMasks(entry) | committedBranches
    val allActualTaken = (actualTakens(entry) & ~committedBranches) | committedTakens
    recoveryBranches(entry) := decodedBranches | allActual
    recoveryTakens(entry) := (predictedTakens & ~allActual) | allActualTaken
    when (ownerValid(entry)) {
      branchMasks(entry) := decodedBranches
      takenMasks(entry) := predictedTakens
      actualMasks(entry) := allActual
      actualTakens(entry) := allActualTaken
    }
    when (io.predictionHistory.valid && io.predictionHistory.bits.ftqPtr === owner && ownerValid(entry)) {
      checkpoints(entry) := io.predictionHistory.bits.history
    }

    for (slot <- 0 until ssParams.bankWidth) {
      io.done(entry)(slot) := states(entry)(slot) === empty ||
        states(entry)(slot) === committed || states(entry)(slot) === flushed
      val required = wbMask(slot) || (if (slot == ssParams.bankWidth - 1) trailing else false.B)
      when (hasWriteback && states(entry)(slot) === unknown) {
        states(entry)(slot) := Mux(required, waiting, empty)
      }
      when (required && (states(entry)(slot) === unknown || states(entry)(slot) === empty)) {
        states(entry)(slot) := waiting
      }

      val commitsHere = io.commits.map { c =>
        c.valid && !c.bits.isWalk && c.bits.ftqPtr === owner &&
          c.bits.pc(log2Ceil(ssParams.bankWidth), 1) === slot.U
      }
      for ((c, lane) <- io.commits.zipWithIndex) {
        when (commitsHere(lane) && ownerValid(entry)) {
          states(entry)(slot) := committed
          when (c.bits.isCfi) {
            assert(c.bits.resolved, "Committed FTQ CFI has no resolved outcome")
            cfiCommitted(entry)(slot) := true.B
            records(entry)(slot).ftqPtr := c.bits.ftqPtr
            records(entry)(slot).pc := c.bits.pc
            records(entry)(slot).cfi_idx := slot.U
            records(entry)(slot).cfi_type := c.bits.cfiType
            records(entry)(slot).actual_taken := c.bits.taken
            records(entry)(slot).actual_target := c.bits.target
          }
        }
      }

      val discard = io.redirect.valid && io.redirect.bits.ftqPtr === owner &&
        (slot.U > io.redirect.bits.offset ||
          (io.redirect.bits.flushItself && slot.U === io.redirect.bits.offset))
      when (discard && ownerValid(entry) && states(entry)(slot) =/= committed && !commitsHere.reduce(_ || _)) {
        states(entry)(slot) := flushed
        cfiCommitted(entry)(slot) := false.B
        cfiTrained(entry)(slot) := false.B
      }
    }

    when (io.flushYounger.valid && ownerValid(entry) && isAfter(owner, io.flushYounger.bits)) {
      ownerValid(entry) := false.B
    }
    // A local IFU correction discards younger frontend parcels, but does not
    // flush the ROB. Keep their generation owner alive until any surviving
    // ROB commits retire it; only a backend/BPU flush may invalidate ownerValid.
    when (io.flushYoungerSlots.valid && ownerValid(entry) &&
      isAfter(owner, io.flushYoungerSlots.bits)) {
      orphanValid(entry) := true.B
      orphanFlag(entry) := ownerFlag(entry)
      ownerValid(entry) := false.B
      for (slot <- 0 until ssParams.bankWidth) {
        val commitsHere = io.commits.map { c =>
          c.valid && !c.bits.isWalk && c.bits.ftqPtr === owner &&
            c.bits.pc(log2Ceil(ssParams.bankWidth), 1) === slot.U
        }.reduce(_ || _)
        when (!commitsHere) {
          states(entry)(slot) := flushed
          cfiCommitted(entry)(slot) := false.B
          cfiTrained(entry)(slot) := false.B
        }
      }
    }
    when (io.retire.valid && io.retire.bits === owner) {
      orphanValid(entry) := true.B
      orphanFlag(entry) := ownerFlag(entry)
      ownerValid(entry) := false.B
    }
    when (io.allocate.valid && io.allocate.bits.value === entry.U) {
      assert(!ownerValid(entry) || (io.retire.valid && io.retire.bits === owner),
        "FTQ allocation overwrote a surviving generation")
      ownerValid(entry) := true.B
      ownerFlag(entry) := io.allocate.bits.flag
      orphanValid(entry) := false.B
      states(entry) := VecInit(Seq.fill(ssParams.bankWidth)(unknown))
      cfiCommitted(entry) := VecInit(Seq.fill(ssParams.bankWidth)(false.B))
      cfiTrained(entry) := VecInit(Seq.fill(ssParams.bankWidth)(false.B))
      checkpoints(entry) := io.allocationHistory
      branchMasks(entry) := 0.U
      takenMasks(entry) := 0.U
      actualMasks(entry) := 0.U
      actualTakens(entry) := 0.U
    }
  }

  val redirectOwner = io.redirect.bits.ftqPtr
  io.redirectHistory.valid := io.redirect.valid && ownerValid(redirectOwner.value) &&
    ownerFlag(redirectOwner.value) === redirectOwner.flag
  var recovered = checkpoints(redirectOwner.value)
  for (slot <- 0 until ssParams.bankWidth) {
    val atRedirect = slot.U === io.redirect.bits.offset
    val inPrefix = slot.U < io.redirect.bits.offset ||
      (atRedirect && !io.redirect.bits.flushItself)
    val isBranch = Mux(atRedirect, io.redirect.bits.cfiType === CFI_BR,
      recoveryBranches(redirectOwner.value)(slot))
    val taken = Mux(atRedirect, io.redirect.bits.taken,
      recoveryTakens(redirectOwner.value)(slot))
    recovered = Mux(inPrefix && isBranch,
      Cat(recovered(ssParams.bpuGHRWidth - 2, 0), taken), recovered)
  }
  io.redirectHistory.bits := recovered
  when (io.redirect.valid) {
    assert(io.redirectHistory.valid, "Redirect lost its prediction-time FTQ history")
  }

  for ((c, lane) <- io.commits.zipWithIndex) {
    when (c.valid && !c.bits.isWalk) {
      val ownerMatch = ownerValid(c.bits.ftqPtr.value) && ownerFlag(c.bits.ftqPtr.value) === c.bits.ftqPtr.flag
      val orphanMatch = orphanValid(c.bits.ftqPtr.value) && orphanFlag(c.bits.ftqPtr.value) === c.bits.ftqPtr.flag
      when (!ownerMatch && !orphanMatch) {
        printf(p"[FTQ owner-loss] lane=$lane commitFtq=${c.bits.ftqPtr.flag}${c.bits.ftqPtr.value} " +
          p"ownerValid=${ownerValid(c.bits.ftqPtr.value)} ownerFlag=${ownerFlag(c.bits.ftqPtr.value)} " +
          p"flushYounger=${io.flushYounger.valid} flushPtr=${io.flushYounger.bits.flag}${io.flushYounger.bits.value} " +
          p"retire=${io.retire.valid} retirePtr=${io.retire.bits.flag}${io.retire.bits.value} " +
          p"redirect=${io.redirect.valid} redirectPtr=${io.redirect.bits.ftqPtr.flag}${io.redirect.bits.ftqPtr.value} " +
          p"allocate=${io.allocate.valid} allocPtr=${io.allocate.bits.flag}${io.allocate.bits.value} " +
          p"head=${io.head.flag}${io.head.value}\n")
      }
      assert(ownerMatch || orphanMatch,
        "ROB commit lost its FTQ generation")
    }
  }

  val headOwned = ownerValid(io.head.value) && ownerFlag(io.head.value) === io.head.flag
  val headUnknownSlots = VecInit((0 until ssParams.bankWidth).map { slot =>
    headOwned && states(io.head.value)(slot) === unknown
  })
  val headWaitingSlots = VecInit((0 until ssParams.bankWidth).map { slot =>
    headOwned && states(io.head.value)(slot) === waiting
  })
  io.headHasUnknown := headUnknownSlots.asUInt.orR
  io.headHasWaiting := headWaitingSlots.asUInt.orR
  io.headComplete := headOwned && io.done(io.head.value).reduce(_ && _)
  val pendingCfis = VecInit((0 until ssParams.bankWidth).map { slot =>
    cfiCommitted(io.head.value)(slot) && !cfiTrained(io.head.value)(slot)
  })
  val selectedSlot = PriorityEncoder(pendingCfis)
  io.training.valid := io.headComplete && pendingCfis.asUInt.orR
  io.training.bits := Mux(io.training.valid, records(io.head.value)(selectedSlot),
    0.U.asTypeOf(new FtqTrainingRecord))
  when (io.trainIssue) {
    assert(io.training.valid, "FTQ consumed an unavailable training record")
    cfiTrained(io.head.value)(selectedSlot) := true.B
  }
}
