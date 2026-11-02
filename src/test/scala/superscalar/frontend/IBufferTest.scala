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
    dut.io.in.bits.validMask.poke(0.U)
    dut.io.in.bits.crossPageIPFFix.poke(false.B)
    dut.io.in.bits.flush.poke(false.B)
    for (i <- 0 until p(SSCoreParamsKey).fetchWidth) {
      dut.io.in.bits.ftqPtr(i).flag.poke(false.B)
      dut.io.in.bits.ftqPtr(i).value.poke(0.U)
      dut.io.in.bits.pc(i).poke(0.U)
      dut.io.in.bits.insts(i).poke(0.U)
      dut.io.in.bits.isRVC(i).poke(false.B)
      dut.io.in.bits.ftqOffset(i).poke(i.U)
      dut.io.in.bits.predTaken(i).poke(false.B)
      dut.io.in.bits.predTarget(i).poke(0.U)
      dut.io.in.bits.exception(i).poke(false.B)
      dut.io.in.bits.exceptionCause(i).poke(0.U)
      dut.io.in.bits.exceptionVaddr(i).poke(0.U)
      dut.io.in.bits.mmio(i).poke(false.B)
    }
    dut.io.out.ibuf.foreach(_.ready.poke(false.B))
  }

  private def pokePacket(dut: IBuffer, ftqPtr: Int, pc: BigInt, stride: Int = 4): Unit = {
    dut.io.in.valid.poke(true.B)
    dut.io.in.bits.validMask.poke("b1111".U)
    for (i <- 0 until p(SSCoreParamsKey).fetchWidth) {
      dut.io.in.bits.ftqPtr(i).flag.poke(false.B)
      dut.io.in.bits.ftqPtr(i).value.poke(ftqPtr.U)
      dut.io.in.bits.pc(i).poke((pc + i * stride).U)
      dut.io.in.bits.insts(i).poke((0x13 + i).U)
      dut.io.in.bits.isRVC(i).poke(true.B)
      dut.io.in.bits.ftqOffset(i).poke(i.U)
    }
  }

  it should "preserve each slot's FTQ owner across a mixed edge packet" in {
    test(new IBuffer) { dut =>
      init(dut)
      dut.io.in.valid.poke(true.B)
      dut.io.in.bits.validMask.poke("b0011".U)

      dut.io.in.bits.ftqPtr(0).flag.poke(false.B)
      dut.io.in.bits.ftqPtr(0).value.poke(3.U)
      dut.io.in.bits.ftqOffset(0).poke(3.U)
      dut.io.in.bits.pc(0).poke(0x1006.U)
      dut.io.in.bits.insts(0).poke("h00000013".U)
      dut.io.in.bits.isRVC(0).poke(false.B)

      dut.io.in.bits.ftqPtr(1).flag.poke(false.B)
      dut.io.in.bits.ftqPtr(1).value.poke(4.U)
      dut.io.in.bits.ftqOffset(1).poke(1.U)
      dut.io.in.bits.pc(1).poke(0x100a.U)
      dut.io.in.bits.insts(1).poke("h00000013".U)
      dut.io.in.bits.isRVC(1).poke(false.B)

      dut.io.in.ready.expect(true.B)
      dut.clock.step()

      dut.io.in.valid.poke(false.B)
      dut.clock.step()
      dut.io.out.ibuf(0).valid.expect(true.B)
      dut.io.out.ibuf(0).bits.ftqPtr.value.expect(3.U)
      dut.io.out.ibuf(0).bits.ftqOffset.expect(3.U)
      dut.io.out.ibuf(0).bits.pc.expect(0x1006.U)
      dut.io.out.ibuf(1).valid.expect(true.B)
      dut.io.out.ibuf(1).bits.ftqPtr.value.expect(4.U)
      dut.io.out.ibuf(1).bits.ftqOffset.expect(1.U)
      dut.io.out.ibuf(1).bits.pc.expect(0x100a.U)
    }
  }

  it should "preserve every slot in a consecutive compressed packet" in {
    test(new IBuffer) { dut =>
      init(dut)
      pokePacket(dut, ftqPtr = 2, pc = 0x80000000L, stride = 2)
      dut.io.in.ready.expect(true.B)
      dut.clock.step()

      dut.io.in.valid.poke(false.B)
      dut.clock.step()
      dut.io.out.ibuf(0).valid.expect(true.B)
      dut.io.out.ibuf(0).bits.pc.expect(0x80000000L.U)
      dut.io.out.ibuf(0).bits.isRVC.expect(true.B)
      dut.io.out.ibuf(0).bits.ftqOffset.expect(0.U)
      dut.io.out.ibuf(1).valid.expect(true.B)
      dut.io.out.ibuf(1).bits.pc.expect(0x80000002L.U)
      dut.io.out.ibuf(1).bits.isRVC.expect(true.B)
      dut.io.out.ibuf(1).bits.ftqOffset.expect(1.U)

      dut.clock.step()
      dut.io.out.ibuf(0).bits.pc.expect(0x80000000L.U)
      dut.io.out.ibuf(1).bits.pc.expect(0x80000002L.U)

      dut.io.out.ibuf.foreach(_.ready.poke(true.B))
      dut.clock.step()

      dut.io.out.ibuf(0).valid.expect(true.B)
      dut.io.out.ibuf(0).bits.pc.expect(0x80000004L.U)
      dut.io.out.ibuf(0).bits.ftqOffset.expect(2.U)
      dut.io.out.ibuf(1).valid.expect(true.B)
      dut.io.out.ibuf(1).bits.pc.expect(0x80000006L.U)
      dut.io.out.ibuf(1).bits.ftqOffset.expect(3.U)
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
      dut.io.in.ready.expect(true.B)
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

  it should "kill redirected instructions already held in the output register" in {
    test(new IBuffer) { dut =>
      init(dut)
      pokePacket(dut, ftqPtr = 5, pc = 0x5000)
      dut.clock.step()

      dut.io.in.valid.poke(false.B)
      dut.clock.step()
      dut.io.out.ibuf(0).valid.expect(true.B)
      dut.io.out.ibuf(0).bits.ftqPtr.value.expect(5.U)

      dut.io.flushFromBpu.s2.valid.poke(true.B)
      dut.io.flushFromBpu.s2.bits.value.poke(5.U)
      dut.io.out.ibuf.foreach(_.valid.expect(false.B))
      dut.clock.step()

      dut.io.flushFromBpu.s2.valid.poke(false.B)
      dut.io.count.expect(0.U)
      dut.io.empty.expect(true.B)
    }
  }

  it should "truncate the correct killed suffix when the resident queue wraps" in {
    test(new IBuffer) { dut =>
      init(dut)

      for (packet <- 0 until 8) {
        pokePacket(dut, ftqPtr = packet, pc = BigInt(0x1000 + packet * 0x100))
        dut.io.in.ready.expect(true.B)
        dut.clock.step()
      }

      pokeDefaultInput(dut)
      dut.io.out.ibuf.foreach(_.ready.poke(true.B))
      for (_ <- 0 until 7) dut.clock.step()
      dut.io.count.expect(20.U)

      dut.io.out.ibuf.foreach(_.ready.poke(false.B))
      for (packet <- 8 until 11) {
        pokePacket(dut, ftqPtr = packet, pc = BigInt(0x1000 + packet * 0x100))
        dut.io.in.ready.expect(true.B)
        dut.clock.step()
      }
      dut.io.count.expect(32.U)

      pokeDefaultInput(dut)
      dut.io.out.ibuf.foreach(_.ready.poke(false.B))
      dut.io.flushFromBpu.s2.valid.poke(true.B)
      dut.io.flushFromBpu.s2.bits.flag.poke(false.B)
      dut.io.flushFromBpu.s2.bits.value.poke(7.U)
      dut.clock.step()

      dut.io.flushFromBpu.s2.valid.poke(false.B)
      dut.io.count.expect(16.U)
      dut.io.out.ibuf(0).valid.expect(true.B)
      dut.io.out.ibuf(0).bits.ftqPtr.value.expect(3.U)
      dut.io.out.ibuf(0).bits.pc.expect(0x1300.U)
      dut.io.out.ibuf(1).valid.expect(true.B)
      dut.io.out.ibuf(1).bits.ftqPtr.value.expect(3.U)
      dut.io.out.ibuf(1).bits.pc.expect(0x1304.U)
    }
  }

  private def pokeDefaultInput(dut: IBuffer): Unit = {
    dut.io.in.valid.poke(false.B)
    dut.io.in.bits.validMask.poke(0.U)
  }

}
