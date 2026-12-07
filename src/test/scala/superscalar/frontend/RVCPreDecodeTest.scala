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
    dut.io.base_pc.poke(0x1000.U)
    dut.io.fetch_mask.poke(0.U)
    dut.io.cfi_idx.valid.poke(false.B)
    dut.io.cfi_idx.bits.poke(0.U)
    dut.io.has_prev_half.poke(false.B)
    dut.io.prev_half.poke(0.U)
    dut.io.prev_pc.poke(0.U)
    for (i <- 0 until p(SSCoreParamsKey).fetchWidth) {
      dut.io.parcels(i).poke(0.U)
    }
  }

  "RVCPreDecode" should "complete a saved edge RVI and restart at parcel one" in {
    test(new RVCPreDecode) { dut =>
      init(dut)
      dut.io.fetch_mask.poke("b1110".U)
      dut.io.has_prev_half.poke(true.B)
      dut.io.prev_half.poke("h0013".U)
      dut.io.prev_pc.poke(0x0ffe.U)
      dut.io.parcels(0).poke(0.U)
      dut.io.parcels(1).poke("h0001".U)
      dut.io.parcels(2).poke("h0001".U)
      dut.io.parcels(3).poke("h0001".U)

      dut.io.out.inst_mask(0).expect(true.B)
      dut.io.out.raw_inst(0).expect("h00000013".U)
      dut.io.out.pc(0).expect(0x0ffe.U)
      dut.io.out.is_rvc(0).expect(false.B)

      dut.io.out.inst_mask(1).expect(true.B)
      dut.io.out.pc(1).expect(0x1002.U)
      dut.io.out.is_rvc(1).expect(true.B)
      dut.io.out.inst_mask(2).expect(true.B)
      dut.io.out.inst_mask(3).expect(true.B)
      dut.io.out.trailing_rvi.expect(false.B)
    }
  }

  it should "start at the first physical parcel selected by an unaligned fetch mask" in {
    test(new RVCPreDecode) { dut =>
      init(dut)
      // A redirect to 0x1004 reads the 0x1000-aligned ICache row. The first
      // valid parcel is physical slot 2, where an RVI begins.
      dut.io.fetch_mask.poke("b1100".U)
      dut.io.parcels(0).poke("hffff".U)
      dut.io.parcels(1).poke("hffff".U)
      dut.io.parcels(2).poke("h0297".U)
      dut.io.parcels(3).poke(0.U)

      dut.io.out.inst_mask(0).expect(false.B)
      dut.io.out.inst_mask(1).expect(false.B)
      dut.io.out.inst_mask(2).expect(true.B)
      dut.io.out.inst_mask(3).expect(false.B)
      dut.io.out.pc(2).expect(0x1004.U)
      dut.io.out.raw_inst(2).expect("h00000297".U)
      dut.io.out.is_rvc(2).expect(false.B)
      dut.io.out.trailing_rvi.expect(false.B)
    }
  }

  it should "identify an RVI in the final parcel for saved-half handling" in {
    test(new RVCPreDecode) { dut =>
      init(dut)
      dut.io.fetch_mask.poke("b1000".U)
      dut.io.parcels(3).poke("h0297".U)

      dut.io.out.inst_mask(0).expect(false.B)
      dut.io.out.inst_mask(1).expect(false.B)
      dut.io.out.inst_mask(2).expect(false.B)
      dut.io.out.inst_mask(3).expect(true.B)
      dut.io.out.pc(3).expect(0x1006.U)
      dut.io.out.is_rvc(3).expect(false.B)
      dut.io.out.trailing_rvi.expect(true.B)
    }
  }
}
