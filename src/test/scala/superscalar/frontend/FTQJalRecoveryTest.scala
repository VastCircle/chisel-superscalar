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
    case x if chisel3.reflect.DataMirror.directionOf(x) == ActualDirection.Output => ()
    case x: Bool => x.poke(false.B)
    case x: UInt => x.poke(0.U)
    case x: SInt => x.poke(0.S)
    case x: Record => x.elements.values.foreach(clear)
    case x: Vec[_] => x.foreach(clear)
  }

  private def init(dut: FTQ): Unit = {
    dut.io.to_bpu.update.ready.poke(true.B)
    clear(dut.io.from_bpu.s1.bits)
    clear(dut.io.from_bpu.s2.bits)
    clear(dut.io.from_ifu)
    clear(dut.io.from_backend)
    dut.io.from_bpu.s1.valid.poke(false.B)
    dut.io.from_bpu.s2.valid.poke(false.B)
    dut.io.to_ifu.req.ready.poke(false.B)
    dut.io.to_icache.req.ready.poke(true.B)
    dut.clock.step()
  }

  private def allocate(dut: FTQ, index: Int, pc: Int, predictedJal: Boolean = false): Unit = {
    clear(dut.io.from_bpu.s1.bits)
    dut.io.from_bpu.s1.valid.poke(true.B)
    dut.io.from_bpu.s1.bits.stage1_pred.valid.poke(true.B)
    val pred = dut.io.from_bpu.s1.bits.stage1_pred.bits
    pred.ftq_ptr.value.poke(index.U)
    pred.pc.poke(pc.U)
    pred.predicted_pc.poke((pc + 8).U)
    pred.taken.poke(predictedJal.B)
    pred.is_jal.poke(predictedJal.B)
    pred.cfi_idx.valid.poke(predictedJal.B)
    pred.cfi_idx.bits.poke(0.U)
    dut.io.from_bpu.s1.ready.expect(true.B)
    dut.clock.step()
    dut.io.from_bpu.s1.valid.poke(false.B)
  }

  private def writeback(dut: FTQ, index: Int, mask: Int): Unit = {
    clear(dut.io.from_ifu)
    dut.io.from_ifu.valid.poke(true.B)
    for (i <- 0 until 4) {
      dut.io.from_ifu.bits.ftq_ptr(i).value.poke(index.U)
      dut.io.from_ifu.bits.ftq_offset(i).poke(i.U)
      dut.io.from_ifu.bits.pcs(i).poke((0x1000 + index * 8 + i * 2).U)
      dut.io.from_ifu.bits.is_rvc(i).poke(false.B)
      dut.io.from_ifu.bits.inst_mask(i).poke(((mask & (1 << i)) != 0).B)
    }
  }

  private def correction(dut: FTQ, index: Int): Unit = {
    writeback(dut, index, mask = 1)
    dut.io.from_ifu.bits.correction.valid.poke(true.B)
    dut.io.from_ifu.bits.correction.bits.ftq_ptr.value.poke(index.U)
    dut.io.from_ifu.bits.correction.bits.pc.poke((0x1000 + index * 8).U)
    dut.io.from_ifu.bits.correction.bits.offset.poke(0.U)
    dut.io.from_ifu.bits.correction.bits.target.poke(0x2000.U)
    dut.io.from_ifu.bits.correction.bits.cfi_type.poke(CFI_JAL)
    dut.io.from_ifu.bits.correction.bits.taken.poke(true.B)
    dut.io.from_ifu.bits.pred_taken(0).poke(true.B)
    dut.io.from_ifu.bits.jal_target.poke(0x2000.U)
  }

  private def stage2PredictedJal(dut: FTQ, index: Int): Unit = {
    clear(dut.io.from_bpu.s2.bits)
    dut.io.from_bpu.s2.valid.poke(true.B)
    dut.io.from_bpu.s2.bits.stage2_stage1_pred.valid.poke(true.B)
    dut.io.from_bpu.s2.bits.stage2_stage1_pred.bits.ftq_ptr.value.poke(index.U)
    dut.io.from_bpu.s2.bits.stage2_stage1_pred.bits.pc.poke(0x1000.U)
    dut.io.from_bpu.s2.bits.stage2_stage1_pred.bits.predicted_pc.poke(0x1008.U)
    dut.io.from_bpu.s2.bits.stage2_pred.valid.poke(true.B)
    dut.io.from_bpu.s2.bits.stage2_pred.bits.ftq_ptr.value.poke(index.U)
    dut.io.from_bpu.s2.bits.stage2_pred.bits.pc.poke(0x1000.U)
    dut.io.from_bpu.s2.bits.stage2_pred.bits.taken.poke(true.B)
    dut.io.from_bpu.s2.bits.stage2_pred.bits.is_jal.poke(true.B)
    dut.io.from_bpu.s2.bits.stage2_pred.bits.predicted_pc.poke(0x2000.U)
    dut.io.from_bpu.s2.bits.stage2_pred.bits.cfi_idx.valid.poke(true.B)
    dut.io.from_bpu.s2.bits.stage2_pred.bits.cfi_idx.bits.poke(0.U)
    dut.io.from_bpu.s2.bits.stage2_pred.bits.redirect.poke(true.B)
    dut.io.from_bpu.s2.bits.stage2_meta.poke(0x120.U)
    dut.io.from_bpu.s2.ready.expect(true.B)
    dut.clock.step()
    dut.io.from_bpu.s2.valid.poke(false.B)
    dut.clock.step()
  }

  behavior of "FTQ IFU-JAL recovery"

  it should "discard younger allocations and fetch the target after the retained jump" in {
    test(new FTQ).withAnnotations(Seq(VerilatorBackendAnnotation)) { dut =>
      init(dut)
      for (i <- 0 until 3) allocate(dut, i, 0x1000 + i * 8)
      correction(dut, index = 0)
      dut.io.from_bpu.s1.valid.poke(true.B)
      dut.io.from_bpu.s2.valid.poke(true.B)
      dut.io.from_bpu.s2.bits.stage2_pred.valid.poke(true.B)
      dut.io.from_bpu.s2.bits.stage2_pred.bits.redirect.poke(true.B)
      dut.io.from_bpu.s2.bits.stage2_pred.bits.ftq_ptr.value.poke(2.U)
      dut.io.from_bpu.s1.ready.expect(false.B)
      dut.io.from_bpu.s2.ready.expect(false.B)
      dut.io.to_ifu.flush_from_bpu.s2.valid.expect(false.B)
      dut.io.to_bpu.redirect.valid.expect(true.B)
      dut.io.to_bpu.redirect.bits.target.expect(0x2000.U)
      dut.io.to_bpu.redirect.bits.ftq_ptr.value.expect(0.U)
      dut.io.to_ifu.redirect.valid.expect(false.B)
      dut.io.to_icache.redirect.valid.expect(true.B)
      dut.clock.step()
      dut.io.from_ifu.valid.poke(false.B)
      dut.io.from_bpu.s1.valid.poke(false.B)
      dut.io.from_bpu.s2.valid.poke(false.B)
      dut.io.to_bpu.ftq_ptr.value.expect(1.U)
      dut.io.to_ifu.req.valid.expect(false.B)
      dut.clock.step(2)
      allocate(dut, 1, pc = 0x2000)
      dut.io.to_ifu.req.valid.expect(true.B)
      dut.io.to_ifu.req.bits.start_pc.expect(0x2000.U)
      dut.io.to_ifu.ftq_ptr.value.expect(1.U)
    }
  }

  it should "retain the wrap bit when the jump owns the last physical FTQ entry" in {
    test(new FTQ).withAnnotations(Seq(VerilatorBackendAnnotation)) { dut =>
      init(dut)
      for (i <- 0 until 4) allocate(dut, i, 0x1000 + i * 8)
      correction(dut, index = 3)
      dut.clock.step()
      dut.io.from_ifu.valid.poke(false.B)
      dut.io.to_bpu.ftq_ptr.value.expect(0.U)
      dut.io.to_bpu.ftq_ptr.flag.expect(true.B)
      dut.io.to_ifu.ftq_ptr.flag.expect(true.B)
      // All four older/surviving entries remain allocated until retirement.
      dut.io.from_bpu.s1.ready.expect(false.B)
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
      dut.io.from_ifu.valid.poke(false.B)
      dut.io.to_bpu.ftq_ptr.value.expect(0.U)
      dut.io.to_bpu.ftq_ptr.flag.expect(true.B)
      dut.io.to_ifu.ftq_ptr.value.expect(0.U)
      dut.io.to_ifu.ftq_ptr.flag.expect(true.B)
      dut.io.from_bpu.s1.ready.expect(false.B)
    }
  }

  it should "prioritize an older backend redirect over a simultaneous IFU correction" in {
    test(new FTQ).withAnnotations(Seq(VerilatorBackendAnnotation)) { dut =>
      init(dut)
      allocate(dut, 0, pc = 0x1000)
      correction(dut, index = 0)
      dut.io.from_backend.redirect.valid.poke(true.B)
      dut.io.from_backend.redirect.bits.ftq_ptr.value.poke(0.U)
      dut.io.from_backend.redirect.bits.target.poke(0x3000.U)
      dut.io.to_bpu.redirect.bits.target.expect(0x3000.U)
      dut.io.to_ifu.redirect.valid.expect(true.B)
      dut.io.to_icache.redirect.bits.target.expect(0x3000.U)
      dut.clock.step()
      dut.io.from_ifu.valid.poke(false.B)
      dut.io.from_backend.redirect.valid.poke(false.B)
      dut.io.to_bpu.ftq_ptr.value.expect(1.U)
    }
  }

  it should "accept a false-hit correction as a not-taken non-CFI redirect" in {
    test(new FTQ).withAnnotations(Seq(VerilatorBackendAnnotation)) { dut =>
      init(dut)
      allocate(dut, 0, pc = 0x1000, predictedJal = true)
      correction(dut, index = 0)
      dut.io.from_ifu.bits.correction.bits.cfi_type.poke(CFI_X)
      dut.io.from_ifu.bits.correction.bits.target.poke(0x1004.U)
      dut.io.from_ifu.bits.correction.bits.taken.poke(false.B)
      dut.io.from_ifu.bits.pred_taken(0).poke(false.B)
      dut.io.from_ifu.bits.jal_target.poke(0.U)
      dut.io.to_bpu.redirect.valid.expect(true.B)
      dut.io.to_bpu.redirect.bits.cfi_type.expect(CFI_X)
      dut.io.to_bpu.redirect.bits.taken.expect(false.B)
      dut.io.to_bpu.redirect.bits.target.expect(0x1004.U)
      dut.clock.step()
      dut.io.from_ifu.valid.poke(false.B)
      dut.clock.step() // Complete the synchronous metadata join into the update FIFO.
      dut.io.to_bpu.update.valid.expect(true.B)
      dut.io.to_bpu.update.bits.invalidate_ubtb.expect(true.B)
      dut.io.to_bpu.update.bits.invalidate_l1_btb.expect(false.B)
      dut.io.to_bpu.update.bits.pc.expect(0x1000.U)
      dut.io.to_bpu.update.bits.cfi_idx.bits.expect(0.U)
      dut.io.to_bpu.ftq_ptr.value.expect(1.U)
    }
  }

  it should "invalidate the L1BTB stage snapshot that predicted a false hit" in {
    test(new FTQ).withAnnotations(Seq(VerilatorBackendAnnotation)) { dut =>
      init(dut)
      allocate(dut, 0, pc = 0x1000)
      stage2PredictedJal(dut, index = 0)
      correction(dut, index = 0)
      dut.io.from_ifu.bits.correction.bits.cfi_type.poke(CFI_X)
      dut.io.from_ifu.bits.correction.bits.target.poke(0x1004.U)
      dut.io.from_ifu.bits.correction.bits.taken.poke(false.B)
      dut.io.from_ifu.bits.pred_taken(0).poke(false.B)
      dut.io.from_ifu.bits.jal_target.poke(0.U)
      dut.clock.step()
      dut.io.from_ifu.valid.poke(false.B)
      dut.clock.step() // Complete the synchronous metadata join into the update FIFO.
      dut.io.to_bpu.update.valid.expect(true.B)
      dut.io.to_bpu.update.bits.invalidate_ubtb.expect(false.B)
      dut.io.to_bpu.update.bits.invalidate_l1_btb.expect(true.B)
      dut.io.to_bpu.update.bits.pc.expect(0x1000.U)
      dut.io.to_bpu.update.bits.stage2_meta.expect(0.U)
    }
  }

  it should "keep an incomplete last instruction allocated until the upper half retires" in {
    test(new FTQ).withAnnotations(Seq(VerilatorBackendAnnotation)) { dut =>
      init(dut)
      allocate(dut, 0, pc = 0x1000)
      writeback(dut, index = 0, mask = 7)
      dut.io.from_ifu.bits.trailing_half.valid.poke(true.B)
      dut.io.from_ifu.bits.trailing_half.bits.value.poke(0.U)
      dut.clock.step()
      dut.io.from_ifu.valid.poke(false.B)
      for (slot <- 0 until 3) {
        dut.io.from_backend.commit(0).valid.poke(true.B)
        dut.io.from_backend.commit(0).pc.poke((0x1000 + slot * 2).U)
        dut.clock.step()
      }
      dut.io.from_backend.commit(0).valid.poke(false.B)
      dut.clock.step(2)
      for (i <- 1 until 4) allocate(dut, i, 0x1000 + i * 8)
      dut.io.from_bpu.s1.ready.expect(false.B)

      // The assembled edge instruction owns slot 3 of the old entry.
      writeback(dut, index = 0, mask = 1)
      dut.io.from_ifu.bits.ftq_offset(0).poke(3.U)
      dut.io.from_ifu.bits.pcs(0).poke(0x1006.U)
      dut.clock.step()
      dut.io.from_ifu.valid.poke(false.B)
      dut.io.from_bpu.s1.ready.expect(false.B)
      dut.io.from_backend.commit(0).valid.poke(true.B)
      dut.io.from_backend.commit(0).pc.poke(0x1006.U)
      dut.clock.step()
      dut.io.from_backend.commit(0).valid.poke(false.B)
      dut.clock.step(2)
      dut.io.from_bpu.s1.ready.expect(true.B)
    }
  }
}
