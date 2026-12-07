package superscalar.lsu.dcache

import chisel3._
import chiseltest._
import org.chipsalliance.cde.config.Parameters
import org.scalatest.flatspec.AnyFlatSpec
import scala.collection.mutable.ArrayBuffer
import superscalar.common.{SSCoreParams, SSCoreParamsKey}

class MainPipeBackpressureTest extends AnyFlatSpec with ChiselScalatestTester {
  implicit val p: Parameters = Parameters.empty.alterPartial {
    case SSCoreParamsKey => SSCoreParams(enableDifftest = false)
  }
  private val params = NonBlockingDCacheParams()

  private def zero(data: Data): Unit = data match {
    case value: Bool => value.poke(false.B)
    case value: UInt => value.poke(0.U)
    case value: Vec[_] => value.foreach(zero)
    case value: Record => value.elements.values.foreach(zero)
    case other => throw new IllegalArgumentException(s"Unsupported input $other")
  }

  private def init(dut: MainPipe): Unit = {
    zero(dut.io.store_req.bits)
    zero(dut.io.atomic_req.bits)
    zero(dut.io.refill_req.bits)
    zero(dut.io.probe_req.bits)
    zero(dut.io.redirect)
    zero(dut.io.tag_array_read.resp)
    zero(dut.io.meta_array_read.resp)
    zero(dut.io.data_array_read.resp)
    dut.io.store_req.valid.poke(false.B)
    dut.io.atomic_req.valid.poke(false.B)
    dut.io.refill_req.valid.poke(false.B)
    dut.io.probe_req.valid.poke(false.B)
    dut.io.refill_data.poke(0.U)
    dut.io.lrsc_hold.poke(false.B)
    dut.io.flush.poke(false.B)
    dut.io.tag_array_read.ready.poke(true.B)
    dut.io.meta_array_read.ready.poke(true.B)
    dut.io.data_array_read.ready.poke(true.B)
    dut.io.plru_victim.way.poke(0.U)
    dut.io.wb_req.ready.poke(false.B)
    dut.io.store_miss_alloc.ready.poke(true.B)
    dut.io.atomic_miss_alloc.ready.poke(true.B)
    dut.io.atomic_miss_alloc_id.poke(0.U)
    dut.io.wbq_block_miss_req.poke(false.B)
    dut.clock.step()
  }

  behavior of "MainPipe writeback backpressure"

  it should "retain both accepted probes until the writeback queue resumes" in {
    test(new MainPipe(params)).withAnnotations(Seq(VerilatorBackendAnnotation)) { dut =>
      init(dut)
      // Different sets permit adjacent S0 accepts. Even a missing line needs
      // a ProbeAck; neither accepted probe may disappear while WBQ is full.
      for (id <- 0 until 2) {
        dut.io.probe_req.valid.poke(true.B)
        dut.io.probe_req.bits.paddr.poke((BigInt("80000000", 16) + id * 64).U)
        dut.io.probe_req.bits.id.poke(id.U)
        dut.io.probe_req.bits.source.poke(id.U)
        dut.io.probe_req.bits.size.poke(6.U)
        dut.io.probe_req.bits.param.poke(2.U) // toN
        dut.io.probe_req.ready.expect(true.B)
        dut.clock.step()
      }
      dut.io.probe_req.valid.poke(false.B)
      for (cycle <- 0 until 8) {
        dut.io.probe_resp.valid.expect(false.B)
        if (cycle >= 2) {
          dut.io.wb_req.valid.expect(true.B)
          dut.io.wb_req.bits.c_source.expect(0.U)
        }
        dut.clock.step()
      }

      val completed = ArrayBuffer.empty[BigInt]
      val acknowledgments = ArrayBuffer.empty[BigInt]
      dut.io.wb_req.ready.poke(true.B)
      for (_ <- 0 until 12) {
        if (dut.io.probe_resp.valid.peek().litToBoolean) {
          completed += dut.io.probe_resp.bits.id.peek().litValue
        }
        if (dut.io.wb_req.valid.peek().litToBoolean) {
          acknowledgments += dut.io.wb_req.bits.c_source.peek().litValue
        }
        dut.clock.step()
      }
      assert(completed.toSeq == Seq(BigInt(0), BigInt(1)),
        s"accepted probes must complete once in order, got $completed")
      assert(acknowledgments.toSeq == Seq(BigInt(0), BigInt(1)),
        s"each probe needs its own ProbeAck, got $acknowledgments")
    }
  }

  it should "retain dirty victims and complete both refills after a writeback stall" in {
    test(new MainPipe(params)).withAnnotations(Seq(VerilatorBackendAnnotation)) { dut =>
      init(dut)
      for (way <- 0 until params.nWays) {
        dut.io.meta_array_read.resp(way).poke(3.U)
        dut.io.tag_array_read.resp(way).poke((BigInt("80000000", 16) >> params.untagBits).U)
        for (bank <- 0 until params.nBanks) {
          dut.io.data_array_read.resp(bank)(way).poke((0x12340000L + bank).U)
        }
      }
      for (id <- 0 until 2) {
        val address = BigInt("80010000", 16) + id * 64
        dut.io.refill_req.valid.poke(true.B)
        dut.io.refill_req.bits.paddr.poke(address.U)
        dut.io.refill_req.bits.vaddr.poke(address.U)
        dut.io.refill_req.bits.mshr_id.poke(id.U)
        dut.io.refill_req.ready.expect(true.B)
        dut.clock.step()
      }
      dut.io.refill_req.valid.poke(false.B)
      for (cycle <- 0 until 8) {
        dut.io.refill_resp.valid.expect(false.B)
        dut.io.tag_array_write.valid.expect(false.B)
        dut.io.data_array_write.valid.expect(false.B)
        if (cycle >= 2) {
          dut.io.wb_req.valid.expect(true.B)
          dut.io.wb_req.bits.paddr.expect(BigInt("80000000", 16).U)
        }
        dut.clock.step()
      }

      val completed = ArrayBuffer.empty[BigInt]
      val victims = ArrayBuffer.empty[BigInt]
      dut.io.wb_req.ready.poke(true.B)
      for (_ <- 0 until 12) {
        if (dut.io.refill_resp.valid.peek().litToBoolean) {
          completed += dut.io.refill_resp.bits.mshr_id.peek().litValue
          dut.io.tag_array_write.valid.expect(true.B)
          dut.io.data_array_write.valid.expect(true.B)
        }
        if (dut.io.wb_req.valid.peek().litToBoolean) {
          victims += dut.io.wb_req.bits.paddr.peek().litValue
          dut.io.wb_req.bits.needs_release_ack.expect(true.B)
          for (bank <- 0 until params.nBanks) {
            dut.io.wb_req.bits.data(bank).expect((0x12340000L + bank).U)
          }
        }
        dut.clock.step()
      }
      assert(completed.toSeq == Seq(BigInt(0), BigInt(1)),
        s"both accepted refills must complete, got $completed")
      assert(victims.toSeq == Seq(BigInt("80000000", 16), BigInt("80000040", 16)),
        s"dirty victim data must be released before replacement, got $victims")
    }
  }

  it should "allocate a younger store miss only once when the blocked refill can advance" in {
    test(new MainPipe(params)).withAnnotations(Seq(VerilatorBackendAnnotation)) { dut =>
      init(dut)
      for (way <- 0 until params.nWays) {
        dut.io.meta_array_read.resp(way).poke(3.U)
        dut.io.tag_array_read.resp(way).poke((BigInt("80000000", 16) >> params.untagBits).U)
      }
      dut.io.refill_req.valid.poke(true.B)
      dut.io.refill_req.bits.paddr.poke(BigInt("80010000", 16).U)
      dut.io.refill_req.bits.vaddr.poke(BigInt("80010000", 16).U)
      dut.io.refill_req.ready.expect(true.B)
      dut.clock.step()
      dut.io.refill_req.valid.poke(false.B)
      dut.io.store_req.valid.poke(true.B)
      dut.io.store_req.bits.paddr.poke(BigInt("80010040", 16).U)
      dut.io.store_req.bits.vaddr.poke(BigInt("80010040", 16).U)
      dut.io.store_req.bits.id.poke(1.U)
      dut.io.store_req.ready.expect(true.B)
      dut.clock.step()
      dut.io.store_req.valid.poke(false.B)
      for (_ <- 0 until 8) {
        dut.io.refill_resp.valid.expect(false.B)
        dut.io.store_miss_alloc.valid.expect(false.B)
        dut.clock.step()
      }

      var allocations = 0
      var refills = 0
      dut.io.wb_req.ready.poke(true.B)
      for (_ <- 0 until 12) {
        if (dut.io.store_miss_alloc.valid.peek().litToBoolean) {
          allocations += 1
          dut.io.store_miss_alloc.bits.paddr.expect(BigInt("80010040", 16).U)
          dut.io.store_miss_alloc.bits.id.expect(1.U)
        }
        if (dut.io.refill_resp.valid.peek().litToBoolean) refills += 1
        dut.clock.step()
      }
      assert(allocations == 1, s"store miss allocated $allocations times")
      assert(refills == 1, s"older refill completed $refills times")
    }
  }
}
