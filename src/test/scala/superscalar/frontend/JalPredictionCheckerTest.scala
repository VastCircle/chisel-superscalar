package superscalar.frontend

import chisel3._
import chiseltest._
import org.chipsalliance.cde.config.Parameters
import org.scalatest.flatspec.AnyFlatSpec
import superscalar.common._

class JalPredictionCheckerTest extends AnyFlatSpec with ChiselScalatestTester {
  implicit val p: Parameters = Parameters.empty.alterPartial {
    case SSCoreParamsKey => SSCoreParams()
  }

  private def init(dut: JalPredictionChecker): Unit = {
    dut.io.valid_mask.poke(15.U)
    for (i <- 0 until 4) {
      dut.io.exceptions(i).poke(false.B)
      dut.io.pc(i).poke((0x1000 + 2 * i).U)
      dut.io.is_rvc(i).poke(false.B)
      dut.io.branches(i).cfi_type.poke(0.U)
      dut.io.branches(i).target.poke(0x1100.U)
      dut.io.branches(i).is_call.poke(false.B)
      dut.io.branches(i).is_ret.poke(false.B)
      dut.io.pred_taken(i).poke(false.B)
      dut.io.pred_target(i).poke(0.U)
    }
  }

  behavior of "JalPredictionChecker"

  it should "prefer the first raw-taken conditional to a younger JAL and respect older stops" in {
    test(new JalPredictionChecker(enableConditional = true)) { dut =>
      init(dut)
      dut.io.raw_prediction.get.valid.poke(15.U)
      dut.io.raw_prediction.get.taken.poke(2.U)
      dut.io.branches(1).cfi_type.poke(CFI_BR)
      dut.io.branches(3).cfi_type.poke(CFI_JAL)
      dut.io.cfi_slot.expect(1.U)
      dut.io.cfi_type.expect(CFI_BR)
      dut.io.corrected_mask.expect(3.U)
      dut.io.pred_taken(0).poke(true.B)
      dut.io.branches(0).cfi_type.poke(CFI_JALR)
      dut.io.has_cfi.expect(false.B)
      dut.io.pred_taken(0).poke(false.B)
      dut.io.exceptions(0).poke(true.B)
      dut.io.has_cfi.expect(false.B)
    }
  }

  it should "keep the first direct jump and repair its mask and metadata" in {
    test(new JalPredictionChecker) { dut =>
      init(dut)
      dut.io.branches(1).cfi_type.poke(2.U)
      dut.io.branches(3).cfi_type.poke(2.U)
      dut.io.has_jal.expect(true.B)
      dut.io.jal_slot.expect(1.U)
      dut.io.corrected_mask.expect(3.U)
      dut.io.missing_prediction.expect(true.B)
      dut.io.corrected_taken(1).expect(true.B)
      dut.io.corrected_taken(3).expect(false.B)
      dut.io.corrected_target(1).expect(0x1100.U)
    }
  }

  it should "distinguish a missing prediction from a wrong and a correct target" in {
    test(new JalPredictionChecker) { dut =>
      init(dut)
      dut.io.branches(2).cfi_type.poke(2.U)
      dut.io.missing_prediction.expect(true.B)
      dut.io.wrong_target.expect(false.B)
      dut.io.pred_taken(2).poke(true.B)
      dut.io.pred_target(2).poke(0x1200.U)
      dut.io.missing_prediction.expect(false.B)
      dut.io.wrong_target.expect(true.B)
      dut.io.pred_target(2).poke(0x1100.U)
      dut.io.wrong_target.expect(false.B)
      dut.io.corrected_mask.expect(7.U)
    }
  }

  it should "respect older taken predictions and exceptions" in {
    test(new JalPredictionChecker) { dut =>
      init(dut)
      dut.io.branches(2).cfi_type.poke(2.U)
      dut.io.pred_taken(0).poke(true.B)
      dut.io.has_jal.expect(false.B)
      dut.io.pred_taken(0).poke(false.B)
      dut.io.exceptions(0).poke(true.B)
      dut.io.has_jal.expect(false.B)
      dut.io.exceptions(0).poke(false.B)
      dut.io.exceptions(3).poke(true.B)
      dut.io.has_jal.expect(true.B)
    }
  }

  it should "repair a stale BTB hit on a non-CFI instruction to its sequential successor" in {
    test(new JalPredictionChecker(enableConditional = true)) { dut =>
      init(dut)
      dut.io.pred_taken(1).poke(true.B)
      dut.io.has_cfi.expect(true.B)
      dut.io.false_prediction.expect(true.B)
      dut.io.cfi_slot.expect(1.U)
      dut.io.cfi_type.expect(CFI_X)
      dut.io.cfi_target.expect(0x1006.U)
      dut.io.missing_prediction.expect(false.B)
      dut.io.wrong_target.expect(false.B)
      dut.io.corrected_mask.expect(3.U)
      dut.io.corrected_taken(1).expect(false.B)
    }
  }

  it should "ignore indirect jumps and invalid or faulting direct jumps" in {
    test(new JalPredictionChecker) { dut =>
      init(dut)
      dut.io.branches(2).cfi_type.poke(3.U)
      dut.io.has_jal.expect(false.B)
      dut.io.branches(2).cfi_type.poke(2.U)
      dut.io.valid_mask.poke(3.U)
      dut.io.has_jal.expect(false.B)
      dut.io.valid_mask.poke(15.U)
      dut.io.exceptions(2).poke(true.B)
      dut.io.has_jal.expect(false.B)
    }
  }
}

class JalPredictionCheckerMegaTest extends AnyFlatSpec with ChiselScalatestTester {
  implicit val p: Parameters = Parameters.empty.alterPartial {
    case SSCoreParamsKey => SSCoreConfigs("mega")
  }

  it should "repair the last of eight parcel slots without truncating its index" in {
    test(new JalPredictionChecker) { dut =>
      dut.io.valid_mask.poke(255.U)
      for (i <- 0 until 8) {
        dut.io.exceptions(i).poke(false.B)
        dut.io.pc(i).poke((0x1000 + 2 * i).U)
        dut.io.is_rvc(i).poke(false.B)
        dut.io.branches(i).cfi_type.poke((if (i == 7) 2 else 0).U)
        dut.io.branches(i).target.poke(0x1002.U)
        dut.io.branches(i).is_call.poke(false.B)
        dut.io.branches(i).is_ret.poke(false.B)
        dut.io.pred_taken(i).poke(false.B)
        dut.io.pred_target(i).poke(0.U)
      }
      dut.io.jal_slot.expect(7.U)
      dut.io.corrected_mask.expect(255.U)
      dut.io.corrected_taken(7).expect(true.B)
      dut.io.corrected_target(7).expect(0x1002.U)
    }
  }
}
