package superscalar.backend.exu

import chisel3._
import chiseltest._
import org.chipsalliance.cde.config.Parameters
import org.scalatest.flatspec.AnyFlatSpec
import superscalar.common._

class BruUnitResultTest extends AnyFlatSpec with ChiselScalatestTester {
  implicit val p: Parameters = Parameters.empty.alterPartial {
    case SSCoreParamsKey => SSCoreParams()
  }

  private def zero(data: Data): Unit = data match {
    case value: Bool => value.poke(false.B)
    case value: UInt => value.poke(0.U)
    case value: SInt => value.poke(0.S)
    case record: Record => record.elements.values.foreach(zero)
    case vector: Vec[_] => vector.foreach(zero)
  }

  private def packed(inst: BigInt): BigInt =
    (((inst >> 25) & 0x7f) << 13) | (((inst >> 20) & 0x1f) << 8) | ((inst >> 12) & 0xff)

  private val mask64 = (BigInt(1) << 64) - 1

  behavior of "BruUnit dedicated result paths"

  it should "return PC plus the instruction length for JAL and JALR" in {
    test(new BruUnit) { dut =>
      zero(dut.io.req.bits)
      zero(dut.io.redirect)
      dut.io.req.valid.poke(true.B)
      dut.io.req.bits.uop.dst_rtype.poke(RT_FIX)
      dut.io.write_back.valid.expect(false.B)
      for (kind <- Seq(B_J, B_JR); rvc <- Seq(false, true);
           pc <- Seq(BigInt("80000000", 16), BigInt("ffffff8000", 16))) {
        val pc64 = if (pc.testBit(39)) pc - (BigInt(1) << 40) else pc
        dut.io.req.bits.uop.br_type.poke(kind)
        dut.io.req.bits.uop.imm_sel.poke(if (kind.litValue == B_J.litValue) IS_J else IS_I)
        dut.io.req.bits.uop.pc.poke(pc.U)
        dut.io.req.bits.uop.is_rvc.poke(rvc.B)
        dut.io.req.bits.prs1_data.poke(0x1234.U)
        dut.clock.step()
        dut.io.write_back.valid.expect(true.B)
        dut.io.write_back.bits.data.expect(((pc64 + (if (rvc) 2 else 4)) & mask64).U)
      }
    }
  }

  it should "sign extend both PC and U immediate for AUIPC" in {
    test(new BruUnit) { dut =>
      zero(dut.io.req.bits)
      zero(dut.io.redirect)
      dut.io.req.valid.poke(true.B)
      dut.io.req.bits.uop.br_type.poke(B_N)
      dut.io.req.bits.uop.imm_sel.poke(IS_U)
      dut.io.req.bits.uop.dst_rtype.poke(RT_FIX)
      for (pc <- Seq(BigInt("80000000", 16), BigInt("ffffff8000", 16));
           offset <- Seq(BigInt(0), BigInt("12345000", 16), BigInt("80000000", 16), BigInt("fffff000", 16))) {
        val pc64 = if (pc.testBit(39)) pc - (BigInt(1) << 40) else pc
        val signedOffset = if (offset.testBit(31)) offset - (BigInt(1) << 32) else offset
        dut.io.req.bits.uop.pc.poke(pc.U)
        dut.io.req.bits.uop.imm_packed.poke(packed(offset | 0x17).U)
        dut.clock.step()
        dut.io.write_back.bits.data.expect(((pc64 + signedOffset) & mask64).U)
        dut.io.write_back.bits.redirect.valid.expect(false.B)
      }
    }
  }

  it should "preserve conditional comparison and produce no unused ALU result" in {
    test(new BruUnit) { dut =>
      zero(dut.io.req.bits)
      zero(dut.io.redirect)
      dut.io.req.valid.poke(true.B)
      dut.io.req.bits.uop.pc.poke(0x80000000L.U)
      dut.io.req.bits.uop.dst_rtype.poke(RT_X)
      dut.io.req.bits.uop.imm_sel.poke(IS_B)
      // beq x0, x0, +8: packed immediate uses the same layout as Decode.
      val inst = BigInt(0x00000463L)
      val immPacked = (((inst >> 25) & 0x7f) << 13) |
        (((inst >> 7) & 0x1f) << 8) | ((inst >> 12) & 0xff)
      dut.io.req.bits.uop.imm_packed.poke(immPacked.U)
      val cases = Seq(
        (B_EQ, BigInt(7), BigInt(7), true),
        (B_NE, BigInt(7), BigInt(7), false),
        (B_LT, mask64, BigInt(1), true),
        (B_GE, mask64, BigInt(1), false),
        (B_LTU, mask64, BigInt(1), false),
        (B_GEU, mask64, BigInt(1), true)
      )
      for ((kind, lhs, rhs, taken) <- cases) {
        dut.io.req.bits.uop.br_type.poke(kind)
        dut.io.req.bits.prs1_data.poke(lhs.U)
        dut.io.req.bits.prs2_data.poke(rhs.U)
        dut.io.req.bits.uop.pred_taken.poke(taken.B)
        dut.io.req.bits.uop.pred_target.poke((if (taken) 0x80000008L else 0x80000004L).U)
        dut.clock.step()
        dut.io.write_back.bits.data.expect(0.U)
        dut.io.write_back.bits.rf_wen.expect(false.B)
        dut.io.write_back.bits.redirect.bits.taken.expect(taken.B)
        dut.io.write_back.bits.redirect.valid.expect(false.B)
      }
    }
  }

  it should "keep JALR target alignment separate from link data" in {
    test(new BruUnit) { dut =>
      zero(dut.io.req.bits)
      zero(dut.io.redirect)
      dut.io.req.valid.poke(true.B)
      dut.io.req.bits.uop.pc.poke(0x80000000L.U)
      dut.io.req.bits.uop.br_type.poke(B_JR)
      dut.io.req.bits.uop.imm_sel.poke(IS_I)
      dut.io.req.bits.uop.imm_packed.poke(packed(BigInt("ffe080e7", 16)).U)
      dut.io.req.bits.prs1_data.poke(0x1001.U)
      dut.io.req.bits.uop.pred_taken.poke(true.B)
      dut.io.req.bits.uop.pred_target.poke(0xffe.U)
      dut.clock.step()
      dut.io.write_back.bits.redirect.bits.target.expect(0xffe.U)
      dut.io.write_back.bits.redirect.valid.expect(false.B)
      dut.io.write_back.bits.data.expect(0x80000004L.U)
    }
  }
}
