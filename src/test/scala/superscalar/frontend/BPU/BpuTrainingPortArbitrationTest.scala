package superscalar.frontend.BPU

import chisel3._
import chiseltest._
import org.chipsalliance.cde.config.Parameters
import org.scalatest.flatspec.AnyFlatSpec
import superscalar.common._

class BpuTrainingPortArbitrationTest extends AnyFlatSpec with ChiselScalatestTester {
  private def testMode(storage: StorageType): Unit = {
    implicit val p: Parameters = Parameters.empty.alterPartial {
      case SSCoreParamsKey => SSCoreParams(
        storageType = storage,
        bpuGShareSize = 8,
        ftqSize = 4,
        enableDifftest = false
      )
    }

    test(new BPU) { dut =>
      def clear(data: Data): Unit = data match {
        case x if chisel3.reflect.DataMirror.directionOf(x) == ActualDirection.Output => ()
        case x: Bool => x.poke(false.B)
        case x: UInt => x.poke(0.U)
        case x: SInt => x.poke(0.S)
        case x: Record => x.elements.values.foreach(clear)
        case x: Vec[_] => x.foreach(clear)
      }

      clear(dut.io.from_ftq)
      dut.io.start.poke(false.B)
      dut.io.init_pc.poke(0x1000.U)
      dut.io.to_ftq.s1.ready.poke(true.B)
      dut.io.to_ftq.s2.ready.poke(true.B)
      // Finish the synchronous SRAM reset sweeps before training.
      dut.clock.step(260)

      val update = dut.io.from_ftq.update
      update.valid.poke(true.B)
      update.bits.pc.poke(0x1000.U)
      update.bits.actual_target.poke(0x1100.U)
      update.bits.cfi_idx.valid.poke(true.B)
      update.bits.cfi_idx.bits.poke(1.U)
      update.bits.cfi_is_br.poke(true.B)
      update.bits.br_mask.poke(2.U)
      update.bits.cfi_taken.poke(true.B)
      update.bits.is_commit_update.poke(true.B)
      // uBTB meta occupies bits 0..7, L1BTB 8..15, GShare 16..33.
      // With the reduced 8-entry PHT, fetch block 0x1000 hashes to row zero;
      // counter slot 1 is initialized to strongly taken (3).
      update.bits.stage2_meta.poke((BigInt(3 << 2) << 16).U)

      // Train and drain first so the path is independently known-taken.
      update.ready.expect(true.B)
      dut.clock.step()
      update.valid.poke(false.B)
      dut.clock.step(12)

      // Flush background requests issued while start was low and establish a
      // deterministic next PC. The optional update below then overlaps only
      // the single start request under test, never a stale S1/S2 response.
      dut.io.from_ftq.redirect.valid.poke(true.B)
      dut.io.from_ftq.redirect.bits.target.poke(0x1000.U)
      dut.io.from_ftq.redirect.bits.cfi_type.poke(CFI_JAL)
      dut.io.from_ftq.redirect.bits.taken.poke(true.B)
      dut.clock.step()
      dut.io.from_ftq.redirect.valid.poke(false.B)

      // Stream accepted updates while prediction runs. The read/merge/write
      // controller decides its real port occupancy, independent of FIFO ready.
      dut.io.start.poke(true.B)
      var seenS1Taken = false
      var seenS2Taken = false
      val s1Trace = scala.collection.mutable.ArrayBuffer.empty[(BigInt, Boolean)]
      val s2Trace = scala.collection.mutable.ArrayBuffer.empty[(BigInt, Boolean)]
      def capturePredictions(): Unit = {
        if (dut.io.to_ftq.s1.valid.peek().litToBoolean) {
          val pc = dut.io.to_ftq.s1.bits.stage1_pred.bits.pc.peek().litValue
          val taken = dut.io.to_ftq.s1.bits.stage1_pred.bits.taken.peek().litToBoolean
          s1Trace += pc -> taken
          if (pc == 0x1000 && taken) seenS1Taken = true
        }
        if (dut.io.to_ftq.s2.valid.peek().litToBoolean) {
          val pc = dut.io.to_ftq.s2.bits.stage2_pred.bits.pc.peek().litValue
          val taken = dut.io.to_ftq.s2.bits.stage2_pred.bits.taken.peek().litToBoolean
          s2Trace += pc -> taken
          if (pc == 0x1000 && taken) seenS2Taken = true
        }
      }

      var accepted = 0
      var stalled = 0
      var fetched = 0
      for (_ <- 0 until 80) {
        update.valid.poke((accepted < 30).B)
        if (accepted < 30 && update.ready.peek().litToBoolean) accepted += 1
        if (dut.io.branch_prediction_perf.prediction_requests.peek().litValue == 0) stalled += 1
        else fetched += 1
        capturePredictions()
        dut.clock.step()
      }
      update.valid.poke(false.B)
      assert(accepted == 30, s"$storage update fanout made insufficient progress: $accepted")
      assert(stalled > 0 && fetched > 0, s"$storage failed to arbitrate updates and prediction")

      // The already-trained path must survive queued update reads/writes.
      for (_ <- 0 until 12) {
        capturePredictions()
        dut.clock.step()
      }
      assert(seenS1Taken, s"$storage lost/changed the trained S1 path: $s1Trace")
      assert(seenS2Taken, s"$storage converted the trained taken response into fall-through: $s2Trace")
    }
  }

  behavior of "BPU SRAM training-port arbitration"

  it should "arbitrate SRAM RMW updates without losing the trained prediction" in {
    testMode(StorageType.Sram)
  }

  it should "arbitrate register-storage update reads without losing the trained prediction" in {
    testMode(StorageType.Reg)
  }
}
