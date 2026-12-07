package superscalar.lsu

import chisel3._
import chiseltest._
import org.chipsalliance.cde.config.Parameters
import org.scalatest.flatspec.AnyFlatSpec
import superscalar.common._

class LoadQueueRAWTest extends AnyFlatSpec with ChiselScalatestTester {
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

  private def init(dut: LoadQueue): Unit = {
    zero(dut.io.allocate)
    zero(dut.io.commit)
    zero(dut.io.raw_in_flight)
    zero(dut.io.redirect)
    zero(dut.io.from_store_queue)
    zero(dut.io.mshr_ready)
    zero(dut.io.tlb_wakeup)
    zero(dut.io.rob_head)
    zero(dut.io.uncache.resp.bits)
    dut.io.uncache.resp.valid.poke(false.B)
    dut.io.update.foreach { update =>
      zero(update.bits)
      update.valid.poke(false.B)
    }
    dut.io.uncache_reqs.foreach { req =>
      zero(req.bits)
      req.valid.poke(false.B)
    }
    dut.io.raw_check.foreach { check =>
      zero(check.check.bits)
      check.check.valid.poke(false.B)
    }
    dut.io.uncache_write_back.foreach(_.ready.poke(true.B))
    dut.io.uncache.req.ready.poke(true.B)
    dut.io.replay.ready.poke(false.B)
    dut.io.debug_snapshot.poke(false.B)
    dut.clock.step()
  }

  private def query(dut: LoadQueue): Unit = {
    dut.io.raw_check(0).check.valid.poke(true.B)
    dut.io.raw_check(0).check.bits.stq_ptr.value.poke(5.U)
    dut.io.raw_check(0).check.bits.paddr.poke(0x1002.U)
    dut.io.raw_check(0).check.bits.mask.poke(1.U)
  }

  private def allocate(dut: LoadQueue): Unit = {
    dut.io.allocate(0).valid.poke(true.B)
    dut.io.allocate(0).bits.pc.poke(0x2b14.U)
    dut.io.allocate(0).bits.mem_size.poke(1.U)
    dut.io.allocate(0).bits.stq_ptr.value.poke(6.U)
    dut.io.allocate(0).bits.rob_ptr.value.poke(4.U)
    dut.clock.step()
    dut.io.allocate(0).valid.poke(false.B)
  }

  private def update(
    dut: LoadQueue,
    success: Boolean,
    replayCause: Int = LoadReplayCauses.storeLoadConflict
  ): Unit = {
    val port = dut.io.update(0)
    port.valid.poke(true.B)
    port.bits.lq_idx.poke(0.U)
    port.bits.vaddr.poke(0x1002.U)
    port.bits.paddr.valid.poke(true.B)
    port.bits.paddr.bits.poke(0x1002.U)
    port.bits.success.poke(success.B)
    port.bits.need_replay.poke((!success).B)
    port.bits.replay_case.poke(replayCause.U)
    dut.clock.step()
    port.valid.poke(false.B)
  }

  behavior of "LoadQueue RAW coverage"

  it should "make store-conflict replay eligible without an MSHR or TLB wakeup" in {
    test(new LoadQueue(8)) { dut =>
      init(dut)
      allocate(dut)
      update(dut, success = false)
      dut.io.replay.valid.expect(true.B)
      dut.io.replay.bits.uop.pc.expect(0x2b14.U)
      dut.io.replay.bits.paddr.expect(0x1002.U)
      dut.io.replay.bits.paddr_valid.expect(true.B)
      dut.io.replay.ready.poke(true.B)
      dut.clock.step()
      dut.io.replay.valid.expect(false.B)
    }
  }

  it should "retry repeated data-port conflicts without a refill or port-ready wakeup" in {
    test(new LoadQueue(8)) { dut =>
      init(dut)
      allocate(dut)
      update(dut, success = false, replayCause = LoadReplayCauses.dataArrayConflict)

      // Keep the retry available under backpressure, with all wakeups idle.
      for (_ <- 0 until 3) {
        dut.io.replay.valid.expect(true.B)
        dut.io.replay.bits.uop.pc.expect(0x2b14.U)
        dut.io.replay.bits.paddr.expect(0x1002.U)
        dut.io.replay.bits.paddr_valid.expect(true.B)
        dut.clock.step()
      }

      dut.io.replay.ready.poke(true.B)
      dut.clock.step()
      dut.io.replay.valid.expect(false.B)
      dut.clock.step(2)
      dut.io.replay.valid.expect(false.B)

      // A second denied read must make this same load eligible again.
      update(dut, success = false, replayCause = LoadReplayCauses.dataArrayConflict)
      dut.io.replay.valid.expect(true.B)
      dut.io.replay.bits.uop.pc.expect(0x2b14.U)
      dut.clock.step()
      dut.io.replay.valid.expect(false.B)

      update(dut, success = true)
      dut.clock.step(2)
      dut.io.replay.valid.expect(false.B)
    }
  }

  it should "use S3 recovery metadata before the LQ entry is executed" in {
    test(new LoadQueue(8)) { dut =>
      init(dut)
      allocate(dut)
      val load = dut.io.raw_in_flight(0)
      load.valid.poke(true.B)
      load.bits.paddr.poke(0x1002.U)
      load.bits.uop.pc.poke(0x3456.U)
      load.bits.uop.mem_size.poke(1.U)
      load.bits.uop.stq_ptr.value.poke(6.U)
      load.bits.uop.rob_ptr.value.poke(9.U)
      load.bits.uop.ftq_ptr.value.poke(3.U)
      query(dut)
      for (_ <- 0 until 3) {
        dut.io.raw_check(0).check.resp.violation.expect(true.B)
        dut.io.raw_check(0).check.resp.pc.expect(0x3456.U)
        dut.io.raw_check(0).check.resp.rob_ptr.value.expect(9.U)
        dut.io.raw_check(0).check.resp.ftq_ptr.value.expect(3.U)
        dut.clock.step()
      }
      load.valid.poke(false.B)
      dut.io.raw_check(0).check.resp.violation.expect(false.B)
      update(dut, success = true)
      dut.io.raw_check(0).check.resp.violation.expect(true.B)
      dut.io.raw_check(0).check.resp.pc.expect(0x2b14.U)
    }
  }

  it should "choose the oldest of executed and S3 loads across LQ wrap" in {
    test(new LoadQueue(8)) { dut =>
      init(dut)
      allocate(dut)
      update(dut, success = true)
      val load = dut.io.raw_in_flight(0)
      load.valid.poke(true.B)
      load.bits.paddr.poke(0x1002.U)
      load.bits.uop.pc.poke(0x3456.U)
      load.bits.uop.mem_size.poke(1.U)
      load.bits.uop.stq_ptr.value.poke(6.U)
      load.bits.uop.ldq_ptr.value.poke(7.U)
      load.bits.uop.ldq_ptr.flag.poke(true.B)
      query(dut)
      dut.io.raw_check(0).check.resp.pc.expect(0x3456.U)
      load.bits.uop.ldq_ptr.flag.poke(false.B)
      dut.io.raw_check(0).check.resp.pc.expect(0x2b14.U)
      load.bits.uop.ldq_ptr.value.poke(0.U) // duplicate candidate
      dut.io.raw_check(0).check.resp.pc.expect(0x2b14.U)
    }
  }

  it should "ignore flushed S3 loads and non-overlapping byte masks" in {
    test(new LoadQueue(8)) { dut =>
      init(dut)
      val load = dut.io.raw_in_flight(0)
      load.valid.poke(true.B)
      load.bits.paddr.poke(0x1002.U)
      load.bits.uop.mem_size.poke(1.U)
      load.bits.uop.stq_ptr.value.poke(6.U)
      load.bits.uop.rob_ptr.value.poke(9.U)
      query(dut)
      dut.io.raw_check(0).check.resp.violation.expect(true.B)
      dut.io.raw_check(0).check.bits.paddr.poke(0x1004.U)
      dut.io.raw_check(0).check.resp.violation.expect(false.B)
      dut.io.raw_check(0).check.bits.paddr.poke(0x1002.U)
      dut.io.redirect.valid.poke(true.B)
      dut.io.redirect.bits.rob_ptr.value.poke(9.U)
      dut.io.redirect.bits.flush_itself.poke(true.B)
      dut.io.raw_check(0).check.resp.violation.expect(false.B)
    }
  }
}
