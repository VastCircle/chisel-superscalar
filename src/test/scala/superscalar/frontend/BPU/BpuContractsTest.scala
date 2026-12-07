package superscalar.frontend.BPU

import chisel3._
import chiseltest._
import org.chipsalliance.cde.config.Parameters
import org.scalatest.flatspec.AnyFlatSpec
import superscalar.common._

class BpuContractsTest extends AnyFlatSpec with ChiselScalatestTester {
  private def clear(data: Data): Unit = data match {
    case x if chisel3.reflect.DataMirror.directionOf(x) == ActualDirection.Output => ()
    case x: Bool => x.poke(false.B)
    case x: UInt => x.poke(0.U)
    case x: SInt => x.poke(0.S)
    case x: Record => x.elements.values.foreach(clear)
    case x: Vec[_] => x.foreach(clear)
  }

  private def config(storage: StorageType): Parameters = Parameters.empty.alterPartial {
    case SSCoreParamsKey => SSCoreParams(storageType = storage, bpuGShareSize = 8,
      enableDifftest = false)
  }

  private def trainL1(dut: L1BTB, pc: Int, slot: Int, target: Int,
    meta: BigInt = 0, jal: Boolean = false): Unit = {
    dut.io.stage_fire.foreach(_.poke(false.B))
    dut.io.bpu_req.s0_valid.poke(false.B)
    clear(dut.io.update)
    dut.io.update.valid.poke(true.B)
    dut.io.update.bits.pc.poke(pc.U)
    dut.io.update.bits.target.poke(target.U)
    dut.io.update.bits.br_mask.poke((if (jal) 0 else 1 << slot).U)
    dut.io.update.bits.cfi_idx.valid.poke(true.B)
    dut.io.update.bits.cfi_idx.bits.poke(slot.U)
    dut.io.update.bits.cfi_taken.poke(true.B)
    dut.io.update.bits.cfi_is_br.poke((!jal).B)
    dut.io.update.bits.cfi_is_jal.poke(jal.B)
    dut.io.update.bits.is_commit_update.poke(true.B)
    dut.io.update.bits.meta.poke(meta.U)
    dut.clock.step()
    dut.io.update.valid.poke(false.B)
    dut.clock.step(2)
  }

  private def lookupL1(dut: L1BTB, pc: Int, hold: Int = 0): BigInt = {
    var invalidationWait = 0
    while (dut.io.invalidation_busy.peek().litToBoolean && invalidationWait < 8) {
      dut.clock.step()
      invalidationWait += 1
    }
    assert(!dut.io.invalidation_busy.peek().litToBoolean,
      "L1BTB invalidation did not drain before the next lookup")
    dut.io.stage_fire(2).poke(true.B)
    dut.io.stage_fire(0).poke(true.B)
    dut.io.stage_fire(1).poke(false.B)
    dut.io.bpu_req.s0_valid.poke(true.B)
    dut.io.bpu_req.s0_vpc.poke(pc.U)
    dut.clock.step()
    dut.io.stage_fire(0).poke(false.B)
    dut.io.bpu_req.s0_valid.poke(false.B)
    if (hold > 0) dut.clock.step(hold)
    dut.io.stage_fire(1).poke(true.B)
    dut.clock.step()
    dut.io.stage_fire(1).poke(false.B)
    dut.io.stage_fire(2).poke(false.B)
    dut.io.meta.peek().litValue
  }

  private def trainMicro(dut: MicroBTB, slot: Int, target: Int,
    mask: Int, taken: Boolean = true): Unit = {
    clear(dut.io.update)
    dut.io.update.valid.poke(true.B)
    dut.io.update.bits.pc.poke(0x1000.U)
    dut.io.update.bits.target.poke(target.U)
    dut.io.update.bits.br_mask.poke(mask.U)
    dut.io.update.bits.cfi_idx.valid.poke(true.B)
    dut.io.update.bits.cfi_idx.bits.poke(slot.U)
    dut.io.update.bits.cfi_is_br.poke(true.B)
    dut.io.update.bits.cfi_taken.poke(taken.B)
    dut.io.update.bits.is_commit_update.poke(true.B)
    dut.clock.step()
    dut.io.update.valid.poke(false.B)
    dut.clock.step(2)
  }

  behavior of "BPU response and training contracts"

  for (storage <- Seq(StorageType.Reg, StorageType.Sram)) {
    it should s"allocate the second cold tag to an empty way in $storage" in {
      implicit val p: Parameters = config(storage)
      test(new L1BTB(L1BTBParams(nSets = 4))) { dut =>
        clear(dut.io.bpu_req)
        clear(dut.io.update)
        clear(dut.io.stage_fire)
        dut.io.flush.poke(false.B)
        dut.clock.step(8)
        val first = lookupL1(dut, 0x1000)
        trainL1(dut, 0x1000, 0, 0x1100, first)
        val second = lookupL1(dut, 0x1020)
        assert((first & 1) != (second & 1), "an empty way must be used before replacement")
        trainL1(dut, 0x1020, 0, 0x1120, second)
        lookupL1(dut, 0x1000)
        dut.io.bpu_resp(0).valid.expect(true.B)
        dut.io.bpu_resp(0).predicted_pc.expect(0x1100.U)
        lookupL1(dut, 0x1020)
        dut.io.bpu_resp(0).valid.expect(true.B)
        dut.io.bpu_resp(0).predicted_pc.expect(0x1120.U)
      }
    }

    it should s"select bank targets independently when matching CFIs occupy both ways in $storage" in {
      implicit val p: Parameters = config(storage)
      test(new L1BTB(L1BTBParams(nSets = 4))) { dut =>
        clear(dut.io.bpu_req)
        clear(dut.io.update)
        clear(dut.io.stage_fire)
        dut.io.flush.poke(false.B)
        dut.clock.step(8)
        trainL1(dut, 0x1000, 0, 0x1100, meta = 0)
        trainL1(dut, 0x1020, 0, 0x1220, meta = 1)
        trainL1(dut, 0x1000, 2, 0x1300, meta = 1)
        lookupL1(dut, 0x1000)
        dut.io.bpu_resp(0).valid.expect(true.B)
        dut.io.bpu_resp(0).predicted_pc.expect(0x1100.U)
        dut.io.bpu_resp(2).valid.expect(true.B)
        dut.io.bpu_resp(2).predicted_pc.expect(0x1300.U)
      }
    }

    it should s"decline an unrepresentable L1 target without deleting the other CFI in $storage" in {
      implicit val p: Parameters = config(storage)
      test(new L1BTB(L1BTBParams(nSets = 4))) { dut =>
        clear(dut.io.bpu_req)
        clear(dut.io.update)
        clear(dut.io.stage_fire)
        dut.io.flush.poke(false.B)
        dut.clock.step(8)
        trainL1(dut, 0x1000, 0, 0x1100, jal = true)
        trainL1(dut, 0x1000, 2, 0x4000, jal = true)
        lookupL1(dut, 0x1000)
        dut.io.bpu_resp(0).valid.expect(true.B)
        dut.io.bpu_resp(0).predicted_pc.expect(0x1100.U)
        dut.io.bpu_resp(2).valid.expect(false.B)
      }
    }

    for (startPc <- Seq(0x1000, 0x1004)) {
      it should s"keep priority, target and metadata stable across FTQ stalls at $startPc in $storage" in {
        implicit val p: Parameters = config(storage)
        test(new BPU) { dut =>
          clear(dut.io.from_ftq)
          dut.io.start.poke(false.B)
          dut.io.init_pc.poke(startPc.U)
          dut.io.to_ftq.s1.ready.poke(true.B)
          dut.io.to_ftq.s2.ready.poke(true.B)
          dut.clock.step(260)
          val update = dut.io.from_ftq.update
          for (slot <- Seq(0, 2)) {
            clear(update)
            update.valid.poke(true.B)
            update.bits.pc.poke(0x1000.U)
            update.bits.actual_target.poke((if (slot == 0) 0x1100 else 0x1200).U)
            update.bits.cfi_idx.valid.poke(true.B)
            update.bits.cfi_idx.bits.poke(slot.U)
            update.bits.cfi_is_br.poke((slot == 0).B)
            update.bits.cfi_is_jal.poke((slot == 2).B)
            update.bits.br_mask.poke((if (slot == 0) 1 else 0).U)
            update.bits.cfi_taken.poke(true.B)
            update.bits.is_commit_update.poke(true.B)
            update.bits.stage2_meta.poke((BigInt(3) << 16).U)
            dut.clock.step()
            update.valid.poke(false.B)
            dut.clock.step(3)
          }
          dut.io.from_ftq.redirect.valid.poke(true.B)
          dut.io.from_ftq.redirect.bits.target.poke(startPc.U)
          dut.io.from_ftq.redirect.bits.cfi_type.poke(CFI_JAL)
          dut.clock.step()
          dut.io.from_ftq.redirect.valid.poke(false.B)
          dut.io.to_ftq.s1.ready.poke(false.B)
          dut.io.start.poke(true.B)
          dut.clock.step()
          val expectedSlot = if (startPc == 0x1000) 0 else 2
          val expectedTarget = if (expectedSlot == 0) 0x1100 else 0x1200
          val s1 = dut.io.to_ftq.s1.bits.stage1_pred.bits
          val meta1 = dut.io.to_ftq.s1.bits.stage1_meta.peek().litValue
          for (_ <- 0 until 4) {
            dut.io.to_ftq.s1.valid.expect(true.B)
            s1.pc.expect(startPc.U)
            s1.taken.expect(true.B)
            s1.cfi_idx.bits.expect(expectedSlot.U)
            s1.predicted_pc.expect(expectedTarget.U)
            dut.io.to_ftq.s1.bits.stage1_meta.expect(meta1.U)
            dut.clock.step()
          }
          dut.io.to_ftq.s2.ready.poke(false.B)
          dut.io.to_ftq.s1.ready.poke(true.B)
          dut.clock.step()
          val s2 = dut.io.to_ftq.s2.bits.stage2_pred.bits
          val meta2 = dut.io.to_ftq.s2.bits.stage2_meta.peek().litValue
          for (_ <- 0 until 4) {
            dut.io.to_ftq.s2.valid.expect(true.B)
            s2.pc.expect(startPc.U)
            s2.taken.expect(true.B)
            s2.cfi_idx.bits.expect(expectedSlot.U)
            s2.predicted_pc.expect(expectedTarget.U)
            s2.redirect.expect(false.B)
            dut.io.to_ftq.s2.bits.stage2_meta.expect(meta2.U)
            dut.clock.step()
          }
          dut.io.to_ftq.s2.ready.poke(true.B)
          dut.clock.step()
        }
      }
    }

    it should s"leave conditional direction counters unchanged by JAL training in $storage" in {
      implicit val p: Parameters = config(storage)
      test(new GShareWrapper) { dut =>
        clear(dut.io.req)
        clear(dut.io.update)
        clear(dut.io.stage_fire)
        dut.io.flush.poke(false.B)
        dut.clock.step(12)
        dut.io.update.valid.poke(true.B)
        dut.io.update.bits.cfi_idx.valid.poke(true.B)
        dut.io.update.bits.cfi_idx.bits.poke(1.U)
        dut.io.update.bits.cfi_is_jal.poke(true.B)
        dut.io.update.bits.cfi_taken.poke(true.B)
        dut.io.update.bits.is_commit_update.poke(true.B)
        dut.io.update.bits.meta.poke(BigInt(3 << 2).U)
        dut.clock.step()
        dut.io.update.valid.poke(false.B)
        dut.clock.step(2)
        dut.io.req.valid.poke(true.B)
        dut.io.stage_fire(0).poke(true.B)
        dut.clock.step()
        dut.io.req.valid.poke(false.B)
        dut.io.stage_fire(0).poke(false.B)
        dut.io.stage_fire(1).poke(true.B)
        dut.clock.step()
        dut.io.resp.preds(1).valid.expect(true.B)
        dut.io.resp.preds(1).taken.expect(false.B)
      }
    }

    it should s"retain two CFIs trained with the same old miss metadata in $storage" in {
      implicit val p: Parameters = config(storage)
      test(new L1BTB(L1BTBParams(nSets = 4))) { dut =>
        clear(dut.io.bpu_req)
        clear(dut.io.update)
        clear(dut.io.stage_fire)
        dut.io.flush.poke(false.B)
        dut.clock.step(8)
        val oldMiss = lookupL1(dut, 0x1000)
        trainL1(dut, 0x1000, 0, 0x1100, oldMiss)
        trainL1(dut, 0x1000, 2, 0x1200, oldMiss)
        lookupL1(dut, 0x1000)
        dut.io.bpu_resp(0).valid.expect(true.B)
        dut.io.bpu_resp(0).predicted_pc.expect(0x1100.U)
        dut.io.bpu_resp(2).valid.expect(true.B)
        dut.io.bpu_resp(2).predicted_pc.expect(0x1200.U)
      }
    }

    it should s"filter each bank tag after stale hit metadata is trained in $storage" in {
      implicit val p: Parameters = config(storage)
      test(new L1BTB(L1BTBParams(nSets = 4))) { dut =>
        clear(dut.io.bpu_req)
        clear(dut.io.update)
        clear(dut.io.stage_fire)
        dut.io.flush.poke(false.B)
        dut.clock.step(8)
        trainL1(dut, 0x1000, 0, 0x1100)
        val oldHit = lookupL1(dut, 0x1000)
        // These PCs collide in the same set; update a different bank with a
        // different tag before the original prediction's training arrives.
        trainL1(dut, 0x1020, 2, 0x1220)
        trainL1(dut, 0x1000, 0, 0x1300, oldHit)
        lookupL1(dut, 0x1000)
        dut.io.bpu_resp(0).valid.expect(true.B)
        dut.io.bpu_resp(0).predicted_pc.expect(0x1300.U)
        dut.io.bpu_resp(2).valid.expect(false.B)
        lookupL1(dut, 0x1020)
        dut.io.bpu_resp(0).valid.expect(false.B)
        dut.io.bpu_resp(2).valid.expect(true.B)
        dut.io.bpu_resp(2).predicted_pc.expect(0x1220.U)
      }
    }

    it should s"hold L1 payload through S1 and S2 stalls and discard it on flush in $storage" in {
      implicit val p: Parameters = config(storage)
      test(new L1BTB(L1BTBParams(nSets = 4))) { dut =>
        clear(dut.io.bpu_req)
        clear(dut.io.update)
        clear(dut.io.stage_fire)
        dut.io.flush.poke(false.B)
        dut.clock.step(8)
        trainL1(dut, 0x1000, 1, 0x1100, jal = true)
        val meta = lookupL1(dut, 0x1000, hold = 4)
        for (_ <- 0 until 4) {
          dut.io.bpu_resp(1).valid.expect(true.B)
          dut.io.bpu_resp(1).is_jal.expect(true.B)
          dut.io.bpu_resp(1).taken.expect(true.B)
          dut.io.bpu_resp(1).predicted_pc.expect(0x1100.U)
          dut.io.meta.expect(meta.U)
          dut.clock.step()
        }
        dut.io.flush.poke(true.B)
        dut.clock.step()
        dut.io.flush.poke(false.B)
        dut.io.bpu_resp(1).valid.expect(false.B)
        dut.io.meta.expect(0.U)
        dut.clock.step(3)
        dut.io.bpu_resp(1).valid.expect(false.B)
      }
    }

    it should s"reconstruct an aligned L1 target for a middle-of-block request in $storage" in {
      implicit val p: Parameters = config(storage)
      test(new L1BTB(L1BTBParams(nSets = 4))) { dut =>
        clear(dut.io.bpu_req)
        clear(dut.io.update)
        clear(dut.io.stage_fire)
        dut.io.flush.poke(false.B)
        dut.clock.step(8)
        trainL1(dut, 0x1000, 2, 0x1100, jal = true)
        lookupL1(dut, 0x1004)
        dut.io.bpu_resp(2).valid.expect(true.B)
        dut.io.bpu_resp(2).predicted_pc.expect(0x1100.U)
      }
    }

    it should s"preserve GShare response and metadata until S2 consumes them in $storage" in {
      implicit val p: Parameters = config(storage)
      test(new GShare) { dut =>
        clear(dut.io.req)
        clear(dut.io.update)
        clear(dut.io.stage_fire)
        dut.io.ghr.poke(0.U)
        dut.io.flush.poke(false.B)
        dut.clock.step(12)
        val oldMeta = (BigInt(5) << 8) | BigInt(2 << 2)
        dut.io.update.valid.poke(true.B)
        dut.io.update.bits.meta.poke(oldMeta.U)
        dut.io.update.bits.slot_idx.poke(1.U)
        dut.io.update.bits.taken.poke(true.B)
        dut.clock.step()
        dut.io.update.valid.poke(false.B)
        dut.io.req.valid.poke(true.B)
        dut.io.req.bits.pc.poke(0x1028.U)
        dut.io.req.bits.ghr.poke(0.U)
        dut.io.stage_fire(0).poke(true.B)
        dut.clock.step()
        dut.io.req.valid.poke(false.B)
        dut.io.stage_fire(0).poke(false.B)
        dut.clock.step(4)
        dut.io.stage_fire(1).poke(true.B)
        dut.clock.step()
        dut.io.stage_fire(1).poke(false.B)
        val meta = dut.io.meta.peek().litValue
        for (_ <- 0 until 4) {
          dut.io.resp.valid.expect(true.B)
          dut.io.resp.pc.expect(0x1028.U)
          dut.io.resp.preds(1).taken.expect(true.B)
          dut.io.meta.expect(meta.U)
          dut.clock.step()
        }
        dut.io.stage_fire(2).poke(true.B)
        dut.clock.step()
        dut.io.resp.valid.expect(false.B)
      }
    }
  }

  it should "initialize each new uBTB branch independently and preserve unrelated counters" in {
    implicit val p: Parameters = config(StorageType.Reg)
    test(new MicroBTB(MicroBTBParams())) { dut =>
      clear(dut.io.bpu_req)
      clear(dut.io.update)
      clear(dut.io.stage_fire)
      dut.io.flush.poke(false.B)
      trainMicro(dut, 0, 0x1100, 1)
      trainMicro(dut, 2, 0x1200, 4)
      dut.io.bpu_req.s0_valid.poke(true.B)
      dut.io.bpu_req.s0_vpc.poke(0x1000.U)
      dut.io.stage_fire(0).poke(true.B)
      dut.clock.step()
      dut.io.bpu_resp(0).taken.expect(true.B)
      dut.io.bpu_resp(2).taken.expect(true.B)
      dut.io.stage_fire(0).poke(false.B)
      dut.io.stage_fire(1).poke(true.B)
      dut.io.bpu_req.s0_valid.poke(false.B)
      dut.clock.step()
      dut.io.stage_fire(1).poke(false.B)
      for (_ <- 0 until 4) trainMicro(dut, 2, 0x1200, 4, taken = false)
      dut.io.bpu_req.s0_valid.poke(true.B)
      dut.io.stage_fire(0).poke(true.B)
      dut.clock.step()
      dut.io.bpu_resp(0).taken.expect(true.B)
      dut.io.bpu_resp(0).predicted_pc.expect(0x1100.U)
      dut.io.bpu_resp(2).taken.expect(false.B)
      assert((dut.io.meta.peek().litValue & 3) == 3, "other-bank training changed counter zero")
    }
  }

  it should "update only the selected uBTB target when a mask mentions several branches" in {
    implicit val p: Parameters = config(StorageType.Reg)
    test(new MicroBTB(MicroBTBParams())) { dut =>
      clear(dut.io.bpu_req)
      clear(dut.io.update)
      clear(dut.io.stage_fire)
      dut.io.flush.poke(false.B)
      trainMicro(dut, 0, 0x1100, 1)
      trainMicro(dut, 2, 0x1200, 5)
      dut.io.bpu_req.s0_valid.poke(true.B)
      dut.io.bpu_req.s0_vpc.poke(0x1000.U)
      dut.io.stage_fire(0).poke(true.B)
      dut.clock.step()
      dut.io.bpu_resp(0).valid.expect(true.B)
      dut.io.bpu_resp(0).predicted_pc.expect(0x1100.U)
      dut.io.bpu_resp(2).valid.expect(true.B)
      dut.io.bpu_resp(2).predicted_pc.expect(0x1200.U)
    }
  }

  it should "invalidate only the false-hit bank in the uBTB" in {
    implicit val p: Parameters = config(StorageType.Reg)
    test(new MicroBTB(MicroBTBParams())) { dut =>
      clear(dut.io.bpu_req)
      clear(dut.io.update)
      clear(dut.io.stage_fire)
      dut.io.flush.poke(false.B)
      trainMicro(dut, 1, 0x1100, 2)

      dut.io.bpu_req.s0_valid.poke(true.B)
      dut.io.bpu_req.s0_vpc.poke(0x1000.U)
      dut.io.stage_fire(0).poke(true.B)
      dut.clock.step()
      dut.io.bpu_resp(1).valid.expect(true.B)
      dut.io.stage_fire(0).poke(false.B)
      dut.io.bpu_req.s0_valid.poke(false.B)
      dut.io.flush.poke(true.B)
      dut.clock.step()
      dut.io.flush.poke(false.B)

      dut.io.update.valid.poke(true.B)
      dut.io.update.bits.pc.poke(0x1000.U)
      dut.io.update.bits.cfi_idx.valid.poke(true.B)
      dut.io.update.bits.cfi_idx.bits.poke(1.U)
      dut.io.update.bits.invalidate.poke(true.B)
      dut.io.update.bits.is_commit_update.poke(false.B)
      dut.clock.step()
      dut.io.update.valid.poke(false.B)
      dut.io.update.bits.invalidate.poke(false.B)
      dut.clock.step(2)

      dut.io.bpu_req.s0_valid.poke(true.B)
      dut.io.stage_fire(0).poke(true.B)
      dut.clock.step()
      dut.io.bpu_resp(1).valid.expect(false.B)
    }
  }

  for (storage <- Seq(StorageType.Reg, StorageType.Sram)) {
    it should s"find the current L1BTB way by tag before invalidating in $storage" in {
      implicit val p: Parameters = config(storage)
      test(new L1BTB(L1BTBParams(nSets = 4))) { dut =>
        clear(dut.io.bpu_req)
        clear(dut.io.update)
        clear(dut.io.stage_fire)
        dut.io.flush.poke(false.B)
        dut.clock.step(8)

        val firstWay = lookupL1(dut, 0x1000)
        trainL1(dut, 0x1000, 1, 0x1100, meta = firstWay, jal = true)
        val sameBlockWay = lookupL1(dut, 0x1000)
        trainL1(dut, 0x1000, 2, 0x1200, meta = sameBlockWay, jal = true)
        val collidingSetWay = lookupL1(dut, 0x1040)
        trainL1(dut, 0x1040, 1, 0x1140, meta = collidingSetWay, jal = true)

        lookupL1(dut, 0x1000)
        dut.io.bpu_resp(1).valid.expect(true.B)
        dut.io.bpu_resp(2).valid.expect(true.B)
        lookupL1(dut, 0x1040)
        dut.io.bpu_resp(1).valid.expect(true.B)

        dut.io.stage_fire.foreach(_.poke(false.B))
        dut.io.bpu_req.s0_valid.poke(false.B)
        clear(dut.io.update)
        dut.io.update.valid.poke(true.B)
        dut.io.update.bits.pc.poke(0x1000.U)
        dut.io.update.bits.cfi_idx.valid.poke(true.B)
        dut.io.update.bits.cfi_idx.bits.poke(1.U)
        // Deliberately supply the other same-set way. The invalidation must
        // find the live row from its tag instead of trusting this old hint.
        dut.io.update.bits.meta.poke(1.U)
        dut.io.update.bits.invalidate.poke(true.B)
        dut.clock.step(3)
        dut.io.update.valid.poke(false.B)
        dut.clock.step()

        lookupL1(dut, 0x1000)
        dut.io.bpu_resp(1).valid.expect(false.B)
        dut.io.bpu_resp(2).valid.expect(true.B)
        lookupL1(dut, 0x1040)
        dut.io.bpu_resp(1).valid.expect(true.B)
      }
    }

    it should s"retry L1BTB invalidation if commit replaces the row after lookup in $storage" in {
      implicit val p: Parameters = config(storage)
      test(new L1BTB(L1BTBParams(nSets = 4))) { dut =>
        clear(dut.io.bpu_req)
        clear(dut.io.update)
        clear(dut.io.stage_fire)
        dut.io.flush.poke(false.B)
        dut.clock.step(8)

        val oldWay = lookupL1(dut, 0x1000)
        trainL1(dut, 0x1000, 1, 0x1100, meta = oldWay, jal = true)

        clear(dut.io.update)
        dut.io.update.valid.poke(true.B)
        dut.io.update.bits.pc.poke(0x1000.U)
        dut.io.update.bits.cfi_idx.valid.poke(true.B)
        dut.io.update.bits.cfi_idx.bits.poke(1.U)
        dut.io.update.bits.meta.poke((oldWay ^ 1).U)
        dut.io.update.bits.invalidate.poke(true.B)
        dut.clock.step() // capture invalidation request
        dut.io.update.valid.poke(false.B)
        dut.clock.step() // enqueue request
        dut.clock.step() // read the current set

        // A commit update arrives after the tag read but before the metadata
        // write. It replaces the old way with a different tag in the same set.
        clear(dut.io.update)
        dut.io.update.valid.poke(true.B)
        dut.io.update.bits.pc.poke(0x1080.U)
        dut.io.update.bits.target.poke(0x1180.U)
        dut.io.update.bits.cfi_idx.valid.poke(true.B)
        dut.io.update.bits.cfi_idx.bits.poke(1.U)
        dut.io.update.bits.cfi_taken.poke(true.B)
        dut.io.update.bits.cfi_is_jal.poke(true.B)
        dut.io.update.bits.is_commit_update.poke(true.B)
        dut.io.update.bits.meta.poke(oldWay.U)
        dut.clock.step() // compare old read and capture the commit update
        dut.io.update.valid.poke(false.B)
        dut.clock.step() // commit replaces the row; invalidation must retry
        dut.clock.step(2) // retry reads the replacement tag and does not clear it

        lookupL1(dut, 0x1000)
        dut.io.bpu_resp(1).valid.expect(false.B)
        lookupL1(dut, 0x1080)
        dut.io.bpu_resp(1).valid.expect(true.B)
        dut.io.bpu_resp(1).predicted_pc.expect(0x1180.U)
      }
    }
  }

  it should "keep a uBTB prediction stable while training changes the live table" in {
    implicit val p: Parameters = config(StorageType.Reg)
    test(new MicroBTB(MicroBTBParams())) { dut =>
      clear(dut.io.bpu_req)
      clear(dut.io.update)
      clear(dut.io.stage_fire)
      dut.io.flush.poke(false.B)
      def train(target: Int): Unit = {
        dut.io.update.valid.poke(true.B)
        dut.io.update.bits.pc.poke(0x1000.U)
        dut.io.update.bits.target.poke(target.U)
        dut.io.update.bits.cfi_idx.valid.poke(true.B)
        dut.io.update.bits.cfi_idx.bits.poke(1.U)
        dut.io.update.bits.cfi_is_jal.poke(true.B)
        dut.io.update.bits.cfi_taken.poke(true.B)
        dut.io.update.bits.is_commit_update.poke(true.B)
        dut.clock.step()
        dut.io.update.valid.poke(false.B)
        dut.clock.step(2)
      }
      train(0x1100)
      dut.io.bpu_req.s0_valid.poke(true.B)
      dut.io.bpu_req.s0_vpc.poke(0x1000.U)
      dut.io.stage_fire(0).poke(true.B)
      dut.clock.step()
      dut.io.stage_fire(0).poke(false.B)
      dut.io.bpu_req.s0_valid.poke(false.B)
      dut.io.bpu_resp(1).predicted_pc.expect(0x1100.U)
      train(0x1200)
      dut.io.bpu_resp(1).valid.expect(true.B)
      dut.io.bpu_resp(1).predicted_pc.expect(0x1100.U)
      dut.io.flush.poke(true.B)
      dut.clock.step()
      dut.io.bpu_resp(1).valid.expect(false.B)
    }
  }

  it should "not shift a trained uBTB target by the request's parcel offset" in {
    implicit val p: Parameters = config(StorageType.Reg)
    test(new MicroBTB(MicroBTBParams())) { dut =>
      clear(dut.io.bpu_req)
      clear(dut.io.update)
      clear(dut.io.stage_fire)
      dut.io.flush.poke(false.B)
      dut.io.update.valid.poke(true.B)
      dut.io.update.bits.pc.poke(0x1000.U)
      dut.io.update.bits.target.poke(0x1100.U)
      dut.io.update.bits.cfi_idx.valid.poke(true.B)
      dut.io.update.bits.cfi_idx.bits.poke(2.U)
      dut.io.update.bits.cfi_is_jal.poke(true.B)
      dut.io.update.bits.cfi_taken.poke(true.B)
      dut.io.update.bits.is_commit_update.poke(true.B)
      dut.clock.step()
      dut.io.update.valid.poke(false.B)
      dut.clock.step(2)
      dut.io.bpu_req.s0_valid.poke(true.B)
      dut.io.bpu_req.s0_vpc.poke(0x1004.U)
      dut.io.stage_fire(0).poke(true.B)
      dut.clock.step()
      dut.io.bpu_resp(2).valid.expect(true.B)
      dut.io.bpu_resp(2).predicted_pc.expect(0x1100.U)
    }
  }
}
