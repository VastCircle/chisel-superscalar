package superscalar.frontend

import chisel3._
import chiseltest._
import org.chipsalliance.cde.config.Parameters
import org.scalatest.flatspec.AnyFlatSpec
import superscalar.common._

class IBufferTest extends AnyFlatSpec with ChiselScalatestTester {
  implicit val p: Parameters = Parameters.empty.alterPartial {
    case SSCoreParamsKey => SSCoreParams()
  }

  private def init(dut: IBuffer): Unit = {
    dut.io.flush.poke(false.B)
    dut.io.flushFromBpu.s2.valid.poke(false.B)
    dut.io.flushFromBpu.s2.bits.flag.poke(false.B)
    dut.io.flushFromBpu.s2.bits.value.poke(0.U)
    dut.io.flushFromBpu.s3.valid.poke(false.B)
    dut.io.flushFromBpu.s3.bits.flag.poke(false.B)
    dut.io.flushFromBpu.s3.bits.value.poke(0.U)

    dut.io.in.valid.poke(false.B)
    dut.io.in.bits.ftqPtr.flag.poke(false.B)
    dut.io.in.bits.ftqPtr.value.poke(0.U)
    dut.io.in.bits.validMask.poke(0.U)
    dut.io.in.bits.predTaken.poke(false.B)
    dut.io.in.bits.predTarget.poke(0.U)
    dut.io.in.bits.predIdx.valid.poke(false.B)
    dut.io.in.bits.predIdx.bits.poke(0.U)
    dut.io.in.bits.crossPageIPFFix.poke(false.B)
    dut.io.in.bits.flush.poke(false.B)
    for (i <- 0 until p(SSCoreParamsKey).fetchWidth) {
      dut.io.in.bits.pc(i).poke(0.U)
      dut.io.in.bits.insts(i).poke(0.U)
      dut.io.in.bits.exception(i).poke(false.B)
      dut.io.in.bits.exceptionCause(i).poke(0.U)
      dut.io.in.bits.mmio(i).poke(false.B)
    }
    dut.io.out.ibuf.foreach(_.ready.poke(false.B))
  }

  private def pokePacket(dut: IBuffer, ftqPtr: Int, pc: Int): Unit = {
    dut.io.in.valid.poke(true.B)
    dut.io.in.bits.ftqPtr.flag.poke(false.B)
    dut.io.in.bits.ftqPtr.value.poke(ftqPtr.U)
    dut.io.in.bits.validMask.poke("b1111".U)
    for (i <- 0 until p(SSCoreParamsKey).fetchWidth) {
      dut.io.in.bits.pc(i).poke((pc + i * 4).U)
      dut.io.in.bits.insts(i).poke((0x13 + i).U)
    }
  }

  "IBuffer" should "truncate only the S2-killed FTQ suffix" in {
    test(new IBuffer) { dut =>
      init(dut)
      pokePacket(dut, ftqPtr = 3, pc = 0x1000)
      dut.io.in.ready.expect(true.B)
      dut.clock.step()

      pokePacket(dut, ftqPtr = 4, pc = 0x2000)
      dut.io.in.ready.expect(true.B)
      dut.clock.step()

      // The older ptr-3 packet remains visible. The resident ptr-4 suffix
      // and an incoming ptr-4 replay are both killed in this cycle.
      pokePacket(dut, ftqPtr = 4, pc = 0x2000)
      dut.io.flushFromBpu.s2.valid.poke(true.B)
      dut.io.flushFromBpu.s2.bits.value.poke(4.U)
      dut.io.out.ibuf.foreach(_.ready.poke(true.B))
      dut.io.in.ready.expect(false.B)
      dut.io.out.ibuf(0).valid.expect(true.B)
      dut.io.out.ibuf(0).bits.ftqPtr.value.expect(3.U)
      dut.io.out.ibuf(0).bits.pc.expect(0x1000.U)
      dut.io.out.ibuf(1).valid.expect(true.B)
      dut.io.out.ibuf(1).bits.ftqPtr.value.expect(3.U)
      dut.io.out.ibuf(1).bits.pc.expect(0x1004.U)
      dut.clock.step()

      dut.io.flushFromBpu.s2.valid.poke(false.B)
      dut.io.in.valid.poke(false.B)
      dut.io.count.expect(2.U)
      dut.io.out.ibuf(0).valid.expect(true.B)
      dut.io.out.ibuf(0).bits.ftqPtr.value.expect(3.U)
      dut.io.out.ibuf(0).bits.pc.expect(0x1008.U)
      dut.io.out.ibuf(1).valid.expect(true.B)
      dut.io.out.ibuf(1).bits.ftqPtr.value.expect(3.U)
      dut.io.out.ibuf(1).bits.pc.expect(0x100c.U)
      dut.clock.step()

      dut.io.empty.expect(true.B)
      dut.io.out.ibuf.foreach(_.valid.expect(false.B))
    }
  }
}
