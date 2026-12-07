package superscalar.backend.exu

import chisel3._
import chiseltest._
import org.chipsalliance.cde.config.Parameters
import org.scalatest.flatspec.AnyFlatSpec
import superscalar.common._

class BruWritebackStageTest extends AnyFlatSpec with ChiselScalatestTester {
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

  private def init(dut: BruWritebackStage): Unit = {
    zero(dut.io.in)
    zero(dut.io.perf_in)
    zero(dut.io.redirect)
    dut.clock.step()
    dut.io.out.valid.expect(false.B)
    dut.io.redirect_candidate.valid.expect(false.B)
  }

  private def completion(dut: BruWritebackStage, idx: Int, mispredict: Boolean = true,
                         flag: Boolean = false): Unit = {
    dut.io.in.valid.poke(true.B)
    dut.io.in.bits.rob_ptr.flag.poke(flag.B)
    dut.io.in.bits.rob_ptr.value.poke(idx.U)
    dut.io.in.bits.uop.rob_ptr.flag.poke(flag.B)
    dut.io.in.bits.uop.rob_ptr.value.poke(idx.U)
    dut.io.in.bits.data.poke((0x1000 + idx).U)
    dut.io.in.bits.redirect.valid.poke(mispredict.B)
    dut.io.in.bits.redirect.bits.rob_ptr.flag.poke(flag.B)
    dut.io.in.bits.redirect.bits.rob_ptr.value.poke(idx.U)
    dut.io.in.bits.redirect.bits.target.poke((0x2000 + idx * 4).U)
    dut.io.perf_in.cfi_resolved.poke(1.U)
    dut.io.perf_in.total_mispredicts.poke((if (mispredict) 1 else 0).U)
  }

  private def redirect(dut: BruWritebackStage, idx: Int, flushItself: Boolean = false,
                       flag: Boolean = false): Unit = {
    dut.io.redirect.valid.poke(true.B)
    dut.io.redirect.bits.rob_ptr.flag.poke(flag.B)
    dut.io.redirect.bits.rob_ptr.value.poke(idx.U)
    dut.io.redirect.bits.flush_itself.poke(flushItself.B)
  }

  behavior of "BruWritebackStage"

  it should "delay completion and recovery together while accepting a branch each cycle" in {
    test(new BruWritebackStage) { dut =>
      init(dut)
      completion(dut, 3)
      dut.io.out.valid.expect(false.B)
      dut.io.redirect_candidate.valid.expect(false.B)
      dut.clock.step()

      for (idx <- 3 to 7) {
        dut.io.out.valid.expect(true.B)
        dut.io.out.bits.rob_ptr.value.expect(idx.U)
        dut.io.out.bits.data.expect((0x1000 + idx).U)
        dut.io.redirect_candidate.valid.expect((idx % 2 == 1).B)
        dut.io.redirect_candidate.bits.target.expect((0x2000 + idx * 4).U)
        dut.io.perf_out.cfi_resolved.expect(1.U)
        dut.io.perf_out.total_mispredicts.expect((idx % 2).U)
        if (idx < 7) completion(dut, idx + 1, mispredict = (idx + 1) % 2 == 1)
        else dut.io.in.valid.poke(false.B)
        dut.clock.step()
      }
      dut.io.out.valid.expect(false.B)
      dut.io.redirect_candidate.valid.expect(false.B)
      dut.io.perf_out.cfi_resolved.expect(0.U)
    }
  }

  it should "keep its candidate independent of current arbitration and suppress an older winner's victims" in {
    test(new BruWritebackStage) { dut =>
      init(dut)
      completion(dut, 10)
      dut.clock.step()
      dut.io.in.valid.poke(false.B)

      // A branch survives its own flush-after redirect.
      redirect(dut, 10)
      dut.io.redirect_candidate.valid.expect(true.B)
      dut.io.out.valid.expect(true.B)

      // An older Store/ROB redirect can win in the same cycle. Its victim's
      // candidate remains available to arbitration, but cannot write back.
      redirect(dut, 5)
      dut.io.redirect_candidate.valid.expect(true.B)
      dut.io.out.valid.expect(false.B)
      dut.io.perf_out.cfi_resolved.expect(0.U)
      dut.clock.step()

      dut.io.redirect.valid.poke(false.B)
      dut.io.redirect_candidate.valid.expect(false.B)
      dut.io.out.valid.expect(false.B)
    }
  }

  it should "discard late results after a flush pulse and honor flush-itself" in {
    test(new BruWritebackStage) { dut =>
      init(dut)
      redirect(dut, 5)
      completion(dut, 10)
      dut.clock.step()
      dut.io.out.valid.expect(false.B)
      dut.io.redirect_candidate.valid.expect(false.B)

      // A stale request may arrive from the execution input register on the
      // cycle immediately following the redirect pulse.
      dut.io.redirect.valid.poke(false.B)
      completion(dut, 11)
      dut.clock.step()
      dut.io.out.valid.expect(false.B)
      dut.io.redirect_candidate.valid.expect(false.B)

      // An older surviving instruction is still allowed through.
      completion(dut, 4)
      dut.clock.step()
      dut.io.out.valid.expect(true.B)
      redirect(dut, 4, flushItself = true)
      dut.io.out.valid.expect(false.B)
      dut.clock.step()
      dut.io.redirect.valid.poke(false.B)
      dut.io.redirect_candidate.valid.expect(false.B)
      dut.io.out.valid.expect(false.B)
    }
  }

  it should "compare ROB ages correctly across pointer wrap" in {
    test(new BruWritebackStage) { dut =>
      init(dut)
      completion(dut, 1, flag = true)
      dut.clock.step()
      redirect(dut, p(SSCoreParamsKey).robSize - 2)
      dut.io.out.valid.expect(false.B)
      dut.clock.step()
      dut.io.redirect.valid.poke(false.B)
      dut.io.redirect_candidate.valid.expect(false.B)

      completion(dut, p(SSCoreParamsKey).robSize - 3)
      dut.clock.step()
      redirect(dut, 1, flag = true)
      dut.io.out.valid.expect(true.B)
    }
  }
}
