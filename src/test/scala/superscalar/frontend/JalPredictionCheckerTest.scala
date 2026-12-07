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
    dut.io.validMask.poke(15.U)
    for (i <- 0 until 4) {
      dut.io.exceptions(i).poke(false.B)
      dut.io.pc(i).poke((0x1000 + 2 * i).U)
      dut.io.isRVC(i).poke(false.B)
      dut.io.branches(i).cfi_type.poke(0.U)
      dut.io.branches(i).target.poke(0x1100.U)
      dut.io.branches(i).is_call.poke(false.B)
      dut.io.branches(i).is_ret.poke(false.B)
      dut.io.predTaken(i).poke(false.B)
      dut.io.predTarget(i).poke(0.U)
    }
  }

  behavior of "JalPredictionChecker"

  it should "prefer the first raw-taken conditional to a younger JAL and respect older stops" in {
    test(new JalPredictionChecker(enableConditional = true)) { dut =>
      init(dut)
      dut.io.rawPrediction.get.valid.poke(15.U)
      dut.io.rawPrediction.get.taken.poke(2.U)
      dut.io.branches(1).cfi_type.poke(CFI_BR)
      dut.io.branches(3).cfi_type.poke(CFI_JAL)
      dut.io.cfiSlot.expect(1.U)
      dut.io.cfiType.expect(CFI_BR)
      dut.io.correctedMask.expect(3.U)
      dut.io.predTaken(0).poke(true.B)
      dut.io.branches(0).cfi_type.poke(CFI_JALR)
      dut.io.hasCfi.expect(false.B)
      dut.io.predTaken(0).poke(false.B)
      dut.io.exceptions(0).poke(true.B)
      dut.io.hasCfi.expect(false.B)
    }
  }

  it should "keep the first direct jump and repair its mask and metadata" in {
    test(new JalPredictionChecker) { dut =>
      init(dut)
      dut.io.branches(1).cfi_type.poke(2.U)
      dut.io.branches(3).cfi_type.poke(2.U)
      dut.io.hasJal.expect(true.B)
      dut.io.jalSlot.expect(1.U)
      dut.io.correctedMask.expect(3.U)
      dut.io.missingPrediction.expect(true.B)
      dut.io.correctedTaken(1).expect(true.B)
      dut.io.correctedTaken(3).expect(false.B)
      dut.io.correctedTarget(1).expect(0x1100.U)
    }
  }

  it should "distinguish a missing prediction from a wrong and a correct target" in {
    test(new JalPredictionChecker) { dut =>
      init(dut)
      dut.io.branches(2).cfi_type.poke(2.U)
      dut.io.missingPrediction.expect(true.B)
      dut.io.wrongTarget.expect(false.B)
      dut.io.predTaken(2).poke(true.B)
      dut.io.predTarget(2).poke(0x1200.U)
      dut.io.missingPrediction.expect(false.B)
      dut.io.wrongTarget.expect(true.B)
      dut.io.predTarget(2).poke(0x1100.U)
      dut.io.wrongTarget.expect(false.B)
      dut.io.correctedMask.expect(7.U)
    }
  }

  it should "respect older taken predictions and exceptions" in {
    test(new JalPredictionChecker) { dut =>
      init(dut)
      dut.io.branches(2).cfi_type.poke(2.U)
      dut.io.predTaken(0).poke(true.B)
      dut.io.hasJal.expect(false.B)
      dut.io.predTaken(0).poke(false.B)
      dut.io.exceptions(0).poke(true.B)
      dut.io.hasJal.expect(false.B)
      dut.io.exceptions(0).poke(false.B)
      dut.io.exceptions(3).poke(true.B)
      dut.io.hasJal.expect(true.B)
    }
  }

  it should "repair a stale BTB hit on a non-CFI instruction to its sequential successor" in {
    test(new JalPredictionChecker(enableConditional = true)) { dut =>
      init(dut)
      dut.io.predTaken(1).poke(true.B)
      dut.io.hasCfi.expect(true.B)
      dut.io.falsePrediction.expect(true.B)
      dut.io.cfiSlot.expect(1.U)
      dut.io.cfiType.expect(CFI_X)
      dut.io.cfiTarget.expect(0x1006.U)
      dut.io.missingPrediction.expect(false.B)
      dut.io.wrongTarget.expect(false.B)
      dut.io.correctedMask.expect(3.U)
      dut.io.correctedTaken(1).expect(false.B)
    }
  }

  it should "ignore indirect jumps and invalid or faulting direct jumps" in {
    test(new JalPredictionChecker) { dut =>
      init(dut)
      dut.io.branches(2).cfi_type.poke(3.U)
      dut.io.hasJal.expect(false.B)
      dut.io.branches(2).cfi_type.poke(2.U)
      dut.io.validMask.poke(3.U)
      dut.io.hasJal.expect(false.B)
      dut.io.validMask.poke(15.U)
      dut.io.exceptions(2).poke(true.B)
      dut.io.hasJal.expect(false.B)
    }
  }
}

class JalPredictionCheckerMegaTest extends AnyFlatSpec with ChiselScalatestTester {
  implicit val p: Parameters = Parameters.empty.alterPartial {
    case SSCoreParamsKey => SSCoreConfigs("mega")
  }

  it should "repair the last of eight parcel slots without truncating its index" in {
    test(new JalPredictionChecker) { dut =>
      dut.io.validMask.poke(255.U)
      for (i <- 0 until 8) {
        dut.io.exceptions(i).poke(false.B)
        dut.io.pc(i).poke((0x1000 + 2 * i).U)
        dut.io.isRVC(i).poke(false.B)
        dut.io.branches(i).cfi_type.poke((if (i == 7) 2 else 0).U)
        dut.io.branches(i).target.poke(0x1002.U)
        dut.io.branches(i).is_call.poke(false.B)
        dut.io.branches(i).is_ret.poke(false.B)
        dut.io.predTaken(i).poke(false.B)
        dut.io.predTarget(i).poke(0.U)
      }
      dut.io.jalSlot.expect(7.U)
      dut.io.correctedMask.expect(255.U)
      dut.io.correctedTaken(7).expect(true.B)
      dut.io.correctedTarget(7).expect(0x1002.U)
    }
  }
}
