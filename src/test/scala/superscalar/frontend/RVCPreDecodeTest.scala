package superscalar.frontend

import chisel3._
import chiseltest._
import org.chipsalliance.cde.config.Parameters
import org.scalatest.flatspec.AnyFlatSpec
import superscalar.common._

class RVCPreDecodeTest extends AnyFlatSpec with ChiselScalatestTester {
  implicit val p: Parameters = Parameters.empty.alterPartial {
    case SSCoreParamsKey => SSCoreParams()
  }

  private def init(dut: RVCPreDecode): Unit = {
    dut.io.basePC.poke(0x1000.U)
    dut.io.fetchMask.poke(0.U)
    dut.io.cfiIdx.valid.poke(false.B)
    dut.io.cfiIdx.bits.poke(0.U)
    dut.io.hasPrevHalf.poke(false.B)
    dut.io.prevHalf.poke(0.U)
    dut.io.prevPC.poke(0.U)
    for (i <- 0 until p(SSCoreParamsKey).fetchWidth) {
      dut.io.parcels(i).poke(0.U)
    }
  }

  "RVCPreDecode" should "complete a saved edge RVI and restart at parcel one" in {
    test(new RVCPreDecode) { dut =>
      init(dut)
      dut.io.fetchMask.poke("b1110".U)
      dut.io.hasPrevHalf.poke(true.B)
      dut.io.prevHalf.poke("h0013".U)
      dut.io.prevPC.poke(0x0ffe.U)
      dut.io.parcels(0).poke(0.U)
      dut.io.parcels(1).poke("h0001".U)
      dut.io.parcels(2).poke("h0001".U)
      dut.io.parcels(3).poke("h0001".U)

      dut.io.out.instMask(0).expect(true.B)
      dut.io.out.rawInst(0).expect("h00000013".U)
      dut.io.out.pc(0).expect(0x0ffe.U)
      dut.io.out.isRVC(0).expect(false.B)

      dut.io.out.instMask(1).expect(true.B)
      dut.io.out.pc(1).expect(0x1002.U)
      dut.io.out.isRVC(1).expect(true.B)
      dut.io.out.instMask(2).expect(true.B)
      dut.io.out.instMask(3).expect(true.B)
      dut.io.out.trailingRVI.expect(false.B)
    }
  }

  it should "start at the first physical parcel selected by an unaligned fetch mask" in {
    test(new RVCPreDecode) { dut =>
      init(dut)
      // A redirect to 0x1004 reads the 0x1000-aligned ICache row. The first
      // valid parcel is physical slot 2, where an RVI begins.
      dut.io.fetchMask.poke("b1100".U)
      dut.io.parcels(0).poke("hffff".U)
      dut.io.parcels(1).poke("hffff".U)
      dut.io.parcels(2).poke("h0297".U)
      dut.io.parcels(3).poke(0.U)

      dut.io.out.instMask(0).expect(false.B)
      dut.io.out.instMask(1).expect(false.B)
      dut.io.out.instMask(2).expect(true.B)
      dut.io.out.instMask(3).expect(false.B)
      dut.io.out.pc(2).expect(0x1004.U)
      dut.io.out.rawInst(2).expect("h00000297".U)
      dut.io.out.isRVC(2).expect(false.B)
      dut.io.out.trailingRVI.expect(false.B)
    }
  }

  it should "identify an RVI in the final parcel for saved-half handling" in {
    test(new RVCPreDecode) { dut =>
      init(dut)
      dut.io.fetchMask.poke("b1000".U)
      dut.io.parcels(3).poke("h0297".U)

      dut.io.out.instMask(0).expect(false.B)
      dut.io.out.instMask(1).expect(false.B)
      dut.io.out.instMask(2).expect(false.B)
      dut.io.out.instMask(3).expect(true.B)
      dut.io.out.pc(3).expect(0x1006.U)
      dut.io.out.isRVC(3).expect(false.B)
      dut.io.out.trailingRVI.expect(true.B)
    }
  }
}
