package superscalar.lsu

import chisel3._
import chiseltest._
import firrtl2.options.TargetDirAnnotation
import org.chipsalliance.cde.config.Parameters
import org.scalatest.flatspec.AnyFlatSpec
import superscalar.common._

class LoadConflictReplayTest extends AnyFlatSpec with ChiselScalatestTester {
  implicit val p: Parameters = Parameters.empty.alterPartial {
    case SSCoreParamsKey => SSCoreParams(enableDifftest = false)
  }

  private def zero(data: Data): Unit = data match {
    case b: Bool => b.poke(false.B)
    case u: UInt => u.poke(0.U)
    case r: Record => r.elements.values.foreach(zero)
    case v: Vec[_] => v.foreach(zero)
    case other => throw new IllegalArgumentException(s"Unexpected input $other")
  }

  private def init(dut: LoadUnit): Unit = {
    zero(dut.io.mem_req.bits)
    zero(dut.io.replay.bits)
    zero(dut.io.redirect.bits)
    zero(dut.io.rob_head)
    zero(dut.io.tlb.resp)
    zero(dut.io.store_forward.resp.bits)
    zero(dut.io.store_conflict)
    dut.io.mem_req.valid.poke(false.B)
    dut.io.replay.valid.poke(false.B)
    dut.io.redirect.valid.poke(false.B)
    dut.io.tlb.resp.paddr.poke(0x1002.U)
    dut.io.tlb.resp.cacheable.poke(true.B)
    dut.io.dcache.from_dcache.s0_ready.poke(true.B)
    dut.io.dcache.from_dcache.s1_ready.poke(true.B)
    dut.io.dcache.from_dcache.s2_hit.poke(true.B)
    dut.io.dcache.from_dcache.s2_data.poke(BigInt("efefefefefefefef", 16).U)
    dut.io.dcache.from_dcache.s2_miss.poke(false.B)
    dut.io.dcache.from_dcache.s2_mshr_id.poke(0.U)
    dut.io.dcache.from_dcache.s2_replay.poke(false.B)
    dut.io.dcache.from_dcache.s2_data_array_conflict.poke(false.B)
    dut.io.store_forward.req.ready.poke(true.B)
    dut.io.store_forward.resp.valid.poke(false.B)
    dut.io.lq.update.ready.poke(true.B)
    dut.io.write_back.ready.poke(true.B)
    dut.io.uncache.ready.poke(true.B)
    dut.clock.step()
  }

  private def issue(dut: LoadUnit, pc: Int = 0x2b14, sqFlag: Boolean = false, stq_idx: Int = 6): Unit = {
    dut.io.mem_req.bits.vaddr.poke(0x1002.U)
    dut.io.mem_req.bits.uop.pc.poke(pc.U)
    dut.io.mem_req.bits.uop.rob_ptr.value.poke(4.U)
    dut.io.mem_req.bits.uop.mem_size.poke(1.U)
    dut.io.mem_req.bits.uop.stq_ptr.flag.poke(sqFlag.B)
    dut.io.mem_req.bits.uop.stq_ptr.value.poke(stq_idx.U)
    dut.io.mem_req.valid.poke(true.B)
    dut.io.mem_req.ready.expect(true.B)
    dut.clock.step()
    dut.io.mem_req.valid.poke(false.B)
  }

  private def broadcast(dut: LoadUnit, addr: Int = 0x1002, stq_idx: Int = 5): Unit = {
    dut.io.store_conflict(0).valid.poke(true.B)
    dut.io.store_conflict(0).bits.stq_ptr.flag.poke(false.B)
    dut.io.store_conflict(0).bits.stq_ptr.value.poke(stq_idx.U)
    dut.io.store_conflict(0).bits.paddr.poke(addr.U)
    dut.io.store_conflict(0).bits.mask.poke(1.U)
  }

  private def expectReplay(dut: LoadUnit): Unit = {
    dut.io.write_back.valid.expect(false.B)
    dut.io.raw_in_flight.valid.expect(false.B)
    dut.io.lq.update.valid.expect(true.B)
    dut.io.lq.update.bits.success.expect(false.B)
    dut.io.lq.update.bits.need_replay.expect(true.B)
    dut.io.lq.update.bits.replay_case.expect(LoadReplayCauses.storeLoadConflict.U)
  }

  behavior of "Load conflict replay"

  it should "retain an S1 conflict after a one-cycle broadcast disappears during a stall" in {
    test(new LoadUnit) { dut =>
      init(dut)
      issue(dut)
      dut.io.dcache.from_dcache.s1_ready.poke(false.B)
      broadcast(dut)
      dut.clock.step()
      dut.io.store_conflict(0).valid.poke(false.B)
      dut.clock.step(2)
      dut.io.dcache.from_dcache.s1_ready.poke(true.B)
      dut.clock.step(2)
      expectReplay(dut)
    }
  }

  it should "retain an S2 conflict and not overwrite a blocked S3 load" in {
    test(new LoadUnit) { dut =>
      init(dut)
      issue(dut, pc = 0x100)
      dut.clock.step(2)
      dut.io.write_back.ready.poke(false.B)
      dut.io.raw_in_flight.valid.expect(true.B)
      issue(dut)
      dut.clock.step() // second load is now S2, first load is still S3
      broadcast(dut)
      dut.clock.step()
      dut.io.store_conflict(0).valid.poke(false.B)
      dut.clock.step(2)
      dut.io.raw_in_flight.bits.uop.pc.expect(0x100.U)
      dut.io.lq.update.valid.expect(false.B)
      dut.io.write_back.ready.poke(true.B)
      dut.io.write_back.valid.expect(true.B)
      dut.clock.step()
      expectReplay(dut)
      dut.io.lq.update.bits.lq_idx.expect(0.U)
    }
  }

  it should "detect older stores across the SQ pointer wrap" in {
    test(new LoadUnit) { dut =>
      init(dut)
      issue(dut, sqFlag = true, stq_idx = 1)
      broadcast(dut, stq_idx = 7)
      dut.clock.step()
      dut.io.store_conflict(0).valid.poke(false.B)
      dut.clock.step()
      expectReplay(dut)
    }
  }

  it should "preserve a one-cycle DCache replay response while S2 is stalled" in {
    test(new LoadUnit) { dut =>
      init(dut)
      issue(dut, pc = 0x100)
      dut.clock.step(2)
      dut.io.write_back.ready.poke(false.B)
      issue(dut)
      dut.clock.step()
      dut.io.dcache.from_dcache.s2_miss.poke(true.B)
      dut.io.dcache.from_dcache.s2_replay.poke(true.B)
      dut.clock.step()
      dut.io.dcache.from_dcache.s2_miss.poke(false.B)
      dut.io.dcache.from_dcache.s2_replay.poke(false.B)
      dut.clock.step(2)
      dut.io.write_back.ready.poke(true.B)
      dut.clock.step()
      dut.io.write_back.valid.expect(false.B)
      dut.io.lq.update.valid.expect(true.B)
      dut.io.lq.update.bits.need_replay.expect(true.B)
      dut.io.lq.update.bits.replay_case.expect(LoadReplayCauses.mshrBackpressure.U)
    }
  }

  it should "replay a stale DCache hit without writing the returned data back" in {
    test(new LoadUnit) { dut =>
      init(dut)
      issue(dut)
      dut.clock.step() // S1 has advanced and the cache response belongs to S2.
      dut.io.dcache.from_dcache.s2_data.poke(BigInt("7fca5d7f7fc0d2d0", 16).U)
      dut.io.dcache.from_dcache.s2_data_array_conflict.poke(true.B)
      dut.clock.step()
      dut.io.dcache.from_dcache.s2_data_array_conflict.poke(false.B)
      dut.io.write_back.valid.expect(false.B)
      dut.io.raw_in_flight.valid.expect(false.B)
      dut.io.lq.update.valid.expect(true.B)
      dut.io.lq.update.bits.success.expect(false.B)
      dut.io.lq.update.bits.need_replay.expect(true.B)
      dut.io.lq.update.bits.replay_case.expect(LoadReplayCauses.dataArrayConflict.U)
    }
  }

  it should "preserve a data-port conflict while S2 waits for a blocked writeback" in {
    test(new LoadUnit) { dut =>
      init(dut)
      issue(dut, pc = 0x100)
      dut.clock.step(2)
      dut.io.write_back.ready.poke(false.B)
      issue(dut)
      dut.clock.step()
      dut.io.dcache.from_dcache.s2_data_array_conflict.poke(true.B)
      dut.clock.step()
      dut.io.dcache.from_dcache.s2_data_array_conflict.poke(false.B)
      dut.clock.step(2)
      dut.io.write_back.ready.poke(true.B)
      dut.clock.step()
      // Replays only need the LQ sink; they must not wait for writeback.
      dut.io.write_back.ready.poke(false.B)
      dut.io.write_back.valid.expect(false.B)
      dut.io.lq.update.valid.expect(true.B)
      dut.io.lq.update.bits.need_replay.expect(true.B)
      dut.io.lq.update.bits.replay_case.expect(LoadReplayCauses.dataArrayConflict.U)
    }
  }

  for ((name, mask, replay) <- Seq(
    ("full forwarding", 3, false),
    ("partial forwarding", 1, true)
  )) {
    it should s"handle a denied data read with $name" in {
      test(new LoadUnit) { dut =>
        init(dut)
        issue(dut)
        dut.clock.step()
        dut.io.dcache.from_dcache.s2_data_array_conflict.poke(true.B)
        dut.io.store_forward.resp.valid.poke(true.B)
        dut.io.store_forward.resp.bits.hit.poke(true.B)
        dut.io.store_forward.resp.bits.mask.poke(mask.U)
        dut.io.store_forward.resp.bits.data.poke(0x1234.U)
        dut.io.store_forward.resp.bits.data_ready.foreach(_.poke(true.B))
        dut.clock.step()
        dut.io.write_back.valid.expect((!replay).B)
        dut.io.lq.update.valid.expect(true.B)
        dut.io.lq.update.bits.need_replay.expect(replay.B)
        dut.io.lq.update.bits.success.expect((!replay).B)
        if (replay) {
          dut.io.lq.update.bits.replay_case.expect(LoadReplayCauses.dataArrayConflict.U)
        } else {
          dut.io.write_back.bits.data.expect(0x1234.U)
        }
      }
    }
  }

  it should "preserve the first DCache data response while S2 is stalled" in {
    test(new LoadUnit) { dut =>
      init(dut)
      issue(dut, pc = 0x100)
      dut.clock.step(2)
      dut.io.write_back.ready.poke(false.B)
      issue(dut)
      dut.clock.step()
      dut.io.dcache.from_dcache.s2_data.poke(BigInt(0x1234).<<(16).U)
      dut.clock.step()
      dut.io.dcache.from_dcache.s2_data.poke(0.U)
      dut.clock.step(2)
      dut.io.write_back.ready.poke(true.B)
      dut.clock.step()
      dut.io.write_back.valid.expect(true.B)
      dut.io.write_back.bits.data.expect(0x1234.U)
    }
  }

  for ((name, addr, stq_idx) <- Seq(
    ("a younger store", 0x1002, 7),
    ("non-overlapping bytes", 0x1004, 5),
    ("a different physical word", 0x100a, 5)
  )) {
    it should s"not replay for $name" in {
      test(new LoadUnit) { dut =>
        init(dut)
        issue(dut)
        broadcast(dut, addr, stq_idx)
        dut.clock.step()
        dut.io.store_conflict(0).valid.poke(false.B)
        dut.clock.step()
        dut.io.write_back.valid.expect(true.B)
        dut.io.lq.update.bits.success.expect(true.B)
        dut.io.lq.update.bits.need_replay.expect(false.B)
      }
    }
  }

  it should "discard a remembered conflict when the load is flushed" in {
    test(new LoadUnit) { dut =>
      init(dut)
      issue(dut)
      broadcast(dut)
      dut.clock.step()
      dut.io.store_conflict(0).valid.poke(false.B)
      dut.io.redirect.valid.poke(true.B)
      dut.io.redirect.bits.rob_ptr.value.poke(4.U)
      dut.io.redirect.bits.flush_itself.poke(true.B)
      dut.clock.step()
      dut.io.redirect.valid.poke(false.B)
      dut.clock.step()
      dut.io.lq.update.valid.expect(false.B)
      dut.io.write_back.valid.expect(false.B)
      issue(dut)
      dut.clock.step(2)
      dut.io.write_back.valid.expect(true.B)
      dut.io.lq.update.bits.need_replay.expect(false.B)
    }
  }

  for ((name, cacheable, mmio) <- Seq(
    ("cacheable", true, false),
    ("uncached", false, false),
    ("mmio", false, true)
  )) {
    it should s"report a permission-denied $name load without issuing an uncached request" in {
      test(new LoadUnit).withAnnotations(Seq(VerilatorBackendAnnotation,
        TargetDirAnnotation(s"build/lsu-system-20261127/fault-unit-$name"))) { dut =>
        init(dut)
        dut.io.tlb.resp.cacheable.poke(cacheable.B)
        dut.io.tlb.resp.mmio.poke(mmio.B)
        issue(dut)
        dut.clock.step() // Translation has advanced to S2; PMP arrives one cycle later.
        dut.io.tlb.resp.pmp_valid.poke(true.B)
        dut.io.tlb.resp.pmp_exception.poke(true.B)
        dut.io.tlb.resp.pmp_cacheable.poke(cacheable.B)
        dut.io.tlb.resp.pmp_mmio.poke(mmio.B)
        dut.io.dcache.to_dcache.s2_kill.expect(true.B)
        dut.clock.step()
        dut.io.write_back.ready.poke(false.B)
        dut.io.tlb.resp.pmp_valid.poke(false.B)
        dut.io.tlb.resp.pmp_exception.poke(false.B)
        for (_ <- 0 until 3) {
          dut.io.uncache.valid.expect(false.B)
          dut.io.write_back.valid.expect(false.B)
          dut.clock.step()
        }
        dut.io.write_back.ready.poke(true.B)
        dut.io.write_back.valid.expect(true.B)
        dut.io.write_back.bits.exception.expect(true.B)
        dut.io.write_back.bits.exception_vec.expect(5.U)
        dut.io.write_back.bits.is_mmio.expect(false.B)
        dut.io.lq.update.valid.expect(true.B)
        dut.io.lq.update.bits.success.expect(false.B)
        dut.io.lq.update.bits.need_replay.expect(false.B)
        dut.io.uncache.valid.expect(false.B)
        dut.clock.step()
        dut.io.write_back.valid.expect(false.B)
      }
    }
  }
}
