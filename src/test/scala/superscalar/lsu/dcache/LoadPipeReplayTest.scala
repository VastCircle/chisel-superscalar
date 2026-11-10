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
    dut.io.dataArrayConflict.poke(false.B)
    dut.io.mshr_alloc.ready.poke(true.B)
    dut.io.mshr_id.poke(0.U)
    dut.io.mshr_forward.resp_valid.poke(false.B)
    dut.io.mshr_forward.resp_data.poke(0.U)
    for (way <- 0 until params.nWays) {
      dut.io.metaArray_read.resp(way).poke((if (way == 2) 2 else 0).U)
      dut.io.tagArray_read.resp(way).poke((address >> params.untagBits).U)
      dut.io.dataArray_read.resp(way).poke((if (way == 2) 0x12345678L else 0xfeed0000L + way).U)
    }
    dut.clock.step()
  }

  private def issue(dut: LoadPipe): Unit = {
    dut.io.req.toDcache.s0_valid.poke(true.B)
    dut.io.req.fromDcache.s0_ready.expect(true.B)
    dut.clock.step()
    dut.io.req.toDcache.s0_valid.poke(false.B)
  }

  behavior of "LoadPipe pipelined data lookup"

  it should "hold S0 until the concurrent data read is granted" in {
    test(new LoadPipe(params)) { dut =>
      init(dut)
      dut.io.dataArray_read.ready.poke(false.B)
      dut.io.req.toDcache.s0_valid.poke(true.B)
      dut.io.dataArray_read.want.expect(true.B)
      dut.io.dataArray_read.req.valid.expect(false.B)
      dut.io.req.fromDcache.s0_ready.expect(false.B)
      dut.clock.step()
      dut.io.dataArray_read.ready.poke(true.B)
      dut.io.dataArray_read.req.valid.expect(true.B)
      dut.io.req.fromDcache.s0_ready.expect(true.B)
      dut.clock.step()
      dut.io.req.toDcache.s0_valid.poke(false.B)
      dut.clock.step()
      dut.io.req.fromDcache.s2_data_array_conflict.expect(false.B)
      dut.io.req.fromDcache.s2_miss.expect(false.B)
      dut.io.dataArray_read.req.valid.expect(false.B)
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

  it should "replay a stale miss after a refill while S1 is stalled" in {
    test(new LoadPipe(params)) { dut =>
      init(dut)
      for (way <- 0 until params.nWays) {
        dut.io.metaArray_read.resp(way).poke(0.U)
      }
      issue(dut)
      dut.io.req.toDcache.s1_allow.poke(false.B)
      dut.io.dataArrayConflict.poke(true.B)
      dut.clock.step()
      // The refill completes and its MSHR stops forwarding before S1 resumes.
      // The held invalid tag/meta response must be retried from S0.
      dut.io.dataArrayConflict.poke(false.B)
      dut.clock.step(2)
      dut.io.req.toDcache.s1_allow.poke(true.B)
      dut.clock.step()
      dut.io.req.fromDcache.s2_miss.expect(true.B)
      dut.io.req.fromDcache.s2_data_array_conflict.expect(true.B)
      dut.io.mshr_alloc.valid.expect(false.B)
      dut.io.plru_update.valid.expect(false.B)
      dut.clock.step()
      // A fresh lookup may now observe the refilled line normally.
      dut.io.metaArray_read.resp(2).poke(3.U)
      issue(dut)
      dut.clock.step()
      dut.io.req.fromDcache.s2_data_array_conflict.expect(false.B)
      dut.io.req.fromDcache.s2_miss.expect(false.B)
      dut.io.req.fromDcache.s2_data.expect(0x12345678.U)
    }
  }

  it should "clear the remembered conflict for a back to back new lookup" in {
    test(new LoadPipe(params)) { dut =>
      init(dut)
      issue(dut)
      dut.io.dataArrayConflict.poke(true.B)
      dut.io.req.toDcache.s1_allow.poke(false.B)
      dut.clock.step()
      dut.io.dataArrayConflict.poke(false.B)
      dut.io.req.toDcache.s1_allow.poke(true.B)
      // Accept a new S0 request as the older S1 lookup advances with replay.
      dut.io.req.toDcache.s0_valid.poke(true.B)
      dut.clock.step()
      dut.io.req.fromDcache.s0_ready.expect(true.B)
      dut.io.req.toDcache.s0_valid.poke(false.B)
      dut.io.req.fromDcache.s2_data_array_conflict.expect(true.B)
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

  it should "retain LSU backpressure without issuing the next S0 read" in {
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
      dut.io.dataArray_read.want.expect(false.B)
      dut.io.dataArray_read.req.valid.expect(false.B)
      dut.clock.step()
      dut.io.req.fromDcache.s2_data_array_conflict.expect(false.B)
    }
  }

  it should "not turn a cache miss into a data-port conflict" in {
    test(new LoadPipe(params)) { dut =>
      init(dut)
      for (way <- 0 until params.nWays) {
        dut.io.metaArray_read.resp(way).poke(0.U)
      }
      dut.io.dataArray_read.ready.poke(false.B)
      dut.io.req.toDcache.s0_valid.poke(true.B)
      dut.io.req.fromDcache.s0_ready.expect(false.B)
      dut.clock.step()
      dut.io.dataArray_read.ready.poke(true.B)
      dut.io.req.fromDcache.s0_ready.expect(true.B)
      dut.clock.step()
      dut.io.req.toDcache.s0_valid.poke(false.B)
      dut.clock.step()
      dut.io.req.fromDcache.s1_ready.expect(true.B)
      // Tag miss handling is unchanged; the speculative way read is ignored.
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
