package superscalar.frontend.BPU

import chisel3._
import chiseltest._
import org.chipsalliance.cde.config.Parameters
import org.scalatest.flatspec.AnyFlatSpec
import superscalar.common._

class L1BTBRmwWriteProbe(params: L1BTBParams)(implicit p: Parameters) extends L1BTB(params) {
  val writes = IO(Output(new Bundle {
    val metadata = Bool()
    val target = Bool()
    val transaction = Bool()
    val unchanged = Bool()
  }))
  writes.metadata := update_write && update_way_mask.orR
  writes.target := update_write && update_target_valid
  writes.transaction := update_write
  writes.unchanged := update_state === s_read_response && mutation_unchanged
}

class L1BTBRmwTest extends AnyFlatSpec with ChiselScalatestTester {
  private def clear(data: Data): Unit = data match {
    case x if chisel3.reflect.DataMirror.directionOf(x) == ActualDirection.Output => ()
    case x: Bool => x.poke(false.B)
    case x: UInt => x.poke(0.U)
    case x: SInt => x.poke(0.S)
    case x: Record => x.elements.values.foreach(clear)
    case x: Vec[_] => x.foreach(clear)
  }

  private def init(d: L1BTB): Unit = {
    clear(d.io.bpu_req); clear(d.io.update); clear(d.io.stage_fire)
    d.io.flush.poke(false.B)
    d.clock.step(8)
  }

  private def offer(d: L1BTB, slot: Int, target: Int, taken: Boolean = true,
    invalidate: Boolean = false, pc: Int = 0x1000, meta: Int = 0): Unit = {
    clear(d.io.update.bits)
    d.io.update.valid.poke(true.B)
    d.io.update.bits.pc.poke(pc.U)
    d.io.update.bits.cfi_idx.valid.poke(true.B)
    d.io.update.bits.cfi_idx.bits.poke(slot.U)
    d.io.update.bits.target.poke(target.U)
    d.io.update.bits.cfi_taken.poke(taken.B)
    d.io.update.bits.cfi_is_br.poke(true.B)
    d.io.update.bits.br_mask.poke((1 << slot).U)
    d.io.update.bits.rvc_known_mask.poke(15.U)
    d.io.update.bits.rvc_mask.poke(5.U)
    d.io.update.bits.meta.poke(meta.U)
    d.io.update.bits.is_commit_update.poke((!invalidate).B)
    d.io.update.bits.invalidate.poke(invalidate.B)
  }

  private def accept(d: L1BTB): Int = {
    var waited = 0
    while (!d.io.update.ready.peek().litToBoolean && waited < 100) {
      d.clock.step(); waited += 1
    }
    assert(waited < 100, "update queue stopped making progress")
    d.clock.step()
    d.io.update.valid.poke(false.B)
    waited
  }

  private def drain(d: L1BTB): Unit = {
    var cycles = 0
    while (d.io.invalidation_busy.peek().litToBoolean && cycles < 200) {
      d.clock.step(); cycles += 1
    }
    assert(cycles < 200, "mutation pipeline deadlocked")
  }

  private def lookup(d: L1BTB, pc: Int = 0x1000): Unit = {
    drain(d)
    d.io.bpu_req.s0_valid.poke(true.B)
    d.io.bpu_req.s0_vpc.poke(pc.U)
    d.io.stage_fire(0).poke(true.B)
    d.clock.step()
    d.io.stage_fire(0).poke(false.B)
    d.io.bpu_req.s0_valid.poke(false.B)
    d.io.stage_fire(1).poke(true.B)
    d.clock.step()
    d.io.stage_fire(1).poke(false.B)
  }

  for (storage <- Seq(StorageType.Reg, StorageType.Sram)) {
    implicit val p: Parameters = Parameters.empty.alterPartial {
      case SSCoreParamsKey => SSCoreParams(storageType = storage, enableDifftest = false)
    }

    it should s"skip identical writes but retain independent metadata and target changes in $storage" in {
      test(new L1BTBRmwWriteProbe(L1BTBParams(nSets = 4))) { d =>
        init(d)
        def applyAndCount(): (Int, Int, Int, Int) = {
          accept(d)
          var metadata = 0
          var target = 0
          var transactions = 0
          var unchanged = 0
          var cycles = 0
          while (d.io.invalidation_busy.peek().litToBoolean && cycles < 100) {
            if (d.writes.metadata.peek().litToBoolean) metadata += 1
            if (d.writes.target.peek().litToBoolean) target += 1
            if (d.writes.transaction.peek().litToBoolean) transactions += 1
            if (d.writes.unchanged.peek().litToBoolean) unchanged += 1
            d.clock.step(); cycles += 1
          }
          assert(cycles < 100)
          (metadata, target, transactions, unchanged)
        }

        offer(d, 0, 0x1100)
        assert(applyAndCount() == ((1, 1, 1, 0)))
        for (_ <- 0 until 4) {
          offer(d, 0, 0x1100)
          assert(applyAndCount() == ((0, 0, 0, 1)))
        }
        offer(d, 0, 0x1002, taken = false)
        assert(applyAndCount() == ((0, 0, 0, 1)))

        offer(d, 0, 0x1100)
        d.io.update.bits.rvc_mask.poke(4.U)
        assert(applyAndCount() == ((1, 0, 1, 0)))
        lookup(d)
        d.io.bpu_resp(0).is_rvc.expect(false.B)
        d.io.bpu_resp(0).predicted_pc.expect(0x1100.U)

        offer(d, 0, 0x1200)
        d.io.update.bits.rvc_mask.poke(4.U)
        assert(applyAndCount() == ((0, 1, 1, 0)))
        lookup(d)
        d.io.bpu_resp(0).predicted_pc.expect(0x1200.U)

        offer(d, 0, 0, invalidate = true)
        assert(applyAndCount() == ((1, 0, 1, 0)))
        offer(d, 0, 0, invalidate = true)
        assert(applyAndCount() == ((0, 0, 0, 0)))
        lookup(d)
        d.io.bpu_resp(0).valid.expect(false.B)

        // A different tag with identical offset must establish a fresh entry.
        offer(d, 0, 0x1220, pc = 0x1020)
        assert(applyAndCount() == ((1, 1, 1, 0)))
        lookup(d, 0x1020)
        d.io.bpu_resp(0).predicted_pc.expect(0x1220.U)
      }
    }

    it should s"merge only the selected CFI and preserve known targets in $storage" in {
      test(new L1BTB(L1BTBParams(nSets = 4))) { d =>
        init(d)
        offer(d, 0, 0x1100); accept(d)
        offer(d, 2, 0x1200, meta = 1); accept(d)
        lookup(d)
        for ((slot, target) <- Seq(0 -> 0x1100, 2 -> 0x1200)) {
          d.io.bpu_resp(slot).valid.expect(true.B)
          d.io.bpu_resp(slot).is_br.expect(true.B)
          d.io.bpu_resp(slot).predicted_pc.expect(target.U)
        }
        offer(d, 0, 0x1002, taken = false); accept(d)
        offer(d, 1, 0x1006, taken = false); accept(d)
        lookup(d)
        d.io.bpu_resp(0).predicted_pc.expect(0x1100.U)
        d.io.bpu_resp(1).valid.expect(false.B)
        d.io.bpu_resp(2).predicted_pc.expect(0x1200.U)
        offer(d, 0, 0x8000); accept(d)
        lookup(d)
        d.io.bpu_resp(0).valid.expect(false.B)
        d.io.bpu_resp(2).valid.expect(true.B)
      }
    }

    it should s"serialize queued mutations despite stale ways, flushes and full input in $storage" in {
      test(new L1BTB(L1BTBParams(nSets = 4))) { d =>
        init(d)
        var wait_cycles = 0
        for (i <- 0 until 30) {
          offer(d, 0, 0x1100 + i * 2, meta = i & 1)
          wait_cycles += accept(d)
        }
        assert(wait_cycles > 0, "stream did not exercise queue backpressure")
        d.io.flush.poke(true.B); d.clock.step(); d.io.flush.poke(false.B)
        lookup(d)
        d.io.bpu_resp(0).valid.expect(true.B)
        d.io.bpu_resp(0).predicted_pc.expect((0x1100 + 29 * 2).U)
        offer(d, 0, 0, invalidate = true); accept(d)
        offer(d, 0, 0x1300, meta = 1); accept(d)
        lookup(d)
        d.io.bpu_resp(0).predicted_pc.expect(0x1300.U)
        offer(d, 0, 0x1400); accept(d)
        offer(d, 0, 0, invalidate = true); accept(d)
        lookup(d)
        d.io.bpu_resp(0).valid.expect(false.B)
      }
    }

    it should s"retain a stalled prediction while updating its live SRAM row in $storage" in {
      test(new L1BTB(L1BTBParams(nSets = 4))) { d =>
        init(d)
        offer(d, 0, 0x1100); accept(d); drain(d)
        d.io.bpu_req.s0_valid.poke(true.B)
        d.io.bpu_req.s0_vpc.poke(0x1000.U)
        d.io.stage_fire(0).poke(true.B)
        d.clock.step()
        d.io.stage_fire(0).poke(false.B)
        d.io.bpu_req.s0_valid.poke(false.B)
        offer(d, 0, 0x1200); accept(d); drain(d)
        d.io.stage_fire(1).poke(true.B)
        d.clock.step(); d.io.stage_fire(1).poke(false.B)
        d.io.bpu_resp(0).predicted_pc.expect(0x1100.U)
        lookup(d)
        d.io.bpu_resp(0).predicted_pc.expect(0x1200.U)
      }
    }
  }
}
