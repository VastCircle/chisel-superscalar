package superscalar.lsu

import chisel3._
import chiseltest._
import chiseltest.simulator.VcsBackendAnnotation
import firrtl2.options.TargetDirAnnotation
import org.chipsalliance.cde.config.Parameters
import org.scalatest.flatspec.AnyFlatSpec
import superscalar.common._

class StoreRAWPipelineTest extends AnyFlatSpec with ChiselScalatestTester {
  implicit val p: Parameters = Parameters.empty.alterPartial {
    case SSCoreParamsKey => SSCoreConfigs("mega", SSCoreParams(enableDifftest = false))
  }
  private val simulatorAnnotations =
    if (sys.env.get("SCALA_TEST_SIM").contains("vcs")) Seq(VcsBackendAnnotation) else Seq.empty
  private val runId = sys.env.getOrElse("LOAD_QUEUE_TEST_RUN", System.currentTimeMillis().toString)
  private def annotations(name: String) = simulatorAnnotations :+
    TargetDirAnnotation(s"build/tests/load-queue/$runId/store-raw-$name")

  private def zero(data: Data): Unit = data match {
    case b: Bool => b.poke(false.B)
    case u: UInt => u.poke(0.U)
    case r: Record => r.elements.values.foreach(zero)
    case v: Vec[_] => v.foreach(zero)
    case other => throw new IllegalArgumentException(s"Unexpected input $other")
  }

  private def init(dut: StoreUnit): Unit = {
    zero(dut.io.mem_req.bits)
    zero(dut.io.replay.bits)
    zero(dut.io.redirect)
    zero(dut.io.tlb.resp)
    zero(dut.io.lq_raw.check.resp)
    dut.io.mem_req.valid.poke(false.B)
    dut.io.replay.valid.poke(false.B)
    dut.io.sq.update_addr.ready.poke(true.B)
    dut.io.write_back.ready.poke(true.B)
    dut.io.tlb.resp.paddr.poke(0x1000.U)
    dut.io.tlb.resp.cacheable.poke(true.B)
    dut.io.tlb.resp.pmp_valid.poke(true.B)
    dut.io.tlb.resp.pmp_cacheable.poke(true.B)
    dut.clock.step()
    assert(dut.io.lq_raw.check.resp.length == 5)
    dut.io.sq.redirect.valid.expect(false.B)
  }

  private def request(dut: StoreUnit, pc: Int = 0x2000, rob: Int = 3): Unit = {
    dut.io.mem_req.bits.vaddr.poke(0x1000.U)
    dut.io.mem_req.bits.uop.pc.poke(pc.U)
    dut.io.mem_req.bits.uop.rob_ptr.value.poke(rob.U)
    dut.io.mem_req.bits.uop.stq_ptr.value.poke(5.U)
    dut.io.mem_req.bits.uop.mem_size.poke(3.U)
    dut.io.mem_req.valid.poke(true.B)
    dut.io.mem_req.ready.expect(true.B)
    dut.clock.step()
    dut.io.mem_req.valid.poke(false.B)
  }

  private def enterS2(dut: StoreUnit, pc: Int = 0x2000, rob: Int = 3): Unit = {
    request(dut, pc, rob)
    dut.clock.step()
    dut.io.lq_raw.check.valid.expect(true.B)
    dut.io.lq_raw.check.bits.paddr.expect(0x1000.U)
    dut.io.write_back.valid.expect(false.B)
  }

  private def candidate(
    dut: StoreUnit,
    group: Int,
    lq: Int,
    pc: Int,
    flag: Boolean = false,
    rob: Int = 20
  ): Unit = {
    val response = dut.io.lq_raw.check.resp(group)
    response.violation.poke(true.B)
    response.ldq_ptr.value.poke(lq.U)
    response.ldq_ptr.flag.poke(flag.B)
    response.rob_ptr.value.poke(rob.U)
    response.ftq_ptr.value.poke((group + 1).U)
    response.stq_ptr.value.poke((group + 6).U)
    response.pc.poke(pc.U)
  }

  behavior of "Store grouped RAW pipeline"

  it should "snapshot cross-group recovery metadata through a writeback stall" in {
    test(new StoreUnit).withAnnotations(annotations("snapshot")) { dut =>
      init(dut)
      enterS2(dut)
      candidate(dut, 0, 12, 0x3012)
      candidate(dut, 1, 9, 0x3009, rob = 19)
      candidate(dut, 2, 20, 0x3020)
      candidate(dut, 3, 26, 0x3026)
      candidate(dut, 4, 14, 0x3014)
      dut.clock.step()
      dut.io.write_back.ready.poke(false.B)
      // The live LQ/bypass responses now describe other instructions.
      zero(dut.io.lq_raw.check.resp)
      candidate(dut, 4, 0, 0xdead)
      for (_ <- 0 until 4) {
        dut.io.write_back.valid.expect(true.B)
        dut.io.write_back.bits.uop.pc.expect(0x2000.U)
        dut.io.sq.redirect.valid.expect(true.B)
        dut.io.sq.redirect.bits.target.expect(0x3009.U)
        dut.io.sq.redirect.bits.ldq_ptr.value.expect(9.U)
        dut.io.sq.redirect.bits.rob_ptr.value.expect(19.U)
        dut.io.sq.redirect.bits.ftq_ptr.value.expect(2.U)
        dut.io.sq.redirect.bits.stq_ptr.value.expect(7.U)
        dut.clock.step()
      }
      dut.io.write_back.ready.poke(true.B)
      dut.clock.step()
      dut.io.write_back.valid.expect(false.B)
      dut.io.sq.redirect.valid.expect(false.B)
    }
  }

  it should "select the S3 bypass across wrap and capture only when S2 advances" in {
    test(new StoreUnit).withAnnotations(annotations("wrap-s2-stall")) { dut =>
      init(dut)
      dut.io.sq.update_addr.ready.poke(false.B)
      enterS2(dut)
      candidate(dut, 0, 2, 0x4002, flag = true)
      candidate(dut, 4, 31, 0x4031)
      dut.clock.step(3)
      dut.io.write_back.valid.expect(false.B)
      dut.io.sq.redirect.valid.expect(false.B)
      candidate(dut, 4, 30, 0x4030)
      dut.io.sq.update_addr.ready.poke(true.B)
      dut.clock.step()
      zero(dut.io.lq_raw.check.resp)
      dut.io.sq.redirect.valid.expect(true.B)
      dut.io.sq.redirect.bits.target.expect(0x4030.U)
      dut.io.sq.redirect.bits.ldq_ptr.value.expect(30.U)
      dut.io.sq.redirect.bits.ldq_ptr.flag.expect(false.B)
    }
  }

  it should "keep consecutive stores paired with their own RAW snapshots" in {
    test(new StoreUnit).withAnnotations(annotations("consecutive")) { dut =>
      init(dut)
      request(dut, pc = 0x2100)
      request(dut, pc = 0x2200, rob = 4)
      dut.io.lq_raw.check.valid.expect(true.B)
      candidate(dut, 2, 17, 0x5017)
      dut.clock.step()
      dut.io.write_back.valid.expect(true.B)
      dut.io.write_back.bits.uop.pc.expect(0x2100.U)
      dut.io.sq.redirect.bits.target.expect(0x5017.U)
      zero(dut.io.lq_raw.check.resp)
      candidate(dut, 4, 18, 0x5018)
      // Updating the second response must not disturb the first store's S3.
      dut.io.sq.redirect.bits.target.expect(0x5017.U)
      dut.clock.step()
      dut.io.write_back.valid.expect(true.B)
      dut.io.write_back.bits.uop.pc.expect(0x2200.U)
      dut.io.sq.redirect.valid.expect(true.B)
      dut.io.sq.redirect.bits.target.expect(0x5018.U)
      dut.clock.step()
      dut.io.write_back.valid.expect(false.B)
      dut.io.sq.redirect.valid.expect(false.B)
    }
  }

  it should "suppress a flushed candidate and an excepting store" in {
    test(new StoreUnit).withAnnotations(annotations("flush-exception")) { dut =>
      init(dut)
      enterS2(dut)
      candidate(dut, 1, 9, 0x6009, rob = 19)
      dut.clock.step()
      dut.io.redirect.valid.poke(true.B)
      dut.io.redirect.bits.rob_ptr.value.poke(19.U)
      dut.io.redirect.bits.flush_itself.poke(true.B)
      dut.io.sq.redirect.valid.expect(false.B)
      dut.io.write_back.valid.expect(true.B)
      dut.clock.step()
      dut.io.redirect.valid.poke(false.B)
      zero(dut.io.lq_raw.check.resp)
      dut.io.tlb.resp.pmp_exception.poke(true.B)
      request(dut, pc = 0x2300)
      dut.clock.step()
      dut.io.lq_raw.check.valid.expect(false.B)
      dut.io.sq.update_addr.valid.expect(false.B)
      dut.clock.step()
      dut.io.write_back.valid.expect(true.B)
      dut.io.write_back.bits.exception.expect(true.B)
      dut.io.write_back.bits.uop.pc.expect(0x2300.U)
      dut.io.sq.redirect.valid.expect(false.B)
    }
  }
}
