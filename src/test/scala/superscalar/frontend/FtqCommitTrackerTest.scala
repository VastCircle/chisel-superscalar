package superscalar.frontend

import chisel3._
import chiseltest._
import org.chipsalliance.cde.config.Parameters
import org.scalatest.flatspec.AnyFlatSpec
import superscalar.common._

class FtqCommitTrackerTest extends AnyFlatSpec with ChiselScalatestTester {
  implicit val p: Parameters = Parameters.empty.alterPartial {
    case SSCoreParamsKey => SSCoreParams(ftqSize = 4, enableDifftest = false)
  }
  private def clear(data: Data): Unit = data match {
    case x: Bool => x.poke(false.B)
    case x: UInt => x.poke(0.U)
    case x: Record => x.elements.values.foreach(clear)
    case x: Vec[_] => x.foreach(clear)
  }
  private def init(d: FtqCommitTracker): Unit = {
    clear(d.io.allocate); clear(d.io.writebacks); clear(d.io.trailing_half)
    clear(d.io.allocation_history); clear(d.io.prediction_history)
    clear(d.io.redirect); clear(d.io.flush_younger); clear(d.io.flush_younger_slots); clear(d.io.commits)
    clear(d.io.head); clear(d.io.retire); d.io.train_issue.poke(false.B)
    d.clock.step()
    d.io.allocate.valid.poke(true.B); d.clock.step(); d.io.allocate.valid.poke(false.B)
  }
  private def wb(d: FtqCommitTracker, mask: Int, trailing: Boolean = false): Unit = {
    d.io.writebacks(0).valid.poke(true.B)
    d.io.writebacks(0).bits.instruction_mask.poke(mask.U)
    d.io.trailing_half.valid.poke(trailing.B)
    d.clock.step(); d.io.writebacks(0).valid.poke(false.B); d.io.trailing_half.valid.poke(false.B)
  }
  private def commit(d: FtqCommitTracker, lane: Int, slot: Int, cfi: Boolean = false,
                     taken: Boolean = false, walk: Boolean = false): Unit = {
    val c = d.io.commits(lane)
    c.valid.poke(true.B); c.bits.pc.poke((0x1000 + slot * 2).U)
    c.bits.is_walk.poke(walk.B); c.bits.is_cfi.poke(cfi.B)
    c.bits.resolved.poke(cfi.B); c.bits.cfi_type.poke((if (cfi) 1 else 0).U)
    c.bits.taken.poke(taken.B); c.bits.target.poke(0x2000.U)
  }

  behavior of "FTQ per-slot completion and retained training"

  it should "recover the checkpoint with partial writebacks and same-cycle committed outcomes" in {
    test(new FtqCommitTracker) { d =>
      init(d)
      d.io.prediction_history.valid.poke(true.B)
      d.io.prediction_history.bits.history.poke(5.U)
      d.clock.step(); d.io.prediction_history.valid.poke(false.B)
      d.io.writebacks(0).bits.branch_mask.poke(1.U)
      d.io.writebacks(0).bits.taken_mask.poke(0.U)
      wb(d, 3, trailing = true)
      // The assembled edge BR arrives in a later partial packet. Its history
      // must retain the prefix. A real commit overrides its original NT bit.
      d.io.writebacks(0).valid.poke(true.B)
      d.io.writebacks(0).bits.instruction_mask.poke(8.U)
      d.io.writebacks(0).bits.branch_mask.poke(8.U)
      d.io.writebacks(0).bits.taken_mask.poke(8.U)
      commit(d, 0, 0, cfi = true, taken = true)
      d.io.redirect.valid.poke(true.B)
      d.io.redirect.bits.offset.poke(3.U)
      d.io.redirect.bits.cfi_type.poke(CFI_BR)
      d.io.redirect.bits.taken.poke(true.B)
      d.io.redirect_history.valid.expect(true.B)
      d.io.redirect_history.bits.expect(23.U) // checkpoint 101, then T, T
      d.io.redirect.bits.flush_itself.poke(true.B)
      d.io.redirect_history.bits.expect(11.U) // replay excludes the edge BR
    }
  }

  it should "recover IFU correction from its simultaneous writeback and ignore walked outcomes" in {
    test(new FtqCommitTracker) { d =>
      init(d)
      d.io.writebacks(0).valid.poke(true.B)
      d.io.writebacks(0).bits.instruction_mask.poke(7.U)
      d.io.writebacks(0).bits.branch_mask.poke(5.U)
      d.io.writebacks(0).bits.taken_mask.poke(4.U)
      commit(d, 0, 0, cfi = true, taken = true, walk = true)
      d.io.redirect.valid.poke(true.B)
      d.io.redirect.bits.offset.poke(2.U)
      d.io.redirect.bits.cfi_type.poke(CFI_BR)
      d.io.redirect.bits.taken.poke(true.B)
      d.io.redirect_history.bits.expect(1.U) // NT prefix, T correction
    }
  }

  it should "keep a split-prefix branch pending through the edge packet and taken redirect" in {
    test(new FtqCommitTracker) { d =>
      init(d); wb(d, 3, trailing = true)
      d.io.done(0)(1).expect(false.B); wb(d, 8)
      d.io.done(0)(0).expect(false.B); d.io.done(0)(1).expect(false.B)
      d.io.redirect.valid.poke(true.B); d.io.redirect.bits.offset.poke(1.U)
      d.clock.step(); d.io.redirect.valid.poke(false.B)
      d.io.head_complete.expect(false.B)
      d.io.done(0)(2).expect(true.B); d.io.done(0)(3).expect(true.B)
      commit(d, 0, 0); commit(d, 1, 1, cfi = true, taken = true)
      d.clock.step(); clear(d.io.commits)
      d.io.head_complete.expect(true.B); d.io.training.valid.expect(true.B)
      d.io.training.bits.pc.expect(0x1002.U)
      d.io.train_issue.poke(true.B); d.clock.step(); d.io.train_issue.poke(false.B)
      d.io.training.valid.expect(false.B)
    }
  }

  it should "ignore ROB walks and preserve committed slots when a packet is repeated" in {
    test(new FtqCommitTracker) { d =>
      init(d); wb(d, 3)
      commit(d, 0, 0, walk = true); d.clock.step(); clear(d.io.commits)
      d.io.done(0)(0).expect(false.B)
      commit(d, 0, 0); d.clock.step(); clear(d.io.commits)
      wb(d, 1)
      d.io.done(0)(0).expect(true.B); d.io.done(0)(1).expect(false.B)
      commit(d, 0, 1); d.clock.step(); clear(d.io.commits)
      d.io.head_complete.expect(true.B)
    }
  }

  it should "retain both same-cycle CFI commits and drain each exactly once" in {
    test(new FtqCommitTracker) { d =>
      init(d); wb(d, 5)
      commit(d, 0, 0, cfi = true); commit(d, 1, 2, cfi = true, taken = true)
      d.clock.step(); clear(d.io.commits)
      d.io.training.bits.cfi_idx.expect(0.U); d.io.training.bits.actual_taken.expect(false.B)
      d.io.train_issue.poke(true.B); d.clock.step()
      d.io.training.valid.expect(true.B); d.io.training.bits.cfi_idx.expect(2.U)
      d.io.training.bits.actual_taken.expect(true.B); d.clock.step()
      d.io.train_issue.poke(false.B); d.io.training.valid.expect(false.B)
    }
  }

  it should "preserve an older prefix on flush-itself and reject stale-generation writeback" in {
    test(new FtqCommitTracker) { d =>
      init(d); wb(d, 5)
      d.io.redirect.valid.poke(true.B); d.io.redirect.bits.offset.poke(2.U)
      d.io.redirect.bits.flush_itself.poke(true.B); d.clock.step(); d.io.redirect.valid.poke(false.B)
      d.io.head_complete.expect(false.B); d.io.done(0)(2).expect(true.B)
      commit(d, 0, 0); d.clock.step(); clear(d.io.commits)
      d.io.head_complete.expect(true.B)
      d.io.retire.valid.poke(true.B); d.clock.step(); d.io.retire.valid.poke(false.B)
      d.io.allocate.valid.poke(true.B); d.io.allocate.bits.flag.poke(true.B)
      d.clock.step(); d.io.allocate.valid.poke(false.B); d.io.head.flag.poke(true.B)
      wb(d, 15) // Old flag is false; this is stale and cannot affect new state.
      for (slot <- 0 until 4) d.io.done(0)(slot).expect(false.B)
    }
  }
}
