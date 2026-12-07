package superscalar.frontend.BPU

import chisel3._
import chiseltest._
import org.chipsalliance.cde.config.Parameters
import org.scalatest.flatspec.AnyFlatSpec
import superscalar.common._

class GShareAddressTest extends AnyFlatSpec with ChiselScalatestTester {
  behavior of "GShare prediction addressing"

  for (storage <- Seq(StorageType.Reg, StorageType.Sram)) {
    it should s"read the PC/history hash rather than idle update metadata in $storage mode" in {
      implicit val p: Parameters = Parameters.empty.alterPartial {
        case SSCoreParamsKey => SSCoreParams(storageType = storage, bpuGShareSize = 8)
      }
      test(new GShare) { dut =>
        val banks = p(SSCoreParamsKey).bankWidth
        val slot = 2
        dut.io.req.valid.poke(false.B)
        dut.io.req.bits.pc.poke(0.U)
        dut.io.req.bits.ghr.poke(0.U)
        dut.io.ghr.poke(0.U)
        dut.io.flush.poke(false.B)
        dut.io.stage_fire.foreach(_.poke(false.B))
        dut.io.update.valid.poke(false.B)
        dut.io.update.bits.pc.poke(0.U)
        dut.io.update.bits.ghr.poke(0.U)
        dut.io.update.bits.taken.poke(false.B)
        dut.io.update.bits.slot_idx.poke(0.U)
        dut.io.update.bits.meta.poke(0.U)
        dut.clock.step(10)
        dut.io.doing_reset.expect(false.B)

        // Row 5, slot 2 becomes strongly taken. Row 0 remains not taken.
        // GShareMeta packs index above the vector of two-bit counters.
        val oldMeta = (BigInt(5) << (2 * banks)) | (BigInt(2) << (2 * slot))
        dut.io.update.valid.poke(true.B)
        dut.io.update.bits.meta.poke(oldMeta.U)
        dut.io.update.bits.slot_idx.poke(slot.U)
        dut.io.update.bits.taken.poke(true.B)
        dut.clock.step()
        dut.io.update.valid.poke(false.B)
        // An idle update must have no influence on the prediction address.
        dut.io.update.bits.meta.poke(0.U)

        def predict(fetchIndex: Int, history: Int, expectedTaken: Boolean): Unit = {
          val pc = fetchIndex * p(SSCoreParamsKey).fetchBytes
          dut.io.req.valid.poke(true.B)
          dut.io.req.bits.pc.poke(pc.U)
          dut.io.req.bits.ghr.poke(history.U)
          dut.io.ghr.poke(history.U)
          dut.io.stage_fire(0).poke(true.B)
          dut.io.stage_fire(1).poke(false.B)
          dut.clock.step()
          dut.io.req.valid.poke(false.B)
          dut.io.stage_fire(0).poke(false.B)
          dut.io.stage_fire(1).poke(true.B)
          dut.clock.step()
          dut.io.resp.valid.expect(true.B)
          dut.io.resp.pc.expect(pc.U)
          dut.io.resp.ghr.expect(history.U)
          dut.io.resp.preds(slot).taken.expect(expectedTaken.B)
          dut.io.stage_fire(1).poke(false.B)
          dut.io.stage_fire(2).poke(true.B)
          dut.clock.step()
          dut.io.resp.valid.expect(false.B)
          dut.io.stage_fire(2).poke(false.B)
        }

        predict(fetchIndex = 5, history = 0, expectedTaken = true)
        predict(fetchIndex = 7, history = 2, expectedTaken = true)
        predict(fetchIndex = 2, history = 1, expectedTaken = false)
      }
    }
  }

  for (storage <- Seq(StorageType.Reg, StorageType.Sram)) {
    it should s"deliver the previous lookup while the next cycle writes training data in $storage mode" in {
      implicit val p: Parameters = Parameters.empty.alterPartial {
        case SSCoreParamsKey => SSCoreParams(storageType = storage, bpuGShareSize = 8)
      }
      test(new GShare) { dut =>
        val slot = 2
        val meta = BigInt(3) << (2 * slot)
        dut.io.req.valid.poke(false.B)
        dut.io.req.bits.pc.poke(0.U)
        dut.io.req.bits.ghr.poke(0.U)
        dut.io.ghr.poke(0.U)
        dut.io.flush.poke(false.B)
        dut.io.stage_fire.foreach(_.poke(false.B))
        dut.io.update.valid.poke(false.B)
        dut.io.update.bits.meta.poke(0.U)
        dut.io.update.bits.slot_idx.poke(0.U)
        dut.io.update.bits.taken.poke(false.B)
        dut.clock.step(10)

        // Initialize row zero/slot two to strongly taken.
        dut.io.update.valid.poke(true.B)
        dut.io.update.bits.meta.poke(meta.U)
        dut.io.update.bits.slot_idx.poke(slot.U)
        dut.io.update.bits.taken.poke(true.B)
        dut.clock.step()
        dut.io.update.valid.poke(false.B)

        // Read one cycle before the aligned training write. The outstanding
        // response must use the data captured by this read, even as the SRAM
        // port writes the same row to update the counter.
        dut.io.req.valid.poke(true.B)
        dut.io.req.bits.pc.poke(0.U)
        dut.io.stage_fire(0).poke(true.B)
        dut.clock.step()
        dut.io.req.valid.poke(false.B)
        dut.io.stage_fire(0).poke(false.B)
        dut.io.stage_fire(1).poke(true.B)
        dut.io.update.valid.poke(true.B)
        dut.io.update.bits.meta.poke(meta.U)
        dut.io.update.bits.slot_idx.poke(slot.U)
        dut.io.update.bits.taken.poke(true.B)
        dut.clock.step()
        dut.io.update.valid.poke(false.B)
        dut.io.stage_fire(1).poke(false.B)
        dut.io.resp.valid.expect(true.B)
        dut.io.resp.preds(slot).taken.expect(true.B)
        dut.io.stage_fire(2).poke(true.B)
        dut.clock.step()
        dut.io.resp.valid.expect(false.B)
      }
    }
  }

  for (storage <- Seq(StorageType.Reg, StorageType.Sram)) {
    it should s"forward consecutive updates to the same PHT row in $storage mode" in {
      implicit val p: Parameters = Parameters.empty.alterPartial {
        case SSCoreParamsKey => SSCoreParams(storageType = storage, bpuGShareSize = 8)
      }
      test(new GShare) { dut =>
        val slot = 2
        val staleMeta = BigInt(0) // row zero, every counter initially strongly not taken

        dut.io.req.valid.poke(false.B)
        dut.io.req.bits.pc.poke(0.U)
        dut.io.req.bits.ghr.poke(0.U)
        dut.io.ghr.poke(0.U)
        dut.io.flush.poke(false.B)
        dut.io.stage_fire.foreach(_.poke(false.B))
        dut.io.update.valid.poke(false.B)
        dut.io.update.bits.meta.poke(0.U)
        dut.io.update.bits.slot_idx.poke(0.U)
        dut.io.update.bits.taken.poke(false.B)
        dut.clock.step(10)
        dut.io.doing_reset.expect(false.B)

        // Both updates use the same old snapshot. Without a write bypass,
        // update two writes counter 1 again instead of advancing it to 2.
        for (_ <- 0 until 2) {
          dut.io.update.valid.poke(true.B)
          dut.io.update.bits.meta.poke(staleMeta.U)
          dut.io.update.bits.slot_idx.poke(slot.U)
          dut.io.update.bits.taken.poke(true.B)
          dut.clock.step()
        }
        dut.io.update.valid.poke(false.B)

        // Row zero / slot two must now be weakly taken (counter 2).
        dut.io.req.valid.poke(true.B)
        dut.io.req.bits.pc.poke(0.U)
        dut.io.req.bits.ghr.poke(0.U)
        dut.io.stage_fire(0).poke(true.B)
        dut.clock.step()
        dut.io.req.valid.poke(false.B)
        dut.io.stage_fire(0).poke(false.B)
        dut.io.stage_fire(1).poke(true.B)
        dut.clock.step()
        dut.io.resp.valid.expect(true.B)
        dut.io.resp.preds(slot).taken.expect(true.B)
      }
    }
  }
}
