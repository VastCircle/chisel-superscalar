package superscalar.lsu.dcache

import chisel3._
import chiseltest._
import org.chipsalliance.cde.config.Parameters
import org.scalatest.flatspec.AnyFlatSpec
import superscalar.common._

class ProbeQueueTest extends AnyFlatSpec with ChiselScalatestTester {
  implicit val p: Parameters = Parameters.empty.alterPartial {
    case SSCoreParamsKey => SSCoreParams()
  }

  private val params = NonBlockingDCacheParams(nProbeQEntries = 2)

  private def pokeDefaultProbe(dut: ProbeQueue): Unit = {
    dut.io.mem_probe.valid.poke(false.B)
    dut.io.mem_probe.bits.address.poke(0.U)
    dut.io.mem_probe.bits.source.poke(0.U)
    dut.io.mem_probe.bits.size.poke(0.U)
    dut.io.mem_probe.bits.param.poke(0.U)
    dut.io.pipe_resp.bits.id.poke(0.U)
  }

  behavior of "ProbeQueue"

  it should "allow multiple different-block probes to stay inflight and retire by id" in {
    test(new ProbeQueue(params)) { dut =>
      val firstAddr = BigInt("80000040", 16)
      val secondAddr = BigInt("80000100", 16)

      pokeDefaultProbe(dut)
      dut.io.pipe_req.ready.poke(true.B)
      dut.io.pipe_resp.valid.poke(false.B)
      dut.io.pipe_resp.bits.success.poke(true.B)
      dut.io.flush.poke(false.B)
      dut.clock.step()

      dut.io.mem_probe.valid.poke(true.B)
      dut.io.mem_probe.bits.address.poke(firstAddr.U)
      dut.io.mem_probe.bits.source.poke(1.U)
      dut.io.mem_probe.bits.size.poke(6.U)
      dut.io.mem_probe.bits.param.poke(0.U)
      dut.clock.step()

      dut.io.pipe_req.valid.expect(true.B)
      dut.io.pipe_req.bits.address.expect(firstAddr.U)
      dut.io.pipe_req.bits.id.expect(0.U)

      dut.io.mem_probe.valid.poke(true.B)
      dut.io.mem_probe.bits.address.poke(secondAddr.U)
      dut.io.mem_probe.bits.source.poke(2.U)
      dut.io.mem_probe.bits.size.poke(6.U)
      dut.io.mem_probe.bits.param.poke(1.U)
      dut.clock.step()

      pokeDefaultProbe(dut)
      dut.io.pipe_req.valid.expect(true.B)
      dut.io.pipe_req.bits.address.expect(secondAddr.U)
      dut.io.pipe_req.bits.source.expect(2.U)
      dut.io.pipe_req.bits.param.expect(1.U)
      dut.io.pipe_req.bits.id.expect(1.U)
      dut.clock.step()

      dut.io.pipe_req.valid.expect(false.B)
      dut.io.pipe_resp.valid.poke(true.B)
      dut.io.pipe_resp.bits.id.poke(1.U)
      dut.clock.step()

      dut.io.pipe_resp.bits.id.poke(0.U)
      dut.clock.step()

      pokeDefaultProbe(dut)
      dut.io.pipe_resp.valid.poke(false.B)
      dut.io.pipe_req.valid.expect(false.B)
    }
  }

  it should "block a same-block probe until the older probe completes" in {
    test(new ProbeQueue(params)) { dut =>
      val firstAddr = BigInt("80000100", 16)
      val sameBlockAddr = BigInt("80000138", 16)

      pokeDefaultProbe(dut)
      dut.io.pipe_req.ready.poke(true.B)
      dut.io.pipe_resp.valid.poke(false.B)
      dut.io.pipe_resp.bits.success.poke(true.B)
      dut.io.flush.poke(false.B)
      dut.clock.step()

      dut.io.mem_probe.valid.poke(true.B)
      dut.io.mem_probe.bits.address.poke(firstAddr.U)
      dut.io.mem_probe.bits.source.poke(1.U)
      dut.io.mem_probe.bits.size.poke(6.U)
      dut.io.mem_probe.bits.param.poke(0.U)
      dut.io.mem_probe.ready.expect(true.B)
      dut.clock.step()

      pokeDefaultProbe(dut)
      dut.io.pipe_req.valid.expect(true.B)
      dut.io.pipe_req.bits.address.expect(firstAddr.U)
      dut.io.pipe_req.bits.id.expect(0.U)
      dut.clock.step()

      dut.io.mem_probe.valid.poke(true.B)
      dut.io.mem_probe.bits.address.poke(sameBlockAddr.U)
      dut.io.mem_probe.bits.source.poke(2.U)
      dut.io.mem_probe.bits.size.poke(6.U)
      dut.io.mem_probe.bits.param.poke(1.U)
      dut.io.mem_probe.ready.expect(false.B)
      dut.clock.step()

      dut.io.pipe_resp.valid.poke(true.B)
      dut.io.pipe_resp.bits.id.poke(0.U)
      dut.clock.step()

      dut.io.pipe_resp.valid.poke(false.B)
      dut.io.mem_probe.ready.expect(true.B)
    }
  }
}
