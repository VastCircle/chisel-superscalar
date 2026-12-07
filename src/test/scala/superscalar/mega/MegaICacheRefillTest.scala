package superscalar.mega

import chisel3._
import chiseltest._
import firrtl2.options.TargetDirAnnotation
import freechips.rocketchip.tilelink.TLMessages
import org.chipsalliance.cde.config.Parameters
import org.scalatest.flatspec.AnyFlatSpec
import superscalar.common._
import superscalar.frontend.icache._

class MegaICacheRefillTest extends AnyFlatSpec with ChiselScalatestTester {
  implicit val p: Parameters = Parameters.empty.alterPartial {
    case SSCoreParamsKey => SSCoreConfigs("mega", SSCoreParams(enableDifftest = false))
  }
  private val config = ICacheConfig.fromCore(p(SSCoreParamsKey))

  private def clear(data: Data): Unit = data match {
    case value: Bool => value.poke(false.B)
    case value: UInt => value.poke(0.U)
    case value: SInt => value.poke(0.S)
    case record: Record => record.elements.values.foreach(clear)
    case vector: Vec[_] => vector.foreach(clear)
  }

  it should "assemble all eight bus beats into four fetch words and drain cancelled refills" in {
    test(new ICacheMissUnit(config, config.nMSHRs)).withAnnotations(Seq(
      TargetDirAnnotation("build/tests/mega/icache-refill")
    ) ++ MegaTestBackend.annotations) { dut =>
      clear(dut.io.alloc_req.bits)
      dut.io.alloc_req.valid.poke(false.B)
      clear(dut.io.mem.d.bits)
      dut.io.mem.d.valid.poke(false.B)
      dut.io.mem.a.ready.poke(true.B)
      dut.io.fencei.poke(false.B)
      dut.io.probe_valid.poke(false.B)
      dut.io.probe_pblock.poke(0.U)
      dut.clock.step()
      for (cancel <- Seq(false, true, false)) {
        dut.io.alloc_req.valid.poke(true.B)
        dut.io.alloc_req.bits.paddr.poke(0x80000000L.U)
        dut.io.alloc_req.ready.expect(true.B)
        dut.clock.step()
        dut.io.alloc_req.valid.poke(false.B)
        dut.io.mem.a.valid.expect(true.B)
        val source = dut.io.mem.a.bits.source.peek().litValue
        dut.clock.step()
        if (cancel) {
          dut.io.fencei.poke(true.B)
          dut.clock.step()
          dut.io.fencei.poke(false.B)
        }
        val beats = (0 until 8).map(i => BigInt("1122334455667700", 16) + i)
        for (beat <- 0 until 8) {
          dut.io.mem.d.valid.poke(true.B)
          dut.io.mem.d.bits.opcode.poke(TLMessages.AccessAckData)
          dut.io.mem.d.bits.size.poke(6.U)
          dut.io.mem.d.bits.source.poke(source.U)
          dut.io.mem.d.bits.data.poke(beats(beat).U)
          dut.io.fetch_resp.valid.expect((beat == 7 && !cancel).B)
          dut.io.data_write.valid.expect((beat == 7 && !cancel).B)
          if (beat == 7 && !cancel) {
            for (word <- 0 until 4) {
              val expected = beats(word * 2) | (beats(word * 2 + 1) << 64)
              dut.io.fetch_resp.bits.data(word).expect(expected.U)
              dut.io.data_write.data(word).expect(expected.U)
            }
          }
          dut.clock.step()
          dut.io.mem.d.valid.poke(false.B)
          dut.clock.step()
        }
        dut.io.busy.expect(false.B)
      }
    }
  }
}
