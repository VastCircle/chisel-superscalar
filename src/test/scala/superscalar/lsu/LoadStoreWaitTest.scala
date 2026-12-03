package superscalar.lsu

import chisel3._
import chisel3.util._
import chiseltest._
import firrtl2.options.TargetDirAnnotation
import org.chipsalliance.cde.config.Parameters
import org.scalatest.flatspec.AnyFlatSpec
import superscalar.backend.exu.MemoryRequest
import superscalar.common._

/** Real LoadUnit/LQ loop; a one-cycle SQ response models an older unready store. */
class LoadStoreWaitHarness(implicit p: Parameters) extends SSModule {
  val io = IO(new Bundle {
    val request = Flipped(Decoupled(new MemoryRequest))
    val allocate = Input(Bool())
    val waitIndex = Input(UInt(log2Ceil(ssParams.storeQueueSize).W))
    val drain = Input(new stqPtr)
    val dataReady = Input(Bool())
    val update = Output(Valid(new LoadQueueUpdateReq))
    val replay = Output(Valid(new LoadReplayReq))
    val completed = Output(Bool())
  })
  val load = Module(new LoadUnit)
  val queue = Module(new LoadQueue(ssParams.loadQueueSize))
  load.io.memReq <> io.request
  load.io.replay <> queue.io.replay
  queue.io.update(0) <> load.io.lq.update
  queue.io.allocate.foreach { a =>
    a.valid := false.B
    a.bits := io.request.bits.uop
  }
  queue.io.allocate(0).valid := io.allocate
  queue.io.commit := 0.U.asTypeOf(queue.io.commit)
  queue.io.rawInFlight := 0.U.asTypeOf(queue.io.rawInFlight)
  queue.io.raw_check.foreach(_.check.bits := 0.U.asTypeOf(queue.io.raw_check(0).check.bits))
  queue.io.raw_check.foreach(_.check.valid := false.B)
  queue.io.mshr_ready := 0.U.asTypeOf(queue.io.mshr_ready)
  queue.io.tlbWakeup := 0.U.asTypeOf(queue.io.tlbWakeup)
  queue.io.robHead := 0.U.asTypeOf(queue.io.robHead)
  queue.io.redirect := 0.U.asTypeOf(queue.io.redirect)
  queue.io.fromStoreQueue.drain_ptr := io.drain
  queue.io.fromStoreQueue.data_ready := VecInit(Seq.fill(ssParams.storeQueueSize)(io.dataReady))
  queue.io.debugSnapshot := false.B
  queue.io.uncacheReq.foreach { r =>
    r.valid := false.B
    r.bits := 0.U.asTypeOf(r.bits)
  }
  queue.io.uncacheWriteBack.foreach(_.ready := true.B)
  queue.io.uncache.req.ready := true.B
  queue.io.uncache.resp.valid := false.B
  queue.io.uncache.resp.bits := 0.U.asTypeOf(queue.io.uncache.resp.bits)
  load.io.redirect := 0.U.asTypeOf(load.io.redirect)
  load.io.robHead := 0.U.asTypeOf(load.io.robHead)
  load.io.storeConflict := 0.U.asTypeOf(load.io.storeConflict)
  load.io.tlb.req.ready := true.B
  load.io.tlb.resp := 0.U.asTypeOf(load.io.tlb.resp)
  load.io.tlb.resp.paddr := 0x81c53a80L.U
  load.io.tlb.resp.cacheable := true.B
  load.io.tlb.resp.pmp_valid := RegNext(RegNext(load.io.tlb.req.fire, false.B), false.B)
  load.io.tlb.resp.pmp_cacheable := true.B
  load.io.dcache.fromDcache := 0.U.asTypeOf(load.io.dcache.fromDcache)
  load.io.dcache.fromDcache.s0_ready := true.B
  load.io.dcache.fromDcache.s1_ready := true.B
  load.io.dcache.fromDcache.s2_hit := true.B
  load.io.storeForward.req.ready := true.B
  load.io.storeForward.resp.valid := RegNext(load.io.storeForward.req.fire, false.B)
  load.io.storeForward.resp.bits := 0.U.asTypeOf(load.io.storeForward.resp.bits)
  load.io.storeForward.resp.bits.hit := true.B
  load.io.storeForward.resp.bits.mask := 0x0f.U
  load.io.storeForward.resp.bits.data := 0x31600.U
  load.io.storeForward.resp.bits.data_ready := VecInit(Seq.tabulate(8)(i => if (i < 4) io.dataReady else true.B))
  load.io.storeForward.resp.bits.stq_idx := io.waitIndex
  load.io.writeBack.ready := true.B
  load.io.uncache.ready := true.B
  io.update.valid := load.io.lq.update.valid
  io.update.bits := load.io.lq.update.bits
  io.replay.valid := queue.io.replay.valid
  io.replay.bits := queue.io.replay.bits
  io.completed := load.io.writeBack.fire
}

class LoadStoreWaitTest extends AnyFlatSpec with ChiselScalatestTester {
  implicit val p: Parameters = Parameters.empty.alterPartial {
    case SSCoreParamsKey => SSCoreParams(enableDifftest = false)
  }
  private def zero(data: Data): Unit = data match {
    case b: Bool => b.poke(false.B)
    case u: UInt => u.poke(0.U)
    case r: Record => r.elements.values.foreach(zero)
    case v: Vec[_] => v.foreach(zero)
  }
  private def init(dut: LoadStoreWaitHarness, flag: Boolean, loadIndex: Int, waitIndex: Int): Unit = {
    zero(dut.io.request.bits)
    dut.io.request.valid.poke(false.B)
    dut.io.allocate.poke(false.B)
    dut.io.waitIndex.poke(waitIndex.U)
    dut.io.drain.value.poke(waitIndex.U)
    dut.io.drain.flag.poke((flag ^ (waitIndex >= loadIndex)).B)
    dut.io.dataReady.poke(false.B)
    dut.reset.poke(true.B)
    dut.clock.step(2)
    dut.reset.poke(false.B)
    dut.io.request.bits.vaddr.poke(0x81c53a80L.U)
    dut.io.request.bits.uop.pc.poke(0x8008cfa0L.U)
    dut.io.request.bits.uop.rob_ptr.value.poke(10.U)
    dut.io.request.bits.uop.mem_size.poke(2.U)
    dut.io.request.bits.uop.uses_ldq.poke(true.B)
    dut.io.request.bits.uop.stq_ptr.value.poke(loadIndex.U)
    dut.io.request.bits.uop.stq_ptr.flag.poke(flag.B)
    dut.io.allocate.poke(true.B)
    dut.clock.step()
    dut.io.allocate.poke(false.B)
    dut.io.request.valid.poke(true.B)
    dut.io.request.ready.expect(true.B)
    dut.clock.step()
    dut.io.request.valid.poke(false.B)
  }

  behavior of "Load waiting for an older SQ generation"

  for ((name, flag, loadIndex, waitIndex) <- Seq(
    ("same-generation", false, 3, 1),
    ("wrapped-load", true, 0, 6),
    ("wrapped-back-to-zero", false, 0, 7),
    ("full-queue-same-index", true, 3, 3)
  )) {
    it should s"sleep until store data arrives for $name" in {
      test(new LoadStoreWaitHarness).withAnnotations(Seq(
        TargetDirAnnotation(s"build/u280-difftest/store-data-debug-20261127/load-wait-$name")
      )) { dut =>
        init(dut, flag, loadIndex, waitIndex)
        var updated = false
        var observedFlag = false
        for (_ <- 0 until 12) {
          if (dut.io.update.valid.peek().litToBoolean) {
            dut.io.update.bits.replay_case.expect(LoadReplayCauses.storeDataWait.U)
            dut.io.update.bits.stq_ptr.value.expect(waitIndex.U)
            observedFlag = dut.io.update.bits.stq_ptr.flag.peek().litToBoolean
            updated = true
          }
          dut.io.replay.valid.expect(false.B)
          dut.io.completed.expect(false.B)
          dut.clock.step()
        }
        assert(updated, "load must have recorded its SQ data wait")
        assert(observedFlag == (flag ^ (waitIndex >= loadIndex)),
          "wait pointer must identify the older store's generation")
        dut.io.dataReady.poke(true.B)
        var replayed = false
        var completed = false
        for (_ <- 0 until 15) {
          replayed ||= dut.io.replay.valid.peek().litToBoolean
          completed ||= dut.io.completed.peek().litToBoolean
          dut.clock.step()
        }
        assert(replayed && completed, "store-data wakeup must replay and complete the load")
      }
    }
  }

  it should "admit a fresh request ahead of store data while three wrapped loads wait" in {
    test(new LoadStoreWaitHarness).withAnnotations(Seq(
      TargetDirAnnotation("build/u280-difftest/store-data-debug-20261127/load-wait-progress")
    )) { dut =>
      init(dut, flag = true, loadIndex = 0, waitIndex = 6)
      // Three cacheable loads have reached the queue before their older
      // store's data. A fresh load may be ahead of the store DGEN in the
      // shared in-order MEM register-read slice.
      for (index <- 1 until 3) {
        dut.io.allocate.poke(true.B)
        dut.io.request.bits.uop.ldq_ptr.value.poke(index.U)
        dut.io.request.bits.uop.pc.poke((0x8008cfa0L + index * 4).U)
        dut.clock.step()
        dut.io.allocate.poke(false.B)
        dut.io.request.valid.poke(true.B)
        var accepted = false
        for (_ <- 0 until 20 if !accepted) {
          accepted = dut.io.request.ready.peek().litToBoolean
          dut.clock.step()
        }
        assert(accepted, s"initial load $index must enter")
        dut.io.request.valid.poke(false.B)
      }
      dut.clock.step(12)
      dut.io.request.bits.uop.ldq_ptr.value.poke(3.U)
      dut.io.allocate.poke(true.B)
      dut.clock.step()
      dut.io.allocate.poke(false.B)
      dut.io.request.valid.poke(true.B)
      var freshAccepted = false
      for (_ <- 0 until 20 if !freshAccepted) {
        freshAccepted = dut.io.request.ready.peek().litToBoolean
        dut.clock.step()
      }
      assert(freshAccepted,
        "premature SQ replays must not monopolize the shared MEM port and block later store data")
      dut.io.request.valid.poke(false.B)
      // Only once that normal request advances can the following DGEN reach
      // the SQ; then every waiting load must finish.
      dut.io.dataReady.poke(true.B)
      var completions = 0
      for (_ <- 0 until 40) {
        if (dut.io.completed.peek().litToBoolean) completions += 1
        dut.clock.step()
      }
      assert(completions == 4, s"expected all four loads to finish, saw $completions")
    }
  }
}
