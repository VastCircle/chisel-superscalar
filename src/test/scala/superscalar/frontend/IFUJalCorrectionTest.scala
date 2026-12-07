package superscalar.frontend

import chisel3._
import chiseltest._
import freechips.rocketchip.tile.TileKey
import org.chipsalliance.cde.config.Parameters
import org.scalatest.flatspec.AnyFlatSpec
import superscalar.common._
import superscalar.tile.SuperscalarTileParams

class IFUJalCorrectionTest extends AnyFlatSpec with ChiselScalatestTester {
  implicit val p: Parameters = Parameters.empty.alterPartial {
    case SSCoreParamsKey => SSCoreParams()
    case TileKey => SuperscalarTileParams()
  }

  private def clear(data: Data): Unit = data match {
    case x if chisel3.reflect.DataMirror.directionOf(x) == ActualDirection.Output => ()
    case x: Bool => x.poke(false.B)
    case x: UInt => x.poke(0.U)
    case x: SInt => x.poke(0.S)
    case x: Record => x.elements.values.foreach(clear)
    case x: Vec[_] => x.foreach(clear)
  }

  private def init(dut: IFU): Unit = {
    dut.io.ftq_resp.ready.poke(true.B)
    clear(dut.io.from_ftq.req.bits)
    clear(dut.io.from_ftq.ftq_ptr)
    clear(dut.io.from_ftq.redirect)
    clear(dut.io.from_ftq.flush_from_bpu)
    clear(dut.io.from_icache.bits)
    dut.io.from_ftq.req.valid.poke(false.B)
    dut.io.from_icache.valid.poke(false.B)
    dut.io.to_icache.ready.poke(true.B)
    dut.io.to_i_buffer.ready.poke(false.B)
    dut.io.hold_fetch.poke(false.B)
    dut.io.fencei.poke(false.B)
    dut.clock.step()
  }

  private def jal(offset: Int, rd: Int = 1): BigInt = {
    val imm = BigInt(offset) & 0x1fffff
    (((imm >> 20) & 1) << 31) | (((imm >> 1) & 0x3ff) << 21) |
      (((imm >> 11) & 1) << 20) | (((imm >> 12) & 0xff) << 12) |
      (BigInt(rd) << 7) | 0x6f
  }

  private def response(dut: IFU, ptr: Int, pc: Int, data: BigInt,
                       epoch: Int = 0, pred: Int = -1, target: Int = 0): Unit = {
    clear(dut.io.from_icache.bits)
    dut.io.from_icache.valid.poke(true.B)
    dut.io.from_icache.bits.ftq_ptr.value.poke(ptr.U)
    dut.io.from_icache.bits.epoch.poke(epoch.U)
    dut.io.from_icache.bits.start_pc.poke(pc.U)
    dut.io.from_icache.bits.fall_through_pc.poke((pc + 8).U)
    dut.io.from_icache.bits.fetch_mask.poke(15.U)
    dut.io.from_icache.bits.cfi_idx.valid.poke((pred >= 0).B)
    dut.io.from_icache.bits.cfi_idx.bits.poke(math.max(0, pred).U)
    dut.io.from_icache.bits.pred_target.poke(target.U)
    dut.io.from_icache.bits.data.poke(data.U)
  }

  private def reachF3(dut: IFU): Unit = {
    dut.io.from_icache.ready.expect(true.B)
    dut.clock.step()
    dut.io.from_icache.valid.poke(false.B)
    dut.clock.step()
    dut.io.to_i_buffer.valid.expect(true.B)
  }

  behavior of "IFU direct-JAL repair"

  it should "hold a correction and its instructions until FTQ accepts both" in {
    test(new IFU) { dut =>
      init(dut)
      response(dut, 2, 0x1000, (BigInt("00000013", 16) << 32) | jal(256))
      reachF3(dut)
      dut.io.ftq_resp.ready.poke(false.B)
      dut.io.to_i_buffer.ready.poke(true.B)
      for (_ <- 0 until 8) {
        dut.io.to_i_buffer.valid.expect(false.B)
        dut.io.ftq_resp.valid.expect(true.B)
        dut.io.ftq_resp.bits.correction.valid.expect(true.B)
        dut.io.ftq_resp.bits.correction.bits.target.expect(0x1100.U)
        dut.clock.step()
      }
      dut.io.ftq_resp.ready.poke(true.B)
      dut.io.to_i_buffer.valid.expect(true.B)
      dut.io.ftq_resp.valid.expect(true.B)
      dut.clock.step()
      dut.io.to_i_buffer.valid.expect(false.B)
      dut.io.ftq_resp.valid.expect(false.B)
    }
  }

  it should "adopt the raw taken prediction for a complete last-parcel RVC branch under stall" in {
    test(new IFU) { dut =>
      init(dut)
      response(dut, 2, 0x1000, BigInt("ffe5000100010001", 16)) // c.bnez a5,-8
      dut.io.from_icache.bits.raw_pred_valid.poke(8.U)
      dut.io.from_icache.bits.raw_pred_taken.poke(8.U)
      reachF3(dut)
      for (_ <- 0 until 3) {
        dut.io.to_i_buffer.bits.valid_mask.expect(15.U)
        dut.io.to_i_buffer.bits.pred_taken(3).expect(true.B)
        dut.io.to_i_buffer.bits.pred_target(3).expect(0xffe.U)
        dut.io.ftq_resp.valid.expect(false.B)
        dut.clock.step()
      }
      dut.io.to_i_buffer.ready.poke(true.B)
      dut.io.ftq_resp.bits.correction.valid.expect(true.B)
      dut.io.ftq_resp.bits.correction.bits.cfi_type.expect(CFI_BR)
      dut.io.ftq_resp.bits.correction.bits.ftq_ptr.value.expect(2.U)
      dut.io.ftq_resp.bits.correction.bits.offset.expect(3.U)
      dut.io.ftq_resp.bits.correction.bits.taken.expect(true.B)
      dut.io.ftq_resp.bits.correction.bits.target.expect(0xffe.U)
    }
  }

  it should "keep the raw direction and original owner for an assembled split RVI branch" in {
    test(new IFU) { dut =>
      init(dut)
      val inst = BigInt("00000463", 16) // beq zero,zero,+8
      response(dut, 2, 0x1000, ((inst & 0xffff) << 48) | BigInt("000100010001", 16))
      dut.io.from_icache.bits.raw_pred_valid.poke(8.U)
      dut.io.from_icache.bits.raw_pred_taken.poke(8.U)
      reachF3(dut)
      dut.io.to_i_buffer.ready.poke(true.B)
      dut.io.ftq_resp.bits.trailing_half.valid.expect(true.B)
      dut.clock.step(); dut.io.to_i_buffer.ready.poke(false.B)
      response(dut, 3, 0x1008, (inst >> 16) | (BigInt("000100010001", 16) << 16))
      reachF3(dut)
      dut.io.to_i_buffer.bits.insts(0).expect(inst.U)
      dut.io.to_i_buffer.bits.pred_taken(0).expect(true.B)
      dut.io.to_i_buffer.bits.pred_target(0).expect(0x100e.U)
      dut.io.to_i_buffer.bits.ftq_ptr(0).value.expect(2.U)
      dut.io.to_i_buffer.bits.ftq_offset(0).expect(3.U)
      dut.io.to_i_buffer.bits.valid_mask.expect(1.U)
      dut.io.to_i_buffer.ready.poke(true.B)
      dut.io.ftq_resp.bits.correction.bits.cfi_type.expect(CFI_BR)
      dut.io.ftq_resp.bits.correction.bits.ftq_ptr.value.expect(2.U)
      dut.io.ftq_resp.bits.correction.bits.offset.expect(3.U)
      dut.io.ftq_resp.bits.correction.bits.taken.expect(true.B)
    }
  }

  for ((valid, taken) <- Seq((false, true), (true, false))) {
    it should s"leave a last-parcel branch sequential for raw valid=$valid taken=$taken" in {
      test(new IFU) { dut =>
        init(dut)
        response(dut, 2, 0x1000, BigInt("ffe5000100010001", 16))
        dut.io.from_icache.bits.raw_pred_valid.poke((if (valid) 8 else 0).U)
        dut.io.from_icache.bits.raw_pred_taken.poke((if (taken) 8 else 0).U)
        reachF3(dut)
        dut.io.to_i_buffer.bits.pred_taken(3).expect(false.B)
        dut.io.to_i_buffer.ready.poke(true.B)
        dut.io.ftq_resp.bits.correction.valid.expect(false.B)
      }
    }
  }

  for (offset <- Seq(0x100, -0x100, 0)) {
    it should s"repair an unpredicted JAL offset $offset exactly once after backpressure" in {
      test(new IFU) { dut =>
        init(dut)
        val inst = jal(offset)
        response(dut, ptr = 3, pc = 0x1000, data = inst | (BigInt(0x13) << 32))
        reachF3(dut)
        for (_ <- 0 until 3) {
          dut.io.to_i_buffer.bits.valid_mask.expect(1.U)
          dut.io.to_i_buffer.bits.insts(0).expect(inst.U)
          dut.io.to_i_buffer.bits.pred_taken(0).expect(true.B)
          dut.io.to_i_buffer.bits.pred_target(0).expect((0x1000 + offset).U)
          dut.io.ftq_resp.valid.expect(false.B)
          dut.clock.step()
        }
        dut.io.to_i_buffer.ready.poke(true.B)
        dut.io.ftq_resp.valid.expect(true.B)
        dut.io.ftq_resp.bits.correction.valid.expect(true.B)
        dut.io.ftq_resp.bits.correction.bits.ftq_ptr.value.expect(3.U)
        dut.io.ftq_resp.bits.correction.bits.offset.expect(0.U)
        dut.io.ftq_resp.bits.correction.bits.taken.expect(true.B)
        dut.io.ftq_resp.bits.jal_target.expect((0x1000 + offset).U)
        dut.clock.step()
        dut.io.ftq_resp.valid.expect(false.B)
        dut.io.to_i_buffer.valid.expect(false.B)
      }
    }
  }

  it should "repair a wrong target while preserving the JAL itself" in {
    test(new IFU) { dut =>
      init(dut)
      response(dut, 1, 0x1000, jal(0x100), pred = 0, target = 0x1200)
      reachF3(dut)
      dut.io.to_i_buffer.bits.pred_target(0).expect(0x1100.U)
      dut.io.to_i_buffer.ready.poke(true.B)
      dut.io.ftq_resp.bits.correction.valid.expect(true.B)
      dut.io.ftq_resp.bits.correction.bits.target.expect(0x1100.U)
    }
  }

  it should "preserve a correctly predicted target response without changing its epoch" in {
    test(new IFU) { dut =>
      init(dut)
      response(dut, 1, 0x1000, jal(0x100), pred = 0, target = 0x1100)
      reachF3(dut)
      dut.io.to_i_buffer.ready.poke(true.B)
      dut.io.ftq_resp.bits.correction.valid.expect(false.B)
      response(dut, 2, 0x1100, BigInt("0000001300000013", 16))
      dut.clock.step()
      dut.io.from_icache.valid.poke(false.B)
      dut.clock.step()
      dut.io.to_i_buffer.valid.expect(true.B)
      dut.io.to_i_buffer.bits.pc(0).expect(0x1100.U)
    }
  }

  it should "expand C.J before calculating its direct target" in {
    test(new IFU) { dut =>
      init(dut)
      response(dut, 1, 0x1000, BigInt("000100010001a001", 16)) // c.j 0
      reachF3(dut)
      dut.io.to_i_buffer.bits.is_rvc(0).expect(true.B)
      dut.io.to_i_buffer.bits.insts(0).expect(0x6f.U)
      dut.io.to_i_buffer.bits.valid_mask.expect(1.U)
      dut.io.to_i_buffer.bits.pred_target(0).expect(0x1000.U)
    }
  }

  it should "retain the older FTQ owner when JAL spans two fetch blocks" in {
    test(new IFU) { dut =>
      init(dut)
      val inst = jal(0x100)
      response(dut, 2, 0x1000, ((inst & 0xffff) << 48) | BigInt("000100010001", 16))
      reachF3(dut)
      dut.io.to_i_buffer.bits.valid_mask.expect(7.U)
      dut.io.to_i_buffer.ready.poke(true.B)
      dut.io.ftq_resp.bits.trailing_half.valid.expect(true.B)
      dut.io.ftq_resp.bits.trailing_half.bits.value.expect(2.U)
      dut.clock.step()
      dut.io.to_i_buffer.ready.poke(false.B)
      response(dut, 3, 0x1008, (inst >> 16) | (BigInt("000100010001", 16) << 16))
      reachF3(dut)
      dut.io.to_i_buffer.bits.pc(0).expect(0x1006.U)
      dut.io.to_i_buffer.bits.insts(0).expect(inst.U)
      dut.io.to_i_buffer.bits.ftq_ptr(0).value.expect(2.U)
      dut.io.to_i_buffer.bits.ftq_offset(0).expect(3.U)
      dut.io.to_i_buffer.bits.valid_mask.expect(1.U)
      dut.io.to_i_buffer.bits.pred_target(0).expect(0x1106.U)
      dut.io.to_i_buffer.ready.poke(true.B)
      dut.io.ftq_resp.bits.correction.bits.ftq_ptr.value.expect(2.U)
      dut.io.ftq_resp.bits.correction.bits.offset.expect(3.U)
      dut.io.ftq_resp.bits.correction.bits.taken.expect(true.B)
    }
  }

  it should "repair a false BTB CFI hit to the sequential PC after the real instruction" in {
    test(new IFU) { dut =>
      init(dut)
      // The BTB predicts slot 0 as a taken CFI, but the fetched instruction
      // is a 32-bit ADDI. The repair must retain that instruction and resume
      // at its actual sequential successor.
      response(dut, ptr = 3, pc = 0x1000, data = 0x00000013, pred = 0, target = 0x2000)
      reachF3(dut)
      dut.io.to_i_buffer.ready.poke(true.B)
      dut.io.to_i_buffer.bits.valid_mask.expect(1.U)
      dut.io.to_i_buffer.bits.insts(0).expect(0x00000013.U)
      dut.io.to_i_buffer.bits.pred_taken(0).expect(false.B)
      dut.io.ftq_resp.valid.expect(true.B)
      dut.io.ftq_resp.bits.correction.valid.expect(true.B)
      dut.io.ftq_resp.bits.correction.bits.offset.expect(0.U)
      dut.io.ftq_resp.bits.correction.bits.target.expect(0x1004.U)
      dut.io.ftq_resp.bits.correction.bits.cfi_type.expect(CFI_X)
      dut.io.ftq_resp.bits.correction.bits.taken.expect(false.B)
    }
  }

  it should "advance by two bytes after a false hit on a compressed instruction" in {
    test(new IFU) { dut =>
      init(dut)
      response(dut, ptr = 3, pc = 0x1000, data = 0x00000001, pred = 0, target = 0x2000)
      reachF3(dut)
      dut.io.to_i_buffer.ready.poke(true.B)
      dut.io.to_i_buffer.bits.valid_mask.expect(1.U)
      dut.io.to_i_buffer.bits.is_rvc(0).expect(true.B)
      dut.io.to_i_buffer.bits.pred_taken(0).expect(false.B)
      dut.io.ftq_resp.bits.correction.valid.expect(true.B)
      dut.io.ftq_resp.bits.correction.bits.target.expect(0x1002.U)
      dut.io.ftq_resp.bits.correction.bits.taken.expect(false.B)
    }
  }

  it should "discard simultaneous and later stale responses after a correction" in {
    test(new IFU) { dut =>
      init(dut)
      response(dut, 1, 0x1000, jal(0x100))
      reachF3(dut)
      response(dut, 2, 0x1008, BigInt("0000001300000013", 16))
      dut.io.to_i_buffer.ready.poke(true.B)
      dut.io.from_icache.ready.expect(true.B)
      dut.clock.step()
      dut.io.to_i_buffer.valid.expect(false.B)
      dut.clock.step(2)
      dut.io.to_i_buffer.valid.expect(false.B)
      response(dut, 2, 0x1100, BigInt("0000001300000013", 16), epoch = 1)
      dut.clock.step()
      dut.io.from_icache.valid.poke(false.B)
      dut.clock.step()
      dut.io.to_i_buffer.valid.expect(true.B)
      dut.io.to_i_buffer.bits.pc(0).expect(0x1100.U)
    }
  }

  for (fence <- Seq(false, true)) {
    it should s"prioritize an older ${if (fence) "fence.i" else "backend redirect"} over JAL repair" in {
      test(new IFU) { dut =>
        init(dut)
        response(dut, 1, 0x1000, jal(0x100))
        reachF3(dut)
        dut.io.to_i_buffer.ready.poke(true.B)
        dut.io.fencei.poke(fence.B)
        dut.io.from_ftq.redirect.valid.poke((!fence).B)
        dut.io.to_i_buffer.valid.expect(false.B)
        dut.io.ftq_resp.valid.expect(false.B)
        dut.clock.step()
        dut.io.fencei.poke(false.B)
        dut.io.from_ftq.redirect.valid.poke(false.B)
        dut.io.to_i_buffer.valid.expect(false.B)
      }
    }
  }

  it should "leave a generic JALR for target prediction and backend verification" in {
    test(new IFU) { dut =>
      init(dut)
      response(dut, 1, 0x1000, BigInt("0000001300008067", 16)) // ret; nop
      reachF3(dut)
      dut.io.to_i_buffer.bits.valid_mask.expect(5.U)
      dut.io.to_i_buffer.bits.pred_taken(0).expect(false.B)
      dut.io.to_i_buffer.ready.poke(true.B)
      dut.io.ftq_resp.bits.correction.valid.expect(false.B)
    }
  }
}
