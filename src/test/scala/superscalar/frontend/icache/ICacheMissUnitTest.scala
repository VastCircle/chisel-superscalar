package superscalar.frontend.icache

import bus.tilelink.SSTileLink
import chisel3._
import chiseltest._
import freechips.rocketchip.tilelink.TLMessages
import org.chipsalliance.cde.config.Parameters
import org.scalatest.flatspec.AnyFlatSpec
import superscalar.common._

class ICacheMissUnitTest extends AnyFlatSpec with ChiselScalatestTester {
  private def clear(data: Data): Unit = data match {
    case value: Bool => value.poke(false.B)
    case value: UInt => value.poke(0.U)
    case value: SInt => value.poke(0.S)
    case record: Record => record.elements.values.foreach(clear)
    case vector: Vec[_] => vector.foreach(clear)
  }

  for (profile <- Seq("baseline", "mega")) {
    it should s"collect every bus beat and drain cancelled refills for $profile" in {
      implicit val p: Parameters = Parameters.empty.alterPartial {
        case SSCoreParamsKey => SSCoreConfigs(profile, SSCoreParams(enableDifftest = false))
      }
      val config = ICacheConfig.fromCore(p(SSCoreParamsKey))
      val beatCount = config.blockSize / SSTileLink.beatBytes
      val beatsPerWord = config.fetchBytes / SSTileLink.beatBytes
      test(new ICacheMissUnit(config, config.nMSHRs)) { dut =>
        clear(dut.io.alloc_req.bits)
        clear(dut.io.mem.d.bits)
        dut.io.alloc_req.valid.poke(false.B)
        dut.io.mem.d.valid.poke(false.B)
        dut.io.mem.a.ready.poke(false.B)
        dut.io.fencei.poke(false.B)
        dut.io.probe_valid.poke(false.B)
        dut.io.probe_pblock.poke(0.U)
        dut.clock.step()

        // Reusing the MSHR after a cancelled refill must start at beat zero.
        for (cancel <- Seq(false, true, false)) {
          dut.io.alloc_req.valid.poke(true.B)
          dut.io.alloc_req.bits.paddr.poke(0x80000000L.U)
          dut.io.alloc_req.ready.expect(true.B)
          dut.clock.step()
          dut.io.alloc_req.valid.poke(false.B)
          dut.io.mem.a.valid.expect(true.B)
          val source = dut.io.mem.a.bits.source.peek().litValue
          dut.clock.step(2)
          dut.io.mem.a.valid.expect(true.B)
          dut.io.mem.a.bits.source.expect(source.U)
          dut.io.mem.a.ready.poke(true.B)
          dut.clock.step()
          dut.io.mem.a.ready.poke(false.B)

          val beats = (0 until beatCount).map(i => BigInt("1122334455667700", 16) + i)
          for (beat <- 0 until beatCount) {
            if (cancel && beat == 2) {
              dut.io.fencei.poke(true.B)
              dut.clock.step()
              dut.io.fencei.poke(false.B)
            }
            dut.io.mem.d.valid.poke(true.B)
            dut.io.mem.d.bits.opcode.poke(TLMessages.AccessAckData)
            dut.io.mem.d.bits.size.poke(6.U)
            dut.io.mem.d.bits.source.poke(source.U)
            dut.io.mem.d.bits.data.poke(beats(beat).U)
            val publish = beat == beatCount - 1 && !cancel
            dut.io.fetch_resp.valid.expect(publish.B)
            dut.io.data_write.valid.expect(publish.B)
            dut.io.tag_write.valid.expect(publish.B)
            if (publish) {
              for (word <- 0 until config.refillCycles) {
                val expected = (0 until beatsPerWord).map { lane =>
                  beats(word * beatsPerWord + lane) << (lane * SSTileLink.beatBytes * 8)
                }.reduce(_ | _)
                dut.io.fetch_resp.bits.data(word).expect(expected.U)
                dut.io.data_write.data(word).expect(expected.U)
              }
            }
            dut.clock.step()
            dut.io.mem.d.valid.poke(false.B)
            dut.io.busy.expect((beat != beatCount - 1).B)
            dut.clock.step()
          }
          dut.io.busy.expect(false.B)
        }
      }
    }
  }
}
