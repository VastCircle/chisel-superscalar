package superscalar.lsu.dcache

import chisel3._
import chiseltest._
import org.chipsalliance.cde.config.Parameters
import org.scalatest.flatspec.AnyFlatSpec
import superscalar.common.{SSCoreParams, SSCoreParamsKey, StorageType}

private class ObservableDCache(implicit p: Parameters) extends NonBlockingDCache() {
  val replacement_update = IO(Output(chiselTypeOf(replacer.io.access)))
  replacement_update := replacer.io.access
}

class DCacheReplacementTest extends AnyFlatSpec with ChiselScalatestTester {
  implicit val p: Parameters = Parameters.empty.alterPartial {
    case SSCoreParamsKey => SSCoreParams(enableDifftest = false)
  }

  private def zero(data: Data): Unit = data match {
    case value: Bool => value.poke(false.B)
    case value: UInt => value.poke(0.U)
    case value: Vec[_] => value.foreach(zero)
    case value: Record => value.elements.values.foreach(zero)
    case other => throw new IllegalArgumentException(s"Unsupported input $other")
  }

  behavior of "D-cache replacement updates"

  for (storage <- Seq(StorageType.Reg, StorageType.Sram)) {
    it should s"forward load hits and remain disabled when idle with $storage storage" in {
      implicit val storageParams: Parameters = p.alterPartial {
        case SSCoreParamsKey => SSCoreParams(enableDifftest = false, storageType = storage)
      }
      test(new ObservableDCache()(storageParams)).withAnnotations(Seq(VerilatorBackendAnnotation)) { dut =>
        zero(dut.io.store.bits)
        zero(dut.io.atomic_req.bits)
        zero(dut.io.redirect)
        zero(dut.io.mem.b.bits)
        zero(dut.io.mem.d.bits)
        dut.io.store.valid.poke(false.B)
        dut.io.atomic_req.valid.poke(false.B)
        dut.io.lrsc_hold.poke(false.B)
        dut.io.flush.poke(false.B)
        dut.io.debug_snapshot.poke(false.B)
        dut.io.mem.a.ready.poke(true.B)
        dut.io.mem.c.ready.poke(true.B)
        dut.io.mem.e.ready.poke(true.B)
        dut.io.mem.b.valid.poke(false.B)
        dut.io.mem.d.valid.poke(false.B)
        val request = dut.io.load(0).to_dcache
        request.s0_valid.poke(false.B)
        request.s0_vaddr.poke(0.U)
        request.s1_paddr.poke(0.U)
        request.s1_allow.poke(true.B)
        request.s1_kill.poke(false.B)
        request.s2_kill.poke(false.B)
        dut.clock.step(70)
        dut.replacement_update.valid.expect(false.B)

        // Fill each invalid way through the real MissQueue/TileLink refill path.
        // A line's response bytes encode its address so hits verify tag/data too.
        for (way <- 0 until 4) {
          val address = BigInt("80000000", 16) + way * 4096
          request.s0_vaddr.poke(address.U)
          request.s1_paddr.poke(address.U)
          request.s0_valid.poke(true.B)
          var cycles = 0
          while (!dut.io.load(0).from_dcache.s0_ready.peek().litToBoolean && cycles < 100) {
            dut.clock.step()
            cycles += 1
          }
          assert(cycles < 100, "initial load never accepted")
          dut.clock.step()
          request.s0_valid.poke(false.B)
          cycles = 0
          while (!dut.io.mem.a.valid.peek().litToBoolean && cycles < 100) {
            dut.clock.step()
            cycles += 1
          }
          assert(cycles < 100, "cache miss never requested a line")
          dut.io.mem.a.bits.address.expect(address.U)
          val source = dut.io.mem.a.bits.source.peek().litValue
          dut.clock.step()
          dut.io.mem.d.bits.opcode.poke(5.U) // GrantData
          dut.io.mem.d.bits.param.poke(0.U) // toT
          dut.io.mem.d.bits.size.poke(6.U)
          dut.io.mem.d.bits.source.poke(source.U)
          dut.io.mem.d.bits.sink.poke(0.U)
          for (_ <- 0 until 8) {
            dut.io.mem.d.bits.data.poke(address.U)
            dut.io.mem.d.valid.poke(true.B)
            cycles = 0
            while (!dut.io.mem.d.ready.peek().litToBoolean && cycles < 100) {
              dut.clock.step()
              cycles += 1
            }
            assert(cycles < 100, "refill did not accept GrantData")
            dut.clock.step()
          }
          dut.io.mem.d.valid.poke(false.B)
          dut.clock.step(25)

          request.s0_valid.poke(true.B)
          dut.io.load(0).from_dcache.s0_ready.expect(true.B)
          dut.clock.step()
          request.s0_valid.poke(false.B)
          dut.clock.step()
          dut.io.load(0).from_dcache.s2_hit.expect(true.B)
          dut.io.load(0).from_dcache.s2_data.expect(address.U)
          dut.replacement_update.valid.expect(true.B)
          dut.replacement_update.set.expect(0.U)
          dut.replacement_update.way.expect(way.U)
          dut.clock.step(3)
          dut.replacement_update.valid.expect(false.B)
        }
      }
    }
  }
}
