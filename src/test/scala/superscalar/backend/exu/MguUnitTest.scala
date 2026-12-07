package superscalar.backend.exu

import chisel3._
import chiseltest._
import org.scalatest.flatspec.AnyFlatSpec
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.common.constants.ScalarOpConstants
import freechips.rocketchip.rocket.ALU._

class MguUnitTest extends AnyFlatSpec with ChiselScalatestTester with ScalarOpConstants {
  implicit val p: Parameters = Parameters.empty.alterPartial {
    case SSCoreParamsKey => SSCoreParams()
  }

  behavior of "MguUnit"

  private def zero(data: Data): Unit = data match {
    case value: Bool => value.poke(false.B)
    case value: UInt => value.poke(0.U)
    case value: SInt => value.poke(0.S)
    case record: Record => record.elements.values.foreach(zero)
    case vector: Vec[_] => vector.foreach(zero)
  }

  private def initDut(dut: MguUnit): Unit = {
    dut.io.req.valid.poke(false.B)
    zero(dut.io.req.bits)
    zero(dut.io.redirect)
  }

  private def request(dut: MguUnit, idx: Int, rs1: BigInt, rs2: BigInt,
                      fcn_op: UInt, multiply: Boolean = false, flag: Boolean = false): Unit = {
    zero(dut.io.req.bits)
    dut.io.req.valid.poke(true.B)
    dut.io.req.bits.uop.fu_code(if (multiply) FC_MUL else FC_DIV).poke(true.B)
    dut.io.req.bits.uop.op1_sel.poke(OP1_RS1)
    dut.io.req.bits.uop.op2_sel.poke(OP2_RS2)
    dut.io.req.bits.uop.fcn_op.poke(fcn_op)
    dut.io.req.bits.uop.fcn_dw.poke(DW_64)
    dut.io.req.bits.uop.dst_rtype.poke(RT_FIX)
    dut.io.req.bits.uop.ldst.poke((idx % 31 + 1).U)
    dut.io.req.bits.uop.pdst.poke((40 + idx).U)
    dut.io.req.bits.uop.rob_ptr.value.poke(idx.U)
    dut.io.req.bits.uop.rob_ptr.flag.poke(flag.B)
    dut.io.req.bits.uop.pc.poke((BigInt("80000000", 16) + idx * 4).U)
    dut.io.req.bits.prs1_data.poke(rs1.U(64.W))
    dut.io.req.bits.prs2_data.poke(rs2.U(64.W))
  }

  private def expectResult(dut: MguUnit, idx: Int, data: BigInt, flag: Boolean = false): Unit = {
    dut.io.write_back.valid.expect(true.B)
    dut.io.write_back.bits.data.expect(data.U(64.W))
    dut.io.write_back.bits.pdest.expect((40 + idx).U)
    dut.io.write_back.bits.uop.pdst.expect((40 + idx).U)
    dut.io.write_back.bits.rob_ptr.value.expect(idx.U)
    dut.io.write_back.bits.rob_ptr.flag.expect(flag.B)
    dut.io.write_back.bits.uop.rob_ptr.value.expect(idx.U)
    dut.io.write_back.bits.uop.rob_ptr.flag.expect(flag.B)
    dut.io.write_back.bits.debug_pc.expect((BigInt("80000000", 16) + idx * 4).U)
    dut.io.write_back.bits.rf_wen.expect(true.B)
    dut.io.write_back.bits.exception.expect(false.B)
  }

  private def redirect(dut: MguUnit, idx: Int, flushItself: Boolean = false,
                       flag: Boolean = false): Unit = {
    dut.io.redirect.valid.poke(true.B)
    dut.io.redirect.bits.rob_ptr.value.poke(idx.U)
    dut.io.redirect.bits.rob_ptr.flag.poke(flag.B)
    dut.io.redirect.bits.flush_itself.poke(flushItself.B)
  }

  private def waitForWriteBack(dut: MguUnit, maxCycles: Int = 64): Unit = {
    var cycles = 0
    while (!dut.io.write_back.valid.peek().litToBoolean && cycles < maxCycles) {
      dut.clock.step(1)
      cycles += 1
    }
    assert(cycles < maxCycles, s"writeback did not arrive within $maxCycles cycles")
  }

  private def issueDiv(
    dut: MguUnit,
    rs1: BigInt,
    rs2: BigInt,
    fcn_op: UInt,
    fcn_dw: Bool
  ): Unit = {
    initDut(dut)

    dut.io.req.valid.poke(true.B)
    dut.io.req.bits.uop.fu_code.foreach(_.poke(false.B))
    dut.io.req.bits.uop.fu_code(FC_DIV).poke(true.B)
    dut.io.req.bits.uop.op1_sel.poke(OP1_RS1)
    dut.io.req.bits.uop.op2_sel.poke(OP2_RS2)
    dut.io.req.bits.uop.fcn_op.poke(fcn_op)
    dut.io.req.bits.uop.fcn_dw.poke(fcn_dw)
    dut.io.req.bits.uop.dst_rtype.poke(RT_FIX)
    dut.io.req.bits.uop.pdst.poke(14.U)
    dut.io.req.bits.prs1_data.poke(rs1.U(64.W))
    dut.io.req.bits.prs2_data.poke(rs2.U(64.W))

    dut.io.req.ready.expect(true.B)
    dut.clock.step(1)
    dut.io.req.valid.poke(false.B)
  }

  private def issueMul(
    dut: MguUnit,
    rs1: BigInt,
    rs2: BigInt,
    fcn_op: UInt,
    fcn_dw: Bool
  ): Unit = {
    initDut(dut)

    dut.io.req.valid.poke(true.B)
    dut.io.req.bits.uop.fu_code.foreach(_.poke(false.B))
    dut.io.req.bits.uop.fu_code(FC_MUL).poke(true.B)
    dut.io.req.bits.uop.op1_sel.poke(OP1_RS1)
    dut.io.req.bits.uop.op2_sel.poke(OP2_RS2)
    dut.io.req.bits.uop.fcn_op.poke(fcn_op)
    dut.io.req.bits.uop.fcn_dw.poke(fcn_dw)
    dut.io.req.bits.uop.dst_rtype.poke(RT_FIX)
    dut.io.req.bits.uop.pdst.poke(14.U)
    dut.io.req.bits.prs1_data.poke(rs1.U(64.W))
    dut.io.req.bits.prs2_data.poke(rs2.U(64.W))

    dut.io.req.ready.expect(true.B)
    dut.clock.step(1)
    dut.io.req.valid.poke(false.B)
  }

  it should "return quotient 0 when unsigned divisor has bit63 set and is larger than dividend" in {
    test(new MguUnit) { dut =>
      issueDiv(
        dut,
        BigInt("ffffffffffffffec", 16),
        BigInt("fffffffffffffffa", 16),
        FN_DIVU,
        DW_64
      )

      waitForWriteBack(dut)
      dut.io.write_back.bits.data.expect(0.U)
    }
  }

  it should "complete the unsigned divide operands at the Linux boot stall point" in {
    test(new MguUnit) { dut =>
      issueDiv(
        dut,
        BigInt("00000000017f985f", 16),
        BigInt("000000000000d32f", 16),
        FN_DIVU,
        DW_64
      )

      waitForWriteBack(dut)
      dut.io.write_back.bits.data.expect(BigInt("00000000000001d1", 16).U)
    }
  }

  it should "zero-extend divuw operands before division" in {
    test(new MguUnit) { dut =>
      issueDiv(
        dut,
        BigInt("00000000ffffffec", 16),
        BigInt("0000000000000006", 16),
        FN_DIVU,
        DW_32
      )

      waitForWriteBack(dut)
      dut.io.write_back.bits.data.expect(BigInt("000000002aaaaaa7", 16).U)
    }
  }

  it should "sign-extend remuw divide-by-zero results from the low 32 bits" in {
    test(new MguUnit) { dut =>
      initDut(dut)
      request(dut, 1, BigInt("ffffffff80000000", 16), 0, FN_REMU)
      dut.io.req.bits.uop.fcn_dw.poke(DW_32)
      dut.io.req.ready.expect(true.B)
      expectResult(dut, 1, BigInt("ffffffff80000000", 16))
      dut.clock.step()
      dut.io.req.valid.poke(false.B)
      dut.io.write_back.valid.expect(false.B)
    }
  }

  it should "produce the correct unsigned high half for mulhu with high-bit operands" in {
    test(new MguUnit) { dut =>
      issueMul(
        dut,
        BigInt("ffffffff80000000", 16),
        BigInt("ffffffffffff8000", 16),
        FN_MULHU,
        DW_64
      )

      waitForWriteBack(dut)
      dut.io.write_back.bits.data.expect(BigInt("ffffffff7fff8000", 16).U)
    }
  }

  it should "publish divide-by-zero results without a local stage and sustain one completion per cycle" in {
    test(new MguUnit) { dut =>
      initDut(dut)
      for (idx <- 1 to 8) {
        request(dut, idx, 100 + idx, 0, FN_REMU)
        dut.io.req.ready.expect(true.B)
        expectResult(dut, idx, 100 + idx)
        dut.clock.step()
      }
      dut.io.req.valid.poke(false.B)
      dut.io.write_back.valid.expect(false.B)
    }
  }

  it should "discard redirected zero-divide and in-flight multiply/divide results without replaying writeback" in {
    test(new MguUnit) { dut =>
      initDut(dut)
      request(dut, 10, 110, 0, FN_REMU)
      redirect(dut, 5)
      dut.io.write_back.valid.expect(false.B)
      dut.clock.step()
      dut.io.req.valid.poke(false.B)
      dut.io.redirect.valid.poke(false.B)
      dut.io.write_back.valid.expect(false.B)

      request(dut, 10, 110, 7, FN_DIVU)
      dut.io.req.ready.expect(true.B)
      dut.clock.step()
      dut.io.req.valid.poke(false.B)
      dut.clock.step(3)
      redirect(dut, 5)
      dut.io.write_back.valid.expect(false.B)
      dut.clock.step()
      dut.io.redirect.valid.poke(false.B)
      for (_ <- 0 until 40) {
        dut.io.write_back.valid.expect(false.B)
        dut.clock.step()
      }

      request(dut, 10, 110, 3, FN_MUL, multiply = true)
      dut.io.req.ready.expect(true.B)
      dut.clock.step()
      dut.io.req.valid.poke(false.B)
      redirect(dut, 5)
      dut.clock.step()
      dut.io.redirect.valid.poke(false.B)
      for (_ <- 0 until 5) {
        dut.io.write_back.valid.expect(false.B)
        dut.clock.step()
      }

      // An older operation can still complete during a younger redirect.
      request(dut, 4, 104, 0, FN_REMU)
      redirect(dut, 5)
      expectResult(dut, 4, 104)
      dut.clock.step()
      dut.io.req.valid.poke(false.B)
      dut.io.redirect.valid.poke(false.B)
      dut.clock.step()
      dut.io.write_back.valid.expect(false.B)
    }
  }

  it should "honor flush-itself and ROB wrap before writeback arbitration" in {
    test(new MguUnit) { dut =>
      initDut(dut)
      request(dut, 5, 105, 0, FN_REMU)
      redirect(dut, 5)
      expectResult(dut, 5, 105)
      dut.io.redirect.bits.flush_itself.poke(true.B)
      dut.io.write_back.valid.expect(false.B)
      dut.clock.step()
      dut.io.req.valid.poke(false.B)
      dut.io.redirect.valid.poke(false.B)
      dut.io.write_back.valid.expect(false.B)

      request(dut, 1, 101, 0, FN_REMU, flag = true)
      redirect(dut, p(SSCoreParamsKey).robSize - 2)
      dut.io.write_back.valid.expect(false.B)
      dut.clock.step()
      dut.io.req.valid.poke(false.B)
      dut.io.redirect.valid.poke(false.B)
      dut.io.write_back.valid.expect(false.B)

      val olderIdx = p(SSCoreParamsKey).robSize - 3
      request(dut, olderIdx, 129, 0, FN_REMU)
      redirect(dut, 1, flag = true)
      expectResult(dut, olderIdx, 129)
      dut.clock.step()
      dut.io.req.valid.poke(false.B)
      dut.io.redirect.valid.poke(false.B)
      dut.io.write_back.valid.expect(false.B)
    }
  }

  it should "accept a surviving divide when a redirect flushes the previous divider tag" in {
    test(new MguUnit) { dut =>
      initDut(dut)

      // Complete a DIV and leave its ROB tag in divUopReg while the divider
      // returns to idle. A later redirect can still match that saved tag.
      request(dut, 10, 100, 7, FN_DIVU)
      dut.io.req.ready.expect(true.B)
      dut.clock.step()
      dut.io.req.valid.poke(false.B)
      waitForWriteBack(dut)
      dut.clock.step()

      // This older DIV survives the redirect, while the old completed DIV
      // named by divUopReg is flushed in the same cycle.
      request(dut, 5, 100, 7, FN_DIVU)
      redirect(dut, 10, flushItself = true)
      dut.io.req.ready.expect(true.B)
      dut.io.write_back.valid.expect(false.B)
      dut.clock.step()
      dut.io.req.valid.poke(false.B)
      dut.io.redirect.valid.poke(false.B)

      waitForWriteBack(dut)
      expectResult(dut, 5, 14)
    }
  }

  it should "preserve multiply divide and zero-divide completions through arbitration collisions" in {
    test(new MguUnit) { dut =>
      initDut(dut)
      val expected = scala.collection.mutable.Map.empty[Int, BigInt]
      var cycle = 0
      var completed = 0
      var zeroBlocked = false

      def tick(): Unit = {
        if (dut.io.write_back.valid.peek().litToBoolean) {
          val idx = dut.io.write_back.bits.rob_ptr.value.peek().litValue.toInt
          assert(expected.contains(idx), s"unexpected or duplicate completion for ROB $idx at cycle $cycle")
          expectResult(dut, idx, expected.remove(idx).get)
          completed += 1
        }
        dut.clock.step()
        cycle += 1
      }

      // The divider completes after 32 iteration cycles. A multiply burst
      // covers that completion so the divider must retain its result.
      request(dut, 1, 1000, 7, FN_DIVU)
      dut.io.req.ready.expect(true.B)
      expected(1) = 142
      tick()
      dut.io.req.valid.poke(false.B)
      while (cycle < 29) tick()
      for (idx <- 2 to 7) {
        request(dut, idx, 10 + idx, 3, FN_MUL, multiply = true)
        dut.io.req.ready.expect(true.B)
        expected(idx) = (10 + idx) * 3
        tick()
      }

      // The zero-divide request must wait behind multiply and completed
      // divide, then publish exactly once through the arbiter.
      request(dut, 8, 108, 0, FN_REMU)
      while (!dut.io.req.ready.peek().litToBoolean && cycle < 100) {
        zeroBlocked = true
        tick()
      }
      assert(cycle < 100, "zero-divide request never accepted")
      expected(8) = 108
      tick()
      dut.io.req.valid.poke(false.B)
      while (expected.nonEmpty && cycle < 110) tick()
      for (_ <- 0 until 5) tick()
      assert(zeroBlocked, "test did not exercise writeback contention")
      assert(expected.isEmpty && completed == 8, s"lost completions: $expected; count=$completed")
    }
  }
}
