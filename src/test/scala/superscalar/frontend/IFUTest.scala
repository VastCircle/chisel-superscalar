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

  private val fetchMask = ((1 << p(SSCoreParamsKey).fetchWidth) - 1).U

  private def init(dut: IFU): Unit = {
    dut.io.fromFtq.req.valid.poke(false.B)
    dut.io.fromFtq.req.bits.startPC.poke(0.U)
    dut.io.fromFtq.req.bits.fallThroughPC.poke(0.U)
    dut.io.fromFtq.req.bits.fetchMask.poke(0.U)
    dut.io.fromFtq.req.bits.cfi_idx.valid.poke(false.B)
    dut.io.fromFtq.req.bits.cfi_idx.bits.poke(0.U)
    dut.io.fromFtq.req.bits.predTarget.poke(0.U)
    dut.io.fromFtq.ftqPtr.flag.poke(false.B)
    dut.io.fromFtq.ftqPtr.value.poke(0.U)
    dut.io.fromFtq.redirect.valid.poke(false.B)
    dut.io.fromFtq.flushFromBpu.s2.valid.poke(false.B)
    dut.io.fromFtq.flushFromBpu.s2.bits.flag.poke(false.B)
    dut.io.fromFtq.flushFromBpu.s2.bits.value.poke(0.U)
    dut.io.fromFtq.flushFromBpu.s3.valid.poke(false.B)
    dut.io.fromFtq.flushFromBpu.s3.bits.flag.poke(false.B)
    dut.io.fromFtq.flushFromBpu.s3.bits.value.poke(0.U)

    dut.io.toIcache.ready.poke(false.B)
    dut.io.fromIcache.valid.poke(false.B)
    dut.io.fromIcache.bits.ftqPtr.flag.poke(false.B)
    dut.io.fromIcache.bits.ftqPtr.value.poke(0.U)
    dut.io.fromIcache.bits.epoch.poke(0.U)
    dut.io.fromIcache.bits.startPC.poke(0.U)
    dut.io.fromIcache.bits.fallThroughPC.poke(0.U)
    dut.io.fromIcache.bits.fetchMask.poke(0.U)
    dut.io.fromIcache.bits.cfi_idx.valid.poke(false.B)
    dut.io.fromIcache.bits.cfi_idx.bits.poke(0.U)
    dut.io.fromIcache.bits.predTarget.poke(0.U)
    dut.io.fromIcache.bits.data.poke(0.U)
    dut.io.fromIcache.bits.ae.poke(false.B)
    dut.io.fromIcache.bits.pf.poke(false.B)

    dut.io.toIBuffer.ready.poke(false.B)
    dut.io.holdFetch.poke(false.B)
    dut.io.fencei.poke(false.B)
  }

  private def pokeRequest(dut: IFU, ptr: Int): Unit = {
    dut.io.fromFtq.req.valid.poke(true.B)
    dut.io.fromFtq.req.bits.startPC.poke(0x1000.U)
    dut.io.fromFtq.req.bits.fallThroughPC.poke(0x1008.U)
    dut.io.fromFtq.req.bits.fetchMask.poke(fetchMask)
    dut.io.fromFtq.req.bits.cfi_idx.valid.poke(false.B)
    dut.io.fromFtq.req.bits.cfi_idx.bits.poke(0.U)
    dut.io.fromFtq.req.bits.predTarget.poke(0.U)
    dut.io.fromFtq.ftqPtr.flag.poke(false.B)
    dut.io.fromFtq.ftqPtr.value.poke(ptr.U)
  }

  private def pokeResponse(dut: IFU, ptr: Int, pc: BigInt): Unit = {
    dut.io.fromIcache.valid.poke(true.B)
    dut.io.fromIcache.bits.ftqPtr.flag.poke(false.B)
    dut.io.fromIcache.bits.ftqPtr.value.poke(ptr.U)
    dut.io.fromIcache.bits.epoch.poke(0.U)
    dut.io.fromIcache.bits.startPC.poke(pc.U)
    dut.io.fromIcache.bits.fallThroughPC.poke((pc + 8).U)
    dut.io.fromIcache.bits.fetchMask.poke(fetchMask)
    dut.io.fromIcache.bits.cfi_idx.valid.poke(false.B)
    dut.io.fromIcache.bits.cfi_idx.bits.poke(0.U)
    dut.io.fromIcache.bits.predTarget.poke(0.U)
    dut.io.fromIcache.bits.data.poke(0.U)
    dut.io.fromIcache.bits.ae.poke(false.B)
    dut.io.fromIcache.bits.pf.poke(false.B)
  }

  "IFU F0" should "hold a killed request out of the ICache request stage" in {
    test(new IFU).withAnnotations(Seq(
      TargetDirAnnotation("build/ibuffer-early-bpu-20261111/unit/ifu-f0")
    )) { dut =>
      init(dut)
      pokeRequest(dut, ptr = 3)

      dut.io.fromFtq.req.ready.expect(false.B)
      dut.io.toIcache.valid.expect(false.B)
      dut.io.debug.f0_fire.expect(false.B)
      dut.clock.step()

      dut.io.toIcache.ready.poke(true.B)
      dut.io.fromFtq.flushFromBpu.s2.valid.poke(true.B)
      dut.io.fromFtq.flushFromBpu.s2.bits.flag.poke(false.B)
      dut.io.fromFtq.flushFromBpu.s2.bits.value.poke(3.U)
      dut.io.fromFtq.req.ready.expect(false.B)
      dut.io.toIcache.valid.expect(false.B)
      dut.io.debug.f1_fire.expect(false.B)
      dut.clock.step()
      dut.io.toIcache.valid.expect(false.B)

      dut.io.fromFtq.flushFromBpu.s2.valid.poke(false.B)
      dut.io.fromFtq.req.bits.predTarget.poke(0x3000.U)
      dut.io.fromFtq.req.ready.expect(true.B)
      dut.clock.step()
      dut.io.fromFtq.req.valid.poke(false.B)
      dut.io.toIcache.valid.expect(true.B)
      dut.io.toIcache.bits.predTarget.expect(0x3000.U)
    }
  }

  "IFU F1" should "hold its request stable until the ICache accepts it" in {
    test(new IFU).withAnnotations(Seq(
      TargetDirAnnotation("build/ibuffer-early-bpu-20261111/unit/ifu-f1")
    )) { dut =>
      init(dut)
      pokeRequest(dut, ptr = 1)
      dut.io.toIcache.ready.poke(true.B)
      dut.io.fromFtq.req.ready.expect(true.B)
      dut.io.debug.f0_fire.expect(true.B)
      dut.io.toIcache.valid.expect(false.B)
      dut.clock.step()

      dut.io.fromFtq.req.valid.poke(false.B)
      dut.io.toIcache.ready.poke(false.B)
      dut.io.toIcache.valid.expect(true.B)
      dut.io.toIcache.bits.ftqPtr.value.expect(1.U)
      dut.io.toIcache.bits.startPC.expect(0x1000.U)
      dut.io.debug.f1_fire.expect(false.B)
      dut.clock.step()

      dut.io.toIcache.valid.expect(true.B)
      dut.io.toIcache.bits.ftqPtr.value.expect(1.U)
      dut.io.toIcache.bits.startPC.expect(0x1000.U)
      dut.io.toIcache.ready.poke(true.B)
      dut.io.debug.f1_fire.expect(true.B)
      dut.clock.step()
      dut.io.toIcache.valid.expect(false.B)
    }
  }

  "IFU F3" should "hold a response stable while the instruction buffer is stalled" in {
    test(new IFU).withAnnotations(Seq(
      TargetDirAnnotation("build/ibuffer-early-bpu-20261111/unit/ifu-f3")
    )) { dut =>
      init(dut)
      pokeResponse(dut, ptr = 1, pc = 0x1000)
      dut.io.fromIcache.ready.expect(true.B)
      dut.clock.step()
      dut.io.fromIcache.valid.poke(false.B)

      dut.clock.step()
      dut.io.toIBuffer.valid.expect(true.B)
      dut.io.toIBuffer.bits.pc(0).expect(0x1000.U)
      dut.io.debug.f3_fire.expect(false.B)
      dut.clock.step()

      dut.io.toIBuffer.valid.expect(true.B)
      dut.io.toIBuffer.bits.pc(0).expect(0x1000.U)
      dut.io.toIBuffer.ready.poke(true.B)
      dut.io.debug.f3_fire.expect(true.B)
      dut.clock.step()
      dut.io.toIBuffer.valid.expect(false.B)
    }
  }
}
