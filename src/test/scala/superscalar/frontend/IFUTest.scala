package superscalar.frontend

import chisel3._
import chiseltest._
import firrtl2.options.TargetDirAnnotation
import freechips.rocketchip.tile.TileKey
import org.chipsalliance.cde.config.Parameters
import org.scalatest.flatspec.AnyFlatSpec
import superscalar._
import superscalar.common._
import superscalar.tile.SuperscalarTileParams

class IFUTest extends AnyFlatSpec with ChiselScalatestTester {
  implicit val p: Parameters = Parameters.empty.alterPartial {
    case SSCoreParamsKey => SSCoreParams()
    case TileKey => SuperscalarTileParams()
  }

  private val fetch_mask = ((1 << p(SSCoreParamsKey).fetchWidth) - 1).U

  private def init(dut: IFU): Unit = {
    dut.io.ftq_resp.ready.poke(true.B)
    dut.io.from_ftq.req.valid.poke(false.B)
    dut.io.from_ftq.req.bits.start_pc.poke(0.U)
    dut.io.from_ftq.req.bits.fall_through_pc.poke(0.U)
    dut.io.from_ftq.req.bits.fetch_mask.poke(0.U)
    dut.io.from_ftq.req.bits.cfi_idx.valid.poke(false.B)
    dut.io.from_ftq.req.bits.cfi_idx.bits.poke(0.U)
    dut.io.from_ftq.req.bits.pred_target.poke(0.U)
    dut.io.from_ftq.ftq_ptr.flag.poke(false.B)
    dut.io.from_ftq.ftq_ptr.value.poke(0.U)
    dut.io.from_ftq.redirect.valid.poke(false.B)
    dut.io.from_ftq.flush_from_bpu.s2.valid.poke(false.B)
    dut.io.from_ftq.flush_from_bpu.s2.bits.flag.poke(false.B)
    dut.io.from_ftq.flush_from_bpu.s2.bits.value.poke(0.U)
    dut.io.from_ftq.flush_from_bpu.s3.valid.poke(false.B)
    dut.io.from_ftq.flush_from_bpu.s3.bits.flag.poke(false.B)
    dut.io.from_ftq.flush_from_bpu.s3.bits.value.poke(0.U)

    dut.io.to_icache.ready.poke(false.B)
    dut.io.from_icache.valid.poke(false.B)
    dut.io.from_icache.bits.ftq_ptr.flag.poke(false.B)
    dut.io.from_icache.bits.ftq_ptr.value.poke(0.U)
    dut.io.from_icache.bits.epoch.poke(0.U)
    dut.io.from_icache.bits.start_pc.poke(0.U)
    dut.io.from_icache.bits.fall_through_pc.poke(0.U)
    dut.io.from_icache.bits.fetch_mask.poke(0.U)
    dut.io.from_icache.bits.cfi_idx.valid.poke(false.B)
    dut.io.from_icache.bits.cfi_idx.bits.poke(0.U)
    dut.io.from_icache.bits.pred_target.poke(0.U)
    dut.io.from_icache.bits.data.poke(0.U)
    dut.io.from_icache.bits.ae.poke(false.B)
    dut.io.from_icache.bits.pf.poke(false.B)

    dut.io.to_i_buffer.ready.poke(false.B)
    dut.io.hold_fetch.poke(false.B)
    dut.io.fencei.poke(false.B)
  }

  private def pokeRequest(dut: IFU, ptr: Int): Unit = {
    dut.io.from_ftq.req.valid.poke(true.B)
    dut.io.from_ftq.req.bits.start_pc.poke(0x1000.U)
    dut.io.from_ftq.req.bits.fall_through_pc.poke(0x1008.U)
    dut.io.from_ftq.req.bits.fetch_mask.poke(fetch_mask)
    dut.io.from_ftq.req.bits.cfi_idx.valid.poke(false.B)
    dut.io.from_ftq.req.bits.cfi_idx.bits.poke(0.U)
    dut.io.from_ftq.req.bits.pred_target.poke(0.U)
    dut.io.from_ftq.ftq_ptr.flag.poke(false.B)
    dut.io.from_ftq.ftq_ptr.value.poke(ptr.U)
  }

  private def pokeResponse(dut: IFU, ptr: Int, pc: BigInt): Unit = {
    dut.io.from_icache.valid.poke(true.B)
    dut.io.from_icache.bits.ftq_ptr.flag.poke(false.B)
    dut.io.from_icache.bits.ftq_ptr.value.poke(ptr.U)
    dut.io.from_icache.bits.epoch.poke(0.U)
    dut.io.from_icache.bits.start_pc.poke(pc.U)
    dut.io.from_icache.bits.fall_through_pc.poke((pc + 8).U)
    dut.io.from_icache.bits.fetch_mask.poke(fetch_mask)
    dut.io.from_icache.bits.cfi_idx.valid.poke(false.B)
    dut.io.from_icache.bits.cfi_idx.bits.poke(0.U)
    dut.io.from_icache.bits.pred_target.poke(0.U)
    dut.io.from_icache.bits.data.poke(0.U)
    dut.io.from_icache.bits.ae.poke(false.B)
    dut.io.from_icache.bits.pf.poke(false.B)
  }

  "IFU F0" should "hold a killed request out of the ICache request stage" in {
    test(new IFU).withAnnotations(Seq(
      TargetDirAnnotation("build/ibuffer-early-bpu-20261111/unit/ifu-f0")
    )) { dut =>
      init(dut)
      pokeRequest(dut, ptr = 3)

      dut.io.from_ftq.req.ready.expect(false.B)
      dut.io.to_icache.valid.expect(false.B)
      dut.io.debug.f0_fire.expect(false.B)
      dut.clock.step()

      dut.io.to_icache.ready.poke(true.B)
      dut.io.from_ftq.flush_from_bpu.s2.valid.poke(true.B)
      dut.io.from_ftq.flush_from_bpu.s2.bits.flag.poke(false.B)
      dut.io.from_ftq.flush_from_bpu.s2.bits.value.poke(3.U)
      dut.io.from_ftq.req.ready.expect(false.B)
      dut.io.to_icache.valid.expect(false.B)
      dut.io.debug.f1_fire.expect(false.B)
      dut.clock.step()
      dut.io.to_icache.valid.expect(false.B)

      dut.io.from_ftq.flush_from_bpu.s2.valid.poke(false.B)
      dut.io.from_ftq.req.bits.pred_target.poke(0x3000.U)
      dut.io.from_ftq.req.ready.expect(true.B)
      dut.clock.step()
      dut.io.from_ftq.req.valid.poke(false.B)
      dut.io.to_icache.valid.expect(true.B)
      dut.io.to_icache.bits.pred_target.expect(0x3000.U)
    }
  }

  "IFU F1" should "hold its request stable until the ICache accepts it" in {
    test(new IFU).withAnnotations(Seq(
      TargetDirAnnotation("build/ibuffer-early-bpu-20261111/unit/ifu-f1")
    )) { dut =>
      init(dut)
      pokeRequest(dut, ptr = 1)
      dut.io.to_icache.ready.poke(true.B)
      dut.io.from_ftq.req.ready.expect(true.B)
      dut.io.debug.f0_fire.expect(true.B)
      dut.io.to_icache.valid.expect(false.B)
      dut.clock.step()

      dut.io.from_ftq.req.valid.poke(false.B)
      dut.io.to_icache.ready.poke(false.B)
      dut.io.to_icache.valid.expect(true.B)
      dut.io.to_icache.bits.ftq_ptr.value.expect(1.U)
      dut.io.to_icache.bits.start_pc.expect(0x1000.U)
      dut.io.debug.f1_fire.expect(false.B)
      dut.clock.step()

      dut.io.to_icache.valid.expect(true.B)
      dut.io.to_icache.bits.ftq_ptr.value.expect(1.U)
      dut.io.to_icache.bits.start_pc.expect(0x1000.U)
      dut.io.to_icache.ready.poke(true.B)
      dut.io.debug.f1_fire.expect(true.B)
      dut.clock.step()
      dut.io.to_icache.valid.expect(false.B)
    }
  }

  "IFU F3" should "hold a response stable while the instruction buffer is stalled" in {
    test(new IFU).withAnnotations(Seq(
      TargetDirAnnotation("build/ibuffer-early-bpu-20261111/unit/ifu-f3")
    )) { dut =>
      init(dut)
      pokeResponse(dut, ptr = 1, pc = 0x1000)
      dut.io.from_icache.ready.expect(true.B)
      dut.clock.step()
      dut.io.from_icache.valid.poke(false.B)

      dut.clock.step()
      dut.io.to_i_buffer.valid.expect(true.B)
      dut.io.to_i_buffer.bits.pc(0).expect(0x1000.U)
      dut.io.debug.f3_fire.expect(false.B)
      dut.clock.step()

      dut.io.to_i_buffer.valid.expect(true.B)
      dut.io.to_i_buffer.bits.pc(0).expect(0x1000.U)
      dut.io.to_i_buffer.ready.poke(true.B)
      dut.io.debug.f3_fire.expect(true.B)
      dut.clock.step()
      dut.io.to_i_buffer.valid.expect(false.B)
    }
  }
}
