package superscalar.frontend

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import utility._

class FtqCompletionWriteback(implicit p: Parameters) extends SSBundle {
  val ftq_ptr = new FtqPtr
  val instruction_mask = UInt(ssParams.bankWidth.W)
  val branch_mask = UInt(ssParams.bankWidth.W)
  val taken_mask = UInt(ssParams.bankWidth.W)
}

class FtqCompletionRedirect(implicit p: Parameters) extends SSBundle {
  val ftq_ptr = new FtqPtr
  val offset = UInt(log2Ceil(ssParams.bankWidth).W)
  val flush_itself = Bool()
  val cfi_type = UInt(CFI_SZ.W)
  val taken = Bool()
}

class FtqCommitEvent(implicit p: Parameters) extends SSBundle {
  val ftq_ptr = new FtqPtr
  val pc = UInt(ssParams.vaddrBitsExtended.W)
  val is_walk = Bool()
  val is_cfi = Bool()
  val resolved = Bool()
  val cfi_type = UInt(CFI_SZ.W)
  val taken = Bool()
  val target = UInt(ssParams.vaddrBitsExtended.W)
}

class FtqTrainingRecord(implicit p: Parameters) extends SSBundle {
  val ftq_ptr = new FtqPtr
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
    // Allocation and prediction-time history for each FTQ generation.
    val allocate = Input(Valid(new FtqPtr))
    val allocation_history = Input(UInt(ssParams.bpuGHRWidth.W))
    val prediction_history = Input(Valid(new Bundle {
      val ftq_ptr = new FtqPtr
      val history = UInt(ssParams.bpuGHRWidth.W)
    }))

    // Instruction completion and redirect handling.
    val writebacks = Input(Vec(2, Valid(new FtqCompletionWriteback)))
    val trailing_half = Input(Valid(new FtqPtr))
    val redirect = Input(Valid(new FtqCompletionRedirect))
    val flush_younger = Input(Valid(new FtqPtr))
    val flush_younger_slots = Input(Valid(new FtqPtr))

    // Backend retirement and scalar training consumption.
    val commits = Input(Vec(ssParams.commitWidth, Valid(new FtqCommitEvent)))
    val head = Input(new FtqPtr)
    val train_issue = Input(Bool())
    val retire = Input(Valid(new FtqPtr))

    val head_complete = Output(Bool())

    // Passive attribution of an incomplete head. Unknown has priority when
    // both unknown and waiting parcels are present.
    val head_has_unknown = Output(Bool())
    val head_has_waiting = Output(Bool())

    val training = Output(Valid(new FtqTrainingRecord))
    val redirect_history = Output(Valid(UInt(ssParams.bpuGHRWidth.W)))
    val done = Output(Vec(ssParams.ftqSize, Vec(ssParams.bankWidth, Bool())))
  })

  val unknown :: empty :: waiting :: committed :: flushed :: Nil = Enum(5)
  val states = RegInit(VecInit(Seq.fill(ssParams.ftqSize)(
    VecInit(Seq.fill(ssParams.bankWidth)(unknown)))))

  // Ownership outlives local frontend corrections when ROB work survives.
  val owner_valid = RegInit(VecInit(Seq.fill(ssParams.ftqSize)(false.B)))
  val owner_flag = RegInit(VecInit(Seq.fill(ssParams.ftqSize)(false.B)))
  val orphan_valid = RegInit(VecInit(Seq.fill(ssParams.ftqSize)(false.B)))
  val orphan_flag = RegInit(VecInit(Seq.fill(ssParams.ftqSize)(false.B)))

  val cfi_committed = RegInit(VecInit(Seq.fill(ssParams.ftqSize)(
    VecInit(Seq.fill(ssParams.bankWidth)(false.B)))))
  val cfi_trained = RegInit(VecInit(Seq.fill(ssParams.ftqSize)(
    VecInit(Seq.fill(ssParams.bankWidth)(false.B)))))
  val records = Reg(Vec(ssParams.ftqSize, Vec(ssParams.bankWidth, new FtqTrainingRecord)))
  val checkpoints = Reg(Vec(ssParams.ftqSize, UInt(ssParams.bpuGHRWidth.W)))

  val branch_masks = RegInit(VecInit(Seq.fill(ssParams.ftqSize)(0.U(ssParams.bankWidth.W))))
  val taken_masks = RegInit(VecInit(Seq.fill(ssParams.ftqSize)(0.U(ssParams.bankWidth.W))))
  val actual_masks = RegInit(VecInit(Seq.fill(ssParams.ftqSize)(0.U(ssParams.bankWidth.W))))
  val actual_takens = RegInit(VecInit(Seq.fill(ssParams.ftqSize)(0.U(ssParams.bankWidth.W))))

  // The combinational next masks also bypass the current IFU writeback and
  // ROB commits into recovery. IFU correction accompanies that writeback.
  val recovery_branches = Wire(Vec(ssParams.ftqSize, UInt(ssParams.bankWidth.W)))
  val recovery_takens = Wire(Vec(ssParams.ftqSize, UInt(ssParams.bankWidth.W)))

  for (entry <- 0 until ssParams.ftqSize) {
    val owner = FtqPtr(owner_flag(entry), entry.U)
    val wb_matches = io.writebacks.map(w => w.valid && w.bits.ftq_ptr === owner && owner_valid(entry))
    val wb_mask = io.writebacks.zip(wb_matches).map { case (w, hit) =>
      Mux(hit, w.bits.instruction_mask, 0.U(ssParams.bankWidth.W))
    }.reduce(_ | _)
    val has_writeback = wb_matches.reduce(_ || _)
    val trailing = io.trailing_half.valid && io.trailing_half.bits === owner && owner_valid(entry)

    val wb_branches = io.writebacks.zip(wb_matches).map { case (w, hit) =>
      Mux(hit, w.bits.branch_mask & w.bits.instruction_mask, 0.U(ssParams.bankWidth.W))
    }.reduce(_ | _)
    val wb_takens = io.writebacks.zip(wb_matches).map { case (w, hit) =>
      Mux(hit, w.bits.taken_mask & w.bits.instruction_mask, 0.U(ssParams.bankWidth.W))
    }.reduce(_ | _)

    val committed_branches = VecInit((0 until ssParams.bankWidth).map { slot =>
      io.commits.map(c => c.valid && !c.bits.is_walk && c.bits.ftq_ptr === owner &&
        c.bits.pc(log2Ceil(ssParams.bankWidth), 1) === slot.U &&
        c.bits.is_cfi && c.bits.resolved && c.bits.cfi_type === CFI_BR).reduce(_ || _)
    }).asUInt
    val committed_takens = VecInit((0 until ssParams.bankWidth).map { slot =>
      io.commits.map(c => c.valid && !c.bits.is_walk && c.bits.ftq_ptr === owner &&
        c.bits.pc(log2Ceil(ssParams.bankWidth), 1) === slot.U &&
        c.bits.is_cfi && c.bits.resolved && c.bits.cfi_type === CFI_BR && c.bits.taken).reduce(_ || _)
    }).asUInt

    val decoded_branches = (branch_masks(entry) & ~wb_mask) | wb_branches
    val predicted_takens = (taken_masks(entry) & ~wb_mask) | wb_takens
    val all_actual = actual_masks(entry) | committed_branches
    val all_actual_taken = (actual_takens(entry) & ~committed_branches) | committed_takens

    recovery_branches(entry) := decoded_branches | all_actual
    recovery_takens(entry) := (predicted_takens & ~all_actual) | all_actual_taken

    when (owner_valid(entry)) {
      branch_masks(entry) := decoded_branches
      taken_masks(entry) := predicted_takens
      actual_masks(entry) := all_actual
      actual_takens(entry) := all_actual_taken
    }

    when (io.prediction_history.valid && io.prediction_history.bits.ftq_ptr === owner && owner_valid(entry)) {
      checkpoints(entry) := io.prediction_history.bits.history
    }

    for (slot <- 0 until ssParams.bankWidth) {
      io.done(entry)(slot) := states(entry)(slot) === empty ||
        states(entry)(slot) === committed || states(entry)(slot) === flushed

      val required = wb_mask(slot) || (if (slot == ssParams.bankWidth - 1) trailing else false.B)

      when (has_writeback && states(entry)(slot) === unknown) {
        states(entry)(slot) := Mux(required, waiting, empty)
      }

      when (required && (states(entry)(slot) === unknown || states(entry)(slot) === empty)) {
        states(entry)(slot) := waiting
      }

      val commits_here = io.commits.map { c =>
        c.valid && !c.bits.is_walk && c.bits.ftq_ptr === owner &&
          c.bits.pc(log2Ceil(ssParams.bankWidth), 1) === slot.U
      }

      for ((c, lane) <- io.commits.zipWithIndex) {
        when (commits_here(lane) && owner_valid(entry)) {
          states(entry)(slot) := committed
          when (c.bits.is_cfi) {
            assert(c.bits.resolved, "Committed FTQ CFI has no resolved outcome")
            cfi_committed(entry)(slot) := true.B
            records(entry)(slot).ftq_ptr := c.bits.ftq_ptr
            records(entry)(slot).pc := c.bits.pc
            records(entry)(slot).cfi_idx := slot.U
            records(entry)(slot).cfi_type := c.bits.cfi_type
            records(entry)(slot).actual_taken := c.bits.taken
            records(entry)(slot).actual_target := c.bits.target
          }
        }
      }

      val discard = io.redirect.valid && io.redirect.bits.ftq_ptr === owner &&
        (slot.U > io.redirect.bits.offset ||
          (io.redirect.bits.flush_itself && slot.U === io.redirect.bits.offset))

      when (discard && owner_valid(entry) && states(entry)(slot) =/= committed && !commits_here.reduce(_ || _)) {
        states(entry)(slot) := flushed
        cfi_committed(entry)(slot) := false.B
        cfi_trained(entry)(slot) := false.B
      }
    }

    when (io.flush_younger.valid && owner_valid(entry) && isAfter(owner, io.flush_younger.bits)) {
      owner_valid(entry) := false.B
    }

    // A local IFU correction discards younger frontend parcels, but does not
    // flush the ROB. Keep their generation owner alive until any surviving
    // ROB commits retire it; only a backend/BPU flush may invalidate ownerValid.
    when (io.flush_younger_slots.valid && owner_valid(entry) &&
      isAfter(owner, io.flush_younger_slots.bits)) {
      orphan_valid(entry) := true.B
      orphan_flag(entry) := owner_flag(entry)
      owner_valid(entry) := false.B
      for (slot <- 0 until ssParams.bankWidth) {
        val commits_here = io.commits.map { c =>
          c.valid && !c.bits.is_walk && c.bits.ftq_ptr === owner &&
            c.bits.pc(log2Ceil(ssParams.bankWidth), 1) === slot.U
        }.reduce(_ || _)

        when (!commits_here) {
          states(entry)(slot) := flushed
          cfi_committed(entry)(slot) := false.B
          cfi_trained(entry)(slot) := false.B
        }
      }
    }

    when (io.retire.valid && io.retire.bits === owner) {
      orphan_valid(entry) := true.B
      orphan_flag(entry) := owner_flag(entry)
      owner_valid(entry) := false.B
    }

    when (io.allocate.valid && io.allocate.bits.value === entry.U) {
      assert(!owner_valid(entry) || (io.retire.valid && io.retire.bits === owner),
        "FTQ allocation overwrote a surviving generation")
      owner_valid(entry) := true.B
      owner_flag(entry) := io.allocate.bits.flag
      orphan_valid(entry) := false.B
      states(entry) := VecInit(Seq.fill(ssParams.bankWidth)(unknown))
      cfi_committed(entry) := VecInit(Seq.fill(ssParams.bankWidth)(false.B))
      cfi_trained(entry) := VecInit(Seq.fill(ssParams.bankWidth)(false.B))
      checkpoints(entry) := io.allocation_history
      branch_masks(entry) := 0.U
      taken_masks(entry) := 0.U
      actual_masks(entry) := 0.U
      actual_takens(entry) := 0.U
    }
  }

  val redirect_owner = io.redirect.bits.ftq_ptr

  io.redirect_history.valid := io.redirect.valid && owner_valid(redirect_owner.value) &&
    owner_flag(redirect_owner.value) === redirect_owner.flag
  var recovered = checkpoints(redirect_owner.value)
  for (slot <- 0 until ssParams.bankWidth) {
    val at_redirect = slot.U === io.redirect.bits.offset
    val in_prefix = slot.U < io.redirect.bits.offset ||
      (at_redirect && !io.redirect.bits.flush_itself)
    val is_branch = Mux(at_redirect, io.redirect.bits.cfi_type === CFI_BR,
      recovery_branches(redirect_owner.value)(slot))
    val taken = Mux(at_redirect, io.redirect.bits.taken,
      recovery_takens(redirect_owner.value)(slot))
    recovered = Mux(in_prefix && is_branch,
      Cat(recovered(ssParams.bpuGHRWidth - 2, 0), taken), recovered)
  }
  io.redirect_history.bits := recovered
  when (io.redirect.valid) {
    assert(io.redirect_history.valid, "Redirect lost its prediction-time FTQ history")
  }

  for ((c, lane) <- io.commits.zipWithIndex) {
    when (c.valid && !c.bits.is_walk) {
      val owner_match = owner_valid(c.bits.ftq_ptr.value) && owner_flag(c.bits.ftq_ptr.value) === c.bits.ftq_ptr.flag
      val orphan_match = orphan_valid(c.bits.ftq_ptr.value) && orphan_flag(c.bits.ftq_ptr.value) === c.bits.ftq_ptr.flag
      when (!owner_match && !orphan_match) {
        printf(p"[FTQ owner-loss] lane=$lane commitFtq=${c.bits.ftq_ptr.flag}${c.bits.ftq_ptr.value} " +
          p"ownerValid=${owner_valid(c.bits.ftq_ptr.value)} ownerFlag=${owner_flag(c.bits.ftq_ptr.value)} " +
          p"flushYounger=${io.flush_younger.valid} flushPtr=${io.flush_younger.bits.flag}${io.flush_younger.bits.value} " +
          p"retire=${io.retire.valid} retirePtr=${io.retire.bits.flag}${io.retire.bits.value} " +
          p"redirect=${io.redirect.valid} redirectPtr=${io.redirect.bits.ftq_ptr.flag}${io.redirect.bits.ftq_ptr.value} " +
          p"allocate=${io.allocate.valid} allocPtr=${io.allocate.bits.flag}${io.allocate.bits.value} " +
          p"head=${io.head.flag}${io.head.value}\n")
      }
      assert(owner_match || orphan_match,
        "ROB commit lost its FTQ generation")
    }
  }

  val head_owned = owner_valid(io.head.value) && owner_flag(io.head.value) === io.head.flag
  val head_unknown_slots = VecInit((0 until ssParams.bankWidth).map { slot =>
    head_owned && states(io.head.value)(slot) === unknown
  })

  val head_waiting_slots = VecInit((0 until ssParams.bankWidth).map { slot =>
    head_owned && states(io.head.value)(slot) === waiting
  })
  io.head_has_unknown := head_unknown_slots.asUInt.orR
  io.head_has_waiting := head_waiting_slots.asUInt.orR
  io.head_complete := head_owned && io.done(io.head.value).reduce(_ && _)
  val pending_cfis = VecInit((0 until ssParams.bankWidth).map { slot =>
    cfi_committed(io.head.value)(slot) && !cfi_trained(io.head.value)(slot)
  })

  val selected_slot = PriorityEncoder(pending_cfis)

  io.training.valid := io.head_complete && pending_cfis.asUInt.orR
  io.training.bits := Mux(io.training.valid, records(io.head.value)(selected_slot),
    0.U.asTypeOf(new FtqTrainingRecord))
  when (io.train_issue) {
    assert(io.training.valid, "FTQ consumed an unavailable training record")
    cfi_trained(io.head.value)(selected_slot) := true.B
  }
}
