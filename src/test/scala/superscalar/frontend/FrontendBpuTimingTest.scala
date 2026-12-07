package superscalar.frontend

import chisel3._
import chisel3.util._
import chiseltest._
import firrtl2.options.TargetDirAnnotation
import freechips.rocketchip.tile.TileKey
import org.chipsalliance.cde.config.Parameters
import org.scalatest.flatspec.AnyFlatSpec
import superscalar._
import superscalar.common._
import superscalar.frontend.icache._
import superscalar.tile.SuperscalarTileParams

class FrontendBpuTimingHarness(implicit p: Parameters) extends SSModule {
  val io = IO(new Bundle {
    val from_bpu = Flipped(new BpuToFtqIO)
    val from_backend = Flipped(new BackendToFrontendIO)
    val cache_req = Decoupled(new ICacheFetchReq)
    val cache_resp = Flipped(Decoupled(new ICacheFetchResp(ICacheConfig())))
    val instructions = Decoupled(new IfuToIBufferBundle)
    val flush_from_bpu = Output(new FtqBpuFlushInfo)
    val hold_fetch = Input(Bool())
  })

  val ftq = Module(new FTQ)
  val ifu = Module(new IFU)
  ftq.io.from_bpu <> io.from_bpu
  ftq.io.from_backend <> io.from_backend
  ftq.io.to_ifu <> ifu.io.from_ftq
  ftq.io.from_ifu <> ifu.io.ftq_resp
  ftq.io.to_icache.req.ready := true.B
  ftq.io.to_bpu.update.ready := true.B
  io.cache_req <> ifu.io.to_icache
  io.cache_resp <> ifu.io.from_icache
  io.instructions <> ifu.io.to_i_buffer
  io.flush_from_bpu := ftq.io.to_ifu.flush_from_bpu
  ifu.io.hold_fetch := io.hold_fetch
  ifu.io.fencei := false.B
}

class FrontendBpuTimingTest extends AnyFlatSpec with ChiselScalatestTester {
  private val params = SSCoreParams(enableDifftest = false, ftqSize = 4)
  implicit val p: Parameters = Parameters.empty.alterPartial {
    case SSCoreParamsKey => params
    case TileKey => SuperscalarTileParams()
  }

  private def clear(data: Data): Unit = data match {
    case x if chisel3.reflect.DataMirror.directionOf(x) == ActualDirection.Output => ()
    case value: Bool => value.poke(false.B)
    case value: UInt => value.poke(0.U)
    case record: Record => record.elements.values.foreach(clear)
    case vector: Vec[_] => vector.foreach(clear)
  }

  private def init(dut: FrontendBpuTimingHarness): Unit = {
    clear(dut.io.from_bpu.s1.bits)
    clear(dut.io.from_bpu.s2.bits)
    clear(dut.io.from_backend)
    clear(dut.io.cache_resp.bits)
    dut.io.from_bpu.s1.valid.poke(false.B)
    dut.io.from_bpu.s2.valid.poke(false.B)
    dut.io.cache_resp.valid.poke(false.B)
    dut.io.cache_req.ready.poke(false.B)
    dut.io.instructions.ready.poke(false.B)
    dut.io.hold_fetch.poke(false.B)
    dut.clock.step()
  }

  private def offerS1(dut: FrontendBpuTimingHarness, index: Int): Unit = {
    dut.io.from_bpu.s1.valid.poke(true.B)
    dut.io.from_bpu.s1.bits.stage1_pred.valid.poke(true.B)
    val prediction = dut.io.from_bpu.s1.bits.stage1_pred.bits
    prediction.ftq_ptr.value.poke(index.U)
    prediction.pc.poke((0x1000 + index * params.fetchBytes).U)
    prediction.predicted_pc.poke(0x2000.U)
  }

  private def offerS2(dut: FrontendBpuTimingHarness, index: Int, overridePath: Boolean): Unit = {
    dut.io.from_bpu.s2.valid.poke(true.B)
    dut.io.from_bpu.s2.bits.stage2_pred.valid.poke(true.B)
    val prediction = dut.io.from_bpu.s2.bits.stage2_pred.bits
    prediction.ftq_ptr.value.poke(index.U)
    prediction.pc.poke((0x1000 + index * params.fetchBytes).U)
    prediction.predicted_pc.poke(0x3000.U)
    prediction.redirect.poke(overridePath.B)
  }

  private def fillWhileBlocked(dut: FrontendBpuTimingHarness): Unit = {
    for (index <- 0 until params.ftqSize) {
      offerS1(dut, index)
      if (index > 0) offerS2(dut, index - 1, overridePath = false)
      dut.io.from_bpu.s1.ready.expect(true.B)
      dut.clock.step()
    }
    dut.io.from_bpu.s1.valid.poke(false.B)
  }

  behavior of "BPU correction timing"

  it should "cancel the first F0 offer and replay the corrected entry" in {
    test(new FrontendBpuTimingHarness).withAnnotations(Seq(
      TargetDirAnnotation("build/ibuffer-early-bpu-20261111/unit/first-f0")
    )) { dut =>
      init(dut)
      dut.io.cache_req.ready.poke(true.B)
      offerS1(dut, 0)
      dut.clock.step()
      dut.io.from_bpu.s1.valid.poke(false.B)
      offerS2(dut, 0, overridePath = true)
      dut.io.flush_from_bpu.s2.valid.expect(true.B)
      dut.io.cache_req.valid.expect(false.B)
      dut.clock.step()
      dut.io.from_bpu.s2.valid.poke(false.B)
      dut.io.cache_req.valid.expect(false.B)
      dut.clock.step()
      dut.io.cache_req.valid.expect(true.B)
      dut.io.cache_req.bits.ftq_ptr.value.expect(0.U)
      dut.io.cache_req.bits.start_pc.expect(0x1000.U)
      dut.io.cache_req.bits.pred_target.expect(0x3000.U)
    }
  }

  it should "complete S2 while FTQ allocation and fetch are blocked" in {
    test(new FrontendBpuTimingHarness).withAnnotations(Seq(
      TargetDirAnnotation("build/ibuffer-early-bpu-20261111/unit/full-ftq")
    )) { dut =>
      init(dut)
      fillWhileBlocked(dut)
      dut.io.from_bpu.s1.ready.expect(false.B)
      dut.io.from_bpu.s2.ready.expect(true.B)
      offerS2(dut, 3, overridePath = true)
      dut.io.flush_from_bpu.s2.valid.expect(true.B)
      dut.io.hold_fetch.poke(true.B)
      dut.clock.step()
      dut.io.from_bpu.s2.valid.poke(false.B)
      dut.clock.step(3)
      dut.io.hold_fetch.poke(false.B)
      dut.io.cache_req.ready.poke(true.B)

      var seen = Vector.empty[Int]
      for (_ <- 0 until 12) {
        if (dut.io.cache_req.valid.peek().litToBoolean) {
          val index = dut.io.cache_req.bits.ftq_ptr.value.peek().litValue.toInt
          seen :+= index
          if (index == 3) dut.io.cache_req.bits.pred_target.expect(0x3000.U)
        }
        dut.clock.step()
      }
      assert(seen == Vector(0, 1, 2, 3))
    }
  }

  it should "discard all younger allocations when the blocked head is corrected" in {
    test(new FrontendBpuTimingHarness).withAnnotations(Seq(
      TargetDirAnnotation("build/ibuffer-early-bpu-20261111/unit/cancel-younger")
    )) { dut =>
      init(dut)
      fillWhileBlocked(dut)
      offerS2(dut, 0, overridePath = true)
      dut.io.from_bpu.s2.ready.expect(true.B)
      dut.clock.step()
      dut.io.from_bpu.s2.valid.poke(false.B)
      dut.io.from_bpu.s1.ready.expect(true.B)
      dut.io.cache_req.ready.poke(true.B)

      var seen = Vector.empty[Int]
      for (_ <- 0 until 8) {
        if (dut.io.cache_req.valid.peek().litToBoolean) {
          seen :+= dut.io.cache_req.bits.ftq_ptr.value.peek().litValue.toInt
          dut.io.cache_req.bits.pred_target.expect(0x3000.U)
        }
        dut.clock.step()
      }
      assert(seen == Vector(0))
    }
  }
}
