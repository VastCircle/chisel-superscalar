package superscalar.lsu.dcache

import chisel3._
import chiseltest._
import org.chipsalliance.cde.config.Parameters
import org.scalatest.flatspec.AnyFlatSpec
import superscalar.common._

class LoadPipeReplayTest extends AnyFlatSpec with ChiselScalatestTester {
  implicit val p: Parameters = Parameters.empty.alterPartial {
    case SSCoreParamsKey => SSCoreParams(enableDifftest = false)
  }
  private val params = NonBlockingDCacheParams()
  private val address = BigInt("80006acc", 16)

  private def init(dut: LoadPipe): Unit = {
    dut.io.req.toDcache.s0_valid.poke(false.B)
    dut.io.req.toDcache.s0_vaddr.poke(address.U)
    dut.io.req.toDcache.s1_paddr.poke(address.U)
    dut.io.req.toDcache.s1_allow.poke(true.B)
    dut.io.req.toDcache.s1_kill.poke(false.B)
    dut.io.req.toDcache.s2_kill.poke(false.B)
    dut.io.tagArray_read.ready.poke(true.B)
    dut.io.metaArray_read.ready.poke(true.B)
    dut.io.dataArray_read.ready.poke(true.B)
    dut.io.dataArray_read.resp.poke(0x12345678.U)
    dut.io.dataArrayConflict.poke(false.B)
    dut.io.mshr_alloc.ready.poke(true.B)
    dut.io.mshr_id.poke(0.U)
    dut.io.mshr_forward.resp_valid.poke(false.B)
    dut.io.mshr_forward.resp_data.poke(0.U)
    for (way <- 0 until params.nWays) {
      dut.io.metaArray_read.resp(way).poke((if (way == 2) 2 else 0).U)
      dut.io.tagArray_read.resp(way).poke((address >> params.untagBits).U)
    }
    dut.clock.step()
  }

  private def issue(dut: LoadPipe): Unit = {
    dut.io.req.toDcache.s0_valid.poke(true.B)
    dut.io.req.fromDcache.s0_ready.expect(true.B)
    dut.clock.step()
    dut.io.req.toDcache.s0_valid.poke(false.B)
  }

  behavior of "LoadPipe lookup conflict replay"

  it should "replay a denied data read without waiting for the port to become ready" in {
    test(new LoadPipe(params)) { dut =>
      init(dut)
      issue(dut)
      dut.io.dataArray_read.ready.poke(false.B)
      // The tag result is captured before S1 can launch the data lookup.
      dut.clock.step()
      dut.io.dataArray_read.want.expect(true.B)
      dut.io.dataArray_read.req.valid.expect(false.B)
      dut.io.req.fromDcache.s1_ready.expect(true.B)
      dut.clock.step()
      dut.io.req.fromDcache.s2_data_array_conflict.expect(true.B)
      dut.io.req.fromDcache.s2_miss.expect(false.B)
      dut.io.mshr_alloc.valid.expect(false.B)
      dut.io.plru_update.valid.expect(false.B)
      dut.io.perf.hit.expect(false.B)
      dut.io.dataArray_read.want.expect(false.B)
      dut.clock.step(3)
      dut.io.req.fromDcache.s2_data_array_conflict.expect(false.B)
      dut.io.dataArray_read.want.expect(false.B)

      // A later retry can read normally once it wins the SRAM port.
      dut.io.dataArray_read.ready.poke(true.B)
      issue(dut)
      dut.clock.step()
      dut.io.dataArray_read.req.valid.expect(true.B)
      dut.clock.step()
      dut.io.req.fromDcache.s2_data_array_conflict.expect(false.B)
      dut.io.req.fromDcache.s2_data.expect(0x12345678.U)
      dut.io.plru_update.valid.expect(true.B)
      dut.io.mshr_alloc.valid.expect(false.B)
    }
  }

  it should "remember a replacement while LSU allow stalls S1" in {
    test(new LoadPipe(params)) { dut =>
      init(dut)
      issue(dut)
      dut.io.req.toDcache.s1_allow.poke(false.B)
      dut.io.dataArrayConflict.poke(true.B)
      dut.io.dataArray_read.want.expect(false.B)
      dut.io.dataArray_read.req.valid.expect(false.B)
      dut.io.req.fromDcache.s1_ready.expect(false.B)
      dut.clock.step()
      dut.io.dataArrayConflict.poke(false.B)
      dut.clock.step(2)
      dut.io.req.toDcache.s1_allow.poke(true.B)
      dut.clock.step()
      dut.io.req.fromDcache.s2_data_array_conflict.expect(true.B)
    }
  }

  it should "clear the remembered conflict for a back to back new lookup" in {
    test(new LoadPipe(params)) { dut =>
      init(dut)
      issue(dut)
      dut.io.dataArray_read.ready.poke(false.B)
      dut.io.dataArrayConflict.poke(true.B)
      // Accept the next S0 request on the same edge that the old S1
      // lookup advances with replay, even though the SRAM port is busy.
      dut.io.req.toDcache.s0_valid.poke(true.B)
      dut.clock.step()
      dut.io.req.fromDcache.s0_ready.expect(true.B)
      dut.clock.step()
      dut.io.req.toDcache.s0_valid.poke(false.B)
      dut.io.req.fromDcache.s2_data_array_conflict.expect(true.B)
      dut.io.dataArrayConflict.poke(false.B)
      dut.io.dataArray_read.ready.poke(true.B)
      dut.clock.step()
      dut.io.dataArray_read.req.valid.expect(true.B)
      dut.clock.step()
      dut.io.req.fromDcache.s2_data_array_conflict.expect(false.B)
      dut.io.plru_update.valid.expect(true.B)
    }
  }

  it should "discard a killed load and not leak its conflict to the next load" in {
    test(new LoadPipe(params)) { dut =>
      init(dut)
      issue(dut)
      dut.io.req.toDcache.s1_allow.poke(false.B)
      dut.io.dataArray_read.ready.poke(false.B)
      dut.io.dataArrayConflict.poke(true.B)
      dut.clock.step()
      dut.io.req.toDcache.s1_kill.poke(true.B)
      dut.io.dataArrayConflict.poke(false.B)
      dut.clock.step()
      dut.io.req.toDcache.s1_kill.poke(false.B)
      dut.io.req.toDcache.s1_allow.poke(true.B)
      dut.io.dataArray_read.ready.poke(true.B)
      issue(dut)
      dut.clock.step()
      dut.io.req.fromDcache.s2_data_array_conflict.expect(false.B)
    }
  }

  it should "retain LSU backpressure but replay immediately when that stall is released" in {
    test(new LoadPipe(params)) { dut =>
      init(dut)
      issue(dut)
      dut.io.req.toDcache.s1_allow.poke(false.B)
      dut.io.dataArray_read.ready.poke(false.B)
      dut.io.req.fromDcache.s1_ready.expect(false.B)
      dut.io.dataArray_read.want.expect(false.B)
      dut.clock.step(3)
      dut.io.req.fromDcache.s2_data_array_conflict.expect(false.B)
      dut.io.req.toDcache.s1_allow.poke(true.B)
      dut.io.req.fromDcache.s1_ready.expect(true.B)
      dut.io.dataArray_read.want.expect(true.B)
      dut.io.dataArray_read.req.valid.expect(false.B)
      dut.clock.step()
      dut.io.req.fromDcache.s2_data_array_conflict.expect(true.B)
    }
  }

  it should "not turn a cache miss into a data-port conflict" in {
    test(new LoadPipe(params)) { dut =>
      init(dut)
      for (way <- 0 until params.nWays) {
        dut.io.metaArray_read.resp(way).poke(0.U)
      }
      issue(dut)
      dut.io.dataArray_read.ready.poke(false.B)
      dut.clock.step()
      dut.io.req.fromDcache.s1_ready.expect(true.B)
      // Data reads are issued in parallel with tag comparison.  A miss may
      // occupy the speculative read intent, but must not be reported as a
      // data-port conflict or replay.
      dut.io.dataArray_read.want.expect(true.B)
      dut.io.dataArray_read.req.valid.expect(false.B)
      dut.clock.step()
      dut.io.req.fromDcache.s2_data_array_conflict.expect(false.B)
      dut.io.req.fromDcache.s2_miss.expect(true.B)
      dut.io.mshr_alloc.valid.expect(true.B)
    }
  }

  it should "suppress the conflict response when S2 is killed" in {
    test(new LoadPipe(params)) { dut =>
      init(dut)
      issue(dut)
      dut.io.dataArray_read.ready.poke(false.B)
      dut.clock.step()
      dut.io.req.toDcache.s2_kill.poke(true.B)
      dut.io.req.fromDcache.s2_data_array_conflict.expect(false.B)
      dut.io.plru_update.valid.expect(false.B)
      dut.clock.step()
      dut.io.req.toDcache.s2_kill.poke(false.B)
      dut.io.dataArray_read.ready.poke(true.B)
      issue(dut)
      dut.clock.step()
      dut.io.req.fromDcache.s2_data_array_conflict.expect(false.B)
    }
  }
}
