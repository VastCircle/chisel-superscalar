package superscalar.frontend

import chisel3._
import chiseltest._
import org.chipsalliance.cde.config.Parameters
import org.scalatest.flatspec.AnyFlatSpec
import superscalar.common._

class FTQJalRecoveryTest extends AnyFlatSpec with ChiselScalatestTester {
  private val params = SSCoreParams(enableDifftest = false, ftqSize = 4)
  implicit val p: Parameters = Parameters.empty.alterPartial {
    case SSCoreParamsKey => params
  }

  private def clear(data: Data): Unit = data match {
    case x: Bool => x.poke(false.B)
    case x: UInt => x.poke(0.U)
    case x: SInt => x.poke(0.S)
    case x: Record => x.elements.values.foreach(clear)
    case x: Vec[_] => x.foreach(clear)
  }

  private def init(dut: FTQ): Unit = {
    clear(dut.io.fromBpu.s1.bits)
    clear(dut.io.fromBpu.s2.bits)
    clear(dut.io.fromIfu)
    clear(dut.io.fromBackend)
    dut.io.fromBpu.s1.valid.poke(false.B)
    dut.io.fromBpu.s2.valid.poke(false.B)
    dut.io.toIfu.req.ready.poke(false.B)
    dut.io.toIcache.req.ready.poke(true.B)
    dut.clock.step()
  }

  private def allocate(dut: FTQ, index: Int, pc: Int, predictedJal: Boolean = false): Unit = {
    clear(dut.io.fromBpu.s1.bits)
    dut.io.fromBpu.s1.valid.poke(true.B)
    dut.io.fromBpu.s1.bits.stage1Pred.valid.poke(true.B)
    val pred = dut.io.fromBpu.s1.bits.stage1Pred.bits
    pred.ftqPtr.value.poke(index.U)
    pred.pc.poke(pc.U)
    pred.predicted_pc.poke((pc + 8).U)
    pred.taken.poke(predictedJal.B)
    pred.is_jal.poke(predictedJal.B)
    pred.cfi_idx.valid.poke(predictedJal.B)
    pred.cfi_idx.bits.poke(0.U)
    dut.io.fromBpu.s1.ready.expect(true.B)
    dut.clock.step()
    dut.io.fromBpu.s1.valid.poke(false.B)
  }

  private def writeback(dut: FTQ, index: Int, mask: Int): Unit = {
    clear(dut.io.fromIfu)
    dut.io.fromIfu.valid.poke(true.B)
    for (i <- 0 until 4) {
      dut.io.fromIfu.bits.ftqPtr(i).value.poke(index.U)
      dut.io.fromIfu.bits.ftqOffset(i).poke(i.U)
      dut.io.fromIfu.bits.pcs(i).poke((0x1000 + index * 8 + i * 2).U)
      dut.io.fromIfu.bits.isRVC(i).poke(false.B)
      dut.io.fromIfu.bits.inst_mask(i).poke(((mask & (1 << i)) != 0).B)
    }
  }

  private def correction(dut: FTQ, index: Int): Unit = {
    writeback(dut, index, mask = 1)
    dut.io.fromIfu.bits.correction.valid.poke(true.B)
    dut.io.fromIfu.bits.correction.bits.ftqPtr.value.poke(index.U)
    dut.io.fromIfu.bits.correction.bits.pc.poke((0x1000 + index * 8).U)
    dut.io.fromIfu.bits.correction.bits.offset.poke(0.U)
    dut.io.fromIfu.bits.correction.bits.target.poke(0x2000.U)
    dut.io.fromIfu.bits.correction.bits.cfiType.poke(CFI_JAL)
    dut.io.fromIfu.bits.correction.bits.taken.poke(true.B)
    dut.io.fromIfu.bits.predTaken(0).poke(true.B)
    dut.io.fromIfu.bits.jalTarget.poke(0x2000.U)
  }

  private def stage2PredictedJal(dut: FTQ, index: Int): Unit = {
    clear(dut.io.fromBpu.s2.bits)
    dut.io.fromBpu.s2.valid.poke(true.B)
    dut.io.fromBpu.s2.bits.stage2Stage1Pred.valid.poke(true.B)
    dut.io.fromBpu.s2.bits.stage2Stage1Pred.bits.ftqPtr.value.poke(index.U)
    dut.io.fromBpu.s2.bits.stage2Stage1Pred.bits.pc.poke(0x1000.U)
    dut.io.fromBpu.s2.bits.stage2Stage1Pred.bits.predicted_pc.poke(0x1008.U)
    dut.io.fromBpu.s2.bits.stage2Pred.valid.poke(true.B)
    dut.io.fromBpu.s2.bits.stage2Pred.bits.ftqPtr.value.poke(index.U)
    dut.io.fromBpu.s2.bits.stage2Pred.bits.pc.poke(0x1000.U)
    dut.io.fromBpu.s2.bits.stage2Pred.bits.taken.poke(true.B)
    dut.io.fromBpu.s2.bits.stage2Pred.bits.is_jal.poke(true.B)
    dut.io.fromBpu.s2.bits.stage2Pred.bits.predicted_pc.poke(0x2000.U)
    dut.io.fromBpu.s2.bits.stage2Pred.bits.cfi_idx.valid.poke(true.B)
    dut.io.fromBpu.s2.bits.stage2Pred.bits.cfi_idx.bits.poke(0.U)
    dut.io.fromBpu.s2.bits.stage2Pred.bits.redirect.poke(true.B)
    dut.io.fromBpu.s2.bits.stage2Meta.poke(0x120.U)
    dut.io.fromBpu.s2.ready.expect(true.B)
    dut.clock.step()
    dut.io.fromBpu.s2.valid.poke(false.B)
    dut.clock.step()
  }

  behavior of "FTQ IFU-JAL recovery"

  it should "discard younger allocations and fetch the target after the retained jump" in {
    test(new FTQ).withAnnotations(Seq(VerilatorBackendAnnotation)) { dut =>
      init(dut)
      for (i <- 0 until 3) allocate(dut, i, 0x1000 + i * 8)
      correction(dut, index = 0)
      dut.io.fromBpu.s1.valid.poke(true.B)
      dut.io.fromBpu.s2.valid.poke(true.B)
      dut.io.fromBpu.s2.bits.stage2Pred.valid.poke(true.B)
      dut.io.fromBpu.s2.bits.stage2Pred.bits.redirect.poke(true.B)
      dut.io.fromBpu.s2.bits.stage2Pred.bits.ftqPtr.value.poke(2.U)
      dut.io.fromBpu.s1.ready.expect(false.B)
      dut.io.fromBpu.s2.ready.expect(false.B)
      dut.io.toIfu.flushFromBpu.s2.valid.expect(false.B)
      dut.io.toBpu.redirect.valid.expect(true.B)
      dut.io.toBpu.redirect.bits.target.expect(0x2000.U)
      dut.io.toBpu.redirect.bits.ftqPtr.value.expect(0.U)
      dut.io.toIfu.redirect.valid.expect(false.B)
      dut.io.toIcache.redirect.valid.expect(true.B)
      dut.clock.step()
      dut.io.fromIfu.valid.poke(false.B)
      dut.io.fromBpu.s1.valid.poke(false.B)
      dut.io.fromBpu.s2.valid.poke(false.B)
      dut.io.toBpu.ftqPtr.value.expect(1.U)
      dut.io.toIfu.req.valid.expect(false.B)
      dut.clock.step(2)
      allocate(dut, 1, pc = 0x2000)
      dut.io.toIfu.req.valid.expect(true.B)
      dut.io.toIfu.req.bits.startPC.expect(0x2000.U)
      dut.io.toIfu.ftqPtr.value.expect(1.U)
    }
  }

  it should "retain the wrap bit when the jump owns the last physical FTQ entry" in {
    test(new FTQ).withAnnotations(Seq(VerilatorBackendAnnotation)) { dut =>
      init(dut)
      for (i <- 0 until 4) allocate(dut, i, 0x1000 + i * 8)
      correction(dut, index = 3)
      dut.clock.step()
      dut.io.fromIfu.valid.poke(false.B)
      dut.io.toBpu.ftqPtr.value.expect(0.U)
      dut.io.toBpu.ftqPtr.flag.expect(true.B)
      dut.io.toIfu.ftqPtr.flag.expect(true.B)
      // All four older/surviving entries remain allocated until retirement.
      dut.io.fromBpu.s1.ready.expect(false.B)
    }
  }

  it should "recover across a non-power-of-two forty-entry mega FTQ boundary" in {
    implicit val p: Parameters = Parameters.empty.alterPartial {
      case SSCoreParamsKey => SSCoreConfigs("mega")
    }
    test(new FTQ).withAnnotations(Seq(VerilatorBackendAnnotation)) { dut =>
      init(dut)
      for (i <- 0 until 40) allocate(dut, i, 0x1000 + i * 16)
      correction(dut, index = 39)
      dut.clock.step()
      dut.io.fromIfu.valid.poke(false.B)
      dut.io.toBpu.ftqPtr.value.expect(0.U)
      dut.io.toBpu.ftqPtr.flag.expect(true.B)
      dut.io.toIfu.ftqPtr.value.expect(0.U)
      dut.io.toIfu.ftqPtr.flag.expect(true.B)
      dut.io.fromBpu.s1.ready.expect(false.B)
    }
  }

  it should "prioritize an older backend redirect over a simultaneous IFU correction" in {
    test(new FTQ).withAnnotations(Seq(VerilatorBackendAnnotation)) { dut =>
      init(dut)
      allocate(dut, 0, pc = 0x1000)
      correction(dut, index = 0)
      dut.io.fromBackend.redirect.valid.poke(true.B)
      dut.io.fromBackend.redirect.bits.ftqPtr.value.poke(0.U)
      dut.io.fromBackend.redirect.bits.target.poke(0x3000.U)
      dut.io.toBpu.redirect.bits.target.expect(0x3000.U)
      dut.io.toIfu.redirect.valid.expect(true.B)
      dut.io.toIcache.redirect.bits.target.expect(0x3000.U)
      dut.clock.step()
      dut.io.fromIfu.valid.poke(false.B)
      dut.io.fromBackend.redirect.valid.poke(false.B)
      dut.io.toBpu.ftqPtr.value.expect(1.U)
    }
  }

  it should "accept a false-hit correction as a not-taken non-CFI redirect" in {
    test(new FTQ).withAnnotations(Seq(VerilatorBackendAnnotation)) { dut =>
      init(dut)
      allocate(dut, 0, pc = 0x1000, predictedJal = true)
      correction(dut, index = 0)
      dut.io.fromIfu.bits.correction.bits.cfiType.poke(CFI_X)
      dut.io.fromIfu.bits.correction.bits.target.poke(0x1004.U)
      dut.io.fromIfu.bits.correction.bits.taken.poke(false.B)
      dut.io.fromIfu.bits.predTaken(0).poke(false.B)
      dut.io.fromIfu.bits.jalTarget.poke(0.U)
      dut.io.toBpu.redirect.valid.expect(true.B)
      dut.io.toBpu.redirect.bits.cfi_type.expect(CFI_X)
      dut.io.toBpu.redirect.bits.taken.expect(false.B)
      dut.io.toBpu.redirect.bits.target.expect(0x1004.U)
      dut.clock.step()
      dut.io.fromIfu.valid.poke(false.B)
      dut.io.toBpu.update.valid.expect(true.B)
      dut.io.toBpu.update.bits.invalidateUBTB.expect(true.B)
      dut.io.toBpu.update.bits.invalidateL1BTB.expect(false.B)
      dut.io.toBpu.update.bits.pc.expect(0x1000.U)
      dut.io.toBpu.update.bits.cfi_idx.bits.expect(0.U)
      dut.io.toBpu.ftqPtr.value.expect(1.U)
    }
  }

  it should "invalidate the L1BTB stage snapshot that predicted a false hit" in {
    test(new FTQ).withAnnotations(Seq(VerilatorBackendAnnotation)) { dut =>
      init(dut)
      allocate(dut, 0, pc = 0x1000)
      stage2PredictedJal(dut, index = 0)
      correction(dut, index = 0)
      dut.io.fromIfu.bits.correction.bits.cfiType.poke(CFI_X)
      dut.io.fromIfu.bits.correction.bits.target.poke(0x1004.U)
      dut.io.fromIfu.bits.correction.bits.taken.poke(false.B)
      dut.io.fromIfu.bits.predTaken(0).poke(false.B)
      dut.io.fromIfu.bits.jalTarget.poke(0.U)
      dut.clock.step()
      dut.io.fromIfu.valid.poke(false.B)
      dut.io.toBpu.update.valid.expect(true.B)
      dut.io.toBpu.update.bits.invalidateUBTB.expect(false.B)
      dut.io.toBpu.update.bits.invalidateL1BTB.expect(true.B)
      dut.io.toBpu.update.bits.pc.expect(0x1000.U)
      dut.io.toBpu.update.bits.stage2Meta.expect(0.U)
    }
  }

  it should "keep an incomplete last instruction allocated until the upper half retires" in {
    test(new FTQ).withAnnotations(Seq(VerilatorBackendAnnotation)) { dut =>
      init(dut)
      allocate(dut, 0, pc = 0x1000)
      writeback(dut, index = 0, mask = 7)
      dut.io.fromIfu.bits.trailingHalf.valid.poke(true.B)
      dut.io.fromIfu.bits.trailingHalf.bits.value.poke(0.U)
      dut.clock.step()
      dut.io.fromIfu.valid.poke(false.B)
      for (slot <- 0 until 3) {
        dut.io.fromBackend.commit(0).valid.poke(true.B)
        dut.io.fromBackend.commit(0).pc.poke((0x1000 + slot * 2).U)
        dut.clock.step()
      }
      dut.io.fromBackend.commit(0).valid.poke(false.B)
      dut.clock.step(2)
      for (i <- 1 until 4) allocate(dut, i, 0x1000 + i * 8)
      dut.io.fromBpu.s1.ready.expect(false.B)

      // The assembled edge instruction owns slot 3 of the old entry.
      writeback(dut, index = 0, mask = 1)
      dut.io.fromIfu.bits.ftqOffset(0).poke(3.U)
      dut.io.fromIfu.bits.pcs(0).poke(0x1006.U)
      dut.clock.step()
      dut.io.fromIfu.valid.poke(false.B)
      dut.io.fromBpu.s1.ready.expect(false.B)
      dut.io.fromBackend.commit(0).valid.poke(true.B)
      dut.io.fromBackend.commit(0).pc.poke(0x1006.U)
      dut.clock.step()
      dut.io.fromBackend.commit(0).valid.poke(false.B)
      dut.clock.step(2)
      dut.io.fromBpu.s1.ready.expect(true.B)
    }
  }
}
