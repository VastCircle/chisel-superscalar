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

  private def initDut(dut: MguUnit): Unit = {
    dut.io.req.valid.poke(false.B)
    dut.io.req.bits.uop.poke(0.U.asTypeOf(dut.io.req.bits.uop))
    dut.io.req.bits.prs1_data.poke(0.U)
    dut.io.req.bits.prs2_data.poke(0.U)
    dut.io.req.bits.prs3_data.poke(0.U)
    dut.io.redirect.valid.poke(false.B)
    dut.io.redirect.bits.poke(0.U.asTypeOf(dut.io.redirect.bits))
  }

  private def waitForWriteBack(dut: MguUnit, maxCycles: Int = 64): Unit = {
    var cycles = 0
    while (!dut.io.writeBack.valid.peek().litToBoolean && cycles < maxCycles) {
      dut.clock.step(1)
      cycles += 1
    }
    assert(cycles < maxCycles, s"writeback did not arrive within $maxCycles cycles")
  }

  private def issueDiv(
    dut: MguUnit,
    rs1: BigInt,
    rs2: BigInt,
    fcnOp: UInt,
    fcnDw: Bool
  ): Unit = {
    initDut(dut)

    dut.io.req.valid.poke(true.B)
    dut.io.req.bits.uop.fu_code.foreach(_.poke(false.B))
    dut.io.req.bits.uop.fu_code(FC_DIV).poke(true.B)
    dut.io.req.bits.uop.op1_sel.poke(OP1_RS1)
    dut.io.req.bits.uop.op2_sel.poke(OP2_RS2)
    dut.io.req.bits.uop.fcn_op.poke(fcnOp)
    dut.io.req.bits.uop.fcn_dw.poke(fcnDw)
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
    fcnOp: UInt,
    fcnDw: Bool
  ): Unit = {
    initDut(dut)

    dut.io.req.valid.poke(true.B)
    dut.io.req.bits.uop.fu_code.foreach(_.poke(false.B))
    dut.io.req.bits.uop.fu_code(FC_MUL).poke(true.B)
    dut.io.req.bits.uop.op1_sel.poke(OP1_RS1)
    dut.io.req.bits.uop.op2_sel.poke(OP2_RS2)
    dut.io.req.bits.uop.fcn_op.poke(fcnOp)
    dut.io.req.bits.uop.fcn_dw.poke(fcnDw)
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
      dut.io.writeBack.bits.data.expect(0.U)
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
      dut.io.writeBack.bits.data.expect(BigInt("000000002aaaaaa7", 16).U)
    }
  }

  it should "sign-extend remuw divide-by-zero results from the low 32 bits" in {
    test(new MguUnit) { dut =>
      issueDiv(
        dut,
        BigInt("ffffffff80000000", 16),
        BigInt("0000000000000000", 16),
        FN_REMU,
        DW_32
      )

      waitForWriteBack(dut)
      dut.io.writeBack.bits.data.expect(BigInt("ffffffff80000000", 16).U)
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
      dut.io.writeBack.bits.data.expect(BigInt("ffffffff7fff8000", 16).U)
    }
  }
}
