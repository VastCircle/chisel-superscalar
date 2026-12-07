package superscalar.backend.rob

import chisel3._
import chiseltest._
import org.chipsalliance.cde.config.Parameters
import org.scalatest.flatspec.AnyFlatSpec
import superscalar.common._

class RobTrapEventTest extends AnyFlatSpec with ChiselScalatestTester {
  implicit val p: Parameters = new SSCoreConfig().toInstance

  private def initRob(dut: Rob): Unit = {
    dut.io.redirect.valid.poke(false.B)
    dut.io.snapshot_resp.valid.poke(false.B)
    dut.io.snapshot_resp.rob_ptr.flag.poke(false.B)
    dut.io.snapshot_resp.rob_ptr.value.poke(0.U)
    dut.io.trap_target.poke(0x80000000L.U)
    dut.io.trap_return_target.poke(0x1000L.U)
    dut.io.interrupt.valid.poke(false.B)
    dut.io.interrupt.bits.cause.poke(0.U)
    dut.io.wfi_wake.poke(false.B)
    for (i <- 0 until 32) {
      dut.io.arch_reg_map(i).poke(i.U)
      dut.io.arch_reg_read(i).data.poke(0.U)
    }
    for (wb <- dut.io.wb_res) {
      wb.valid.poke(false.B)
      wb.bits.rob_ptr.flag.poke(false.B)
      wb.bits.rob_ptr.value.poke(0.U)
      wb.bits.exception.poke(false.B)
      wb.bits.exception_vec.poke(0.U)
    }
    for (i <- 0 until dut.io.from_dispatch.length) {
      dut.io.from_dispatch(i).valid.poke(false.B)
      dut.io.from_dispatch(i).bits.exception.poke(false.B)
      dut.io.from_dispatch(i).bits.exception_vec.poke(0.U)
    }
  }

  behavior of "ROB Trap Handling"

  it should "raise a local redirect when the head instruction completes with an exception" in {
    test(new Rob()) { dut =>
      initRob(dut)
      dut.clock.step(1)

      dut.io.from_dispatch(0).valid.poke(true.B)
      dut.io.from_dispatch(0).bits.pc.poke(0x1000.U)
      dut.io.from_dispatch(0).bits.inst.poke("h00000073".U)
      dut.io.from_dispatch(0).bits.ldst.poke(0.U)
      dut.io.from_dispatch(0).bits.pdst.poke(0.U)
      dut.io.from_dispatch(0).bits.old_pdst.poke(0.U)
      dut.clock.step(1)

      dut.io.from_dispatch(0).valid.poke(false.B)
      dut.io.wb_res(0).valid.poke(true.B)
      dut.io.wb_res(0).bits.rob_ptr.flag.poke(false.B)
      dut.io.wb_res(0).bits.rob_ptr.value.poke(0.U)
      dut.io.wb_res(0).bits.exception.poke(true.B)
      dut.io.wb_res(0).bits.exception_vec.poke(11.U)
      dut.clock.step(1)

      dut.io.wb_res(0).valid.poke(false.B)
      dut.io.local_redirect.valid.expect(true.B)
      dut.io.local_redirect.bits.target.expect(0x80000000L.U)
      dut.io.trap.valid.expect(true.B)
      dut.io.trap.bits.cause.expect(11.U)
      dut.io.commit(0).valid.expect(false.B)
    }
  }

  it should "sign extend high virtual addresses into trapValue" in {
    test(new Rob()) { dut =>
      initRob(dut)
      dut.clock.step(1)

      val badAddress = BigInt("d801d8a003", 16)
      val expectedTrapValue = BigInt("ffffffd801d8a003", 16)

      dut.io.from_dispatch(0).valid.poke(true.B)
      dut.io.from_dispatch(0).bits.pc.poke(BigInt("ffffffff80001cb0", 16).U)
      dut.io.from_dispatch(0).bits.inst.poke("h0005b703".U)
      dut.io.from_dispatch(0).bits.ldst.poke(14.U)
      dut.io.from_dispatch(0).bits.pdst.poke(14.U)
      dut.io.from_dispatch(0).bits.old_pdst.poke(0.U)
      dut.clock.step(1)

      dut.io.from_dispatch(0).valid.poke(false.B)
      dut.io.wb_res(0).valid.poke(true.B)
      dut.io.wb_res(0).bits.rob_ptr.flag.poke(false.B)
      dut.io.wb_res(0).bits.rob_ptr.value.poke(0.U)
      dut.io.wb_res(0).bits.exception.poke(true.B)
      dut.io.wb_res(0).bits.exception_vec.poke(4.U)
      dut.io.wb_res(0).bits.mem_addr.poke(badAddress.U)
      dut.clock.step(1)

      dut.io.wb_res(0).valid.poke(false.B)
      dut.io.trap.valid.expect(true.B)
      dut.io.trap.bits.cause.expect(4.U)
      dut.io.trap.bits.trap_value.expect(expectedTrapValue.U)
    }
  }

  it should "take a pending interrupt at the precise ROB head" in {
    test(new Rob()) { dut =>
      initRob(dut)
      dut.clock.step(1)

      dut.io.from_dispatch(0).valid.poke(true.B)
      dut.io.from_dispatch(0).bits.pc.poke(0x2000.U)
      dut.io.from_dispatch(0).bits.inst.poke("h00100093".U)
      dut.io.from_dispatch(0).bits.ldst.poke(1.U)
      dut.io.from_dispatch(0).bits.pdst.poke(1.U)
      dut.io.from_dispatch(0).bits.old_pdst.poke(0.U)
      dut.clock.step(1)

      dut.io.from_dispatch(0).valid.poke(false.B)
      dut.io.wb_res(0).valid.poke(true.B)
      dut.io.wb_res(0).bits.rob_ptr.flag.poke(false.B)
      dut.io.wb_res(0).bits.rob_ptr.value.poke(0.U)
      dut.clock.step(1)

      dut.io.wb_res(0).valid.poke(false.B)
      dut.io.interrupt.valid.poke(true.B)
      dut.io.interrupt.bits.cause.poke(7.U)
      dut.io.local_redirect.valid.expect(true.B)
      dut.io.local_redirect.bits.target.expect(0x80000000L.U)
      dut.io.local_redirect.bits.flush_itself.expect(true.B)
      dut.io.trap.valid.expect(true.B)
      dut.io.trap.bits.interrupt.expect(true.B)
      dut.io.trap.bits.cause.expect(7.U)
      dut.io.commit(0).valid.expect(false.B)
    }
  }

  it should "treat mret as a precise return redirect at the ROB head" in {
    test(new Rob()) { dut =>
      initRob(dut)
      dut.clock.step(1)

      dut.io.from_dispatch(0).valid.poke(true.B)
      dut.io.from_dispatch(0).bits.pc.poke(0x2000.U)
      dut.io.from_dispatch(0).bits.inst.poke("h30200073".U)
      dut.io.from_dispatch(0).bits.ldst.poke(0.U)
      dut.io.from_dispatch(0).bits.pdst.poke(0.U)
      dut.io.from_dispatch(0).bits.old_pdst.poke(0.U)
      dut.clock.step(1)

      dut.io.from_dispatch(0).valid.poke(false.B)
      dut.io.wb_res(0).valid.poke(true.B)
      dut.io.wb_res(0).bits.rob_ptr.flag.poke(false.B)
      dut.io.wb_res(0).bits.rob_ptr.value.poke(0.U)
      dut.clock.step(1)

      dut.io.wb_res(0).valid.poke(false.B)
      dut.io.local_redirect.valid.expect(true.B)
      dut.io.local_redirect.bits.target.expect(0x1000L.U)
      dut.io.local_redirect.bits.flush_itself.expect(false.B)
      dut.io.trap.valid.expect(false.B)
      dut.io.trap_return.expect(true.B)
      dut.io.commit(0).valid.expect(true.B)
      dut.io.commit(0).inst.expect("h30200073".U)
    }
  }

  it should "commit flush_on_commit instructions before redirecting younger state" in {
    test(new Rob()) { dut =>
      initRob(dut)
      dut.clock.step(1)

      dut.io.from_dispatch(0).valid.poke(true.B)
      dut.io.from_dispatch(0).bits.pc.poke(0x4000.U)
      dut.io.from_dispatch(0).bits.inst.poke("h0ff0000f".U)
      dut.io.from_dispatch(0).bits.flush_on_commit.poke(true.B)
      dut.io.from_dispatch(0).bits.ldst.poke(10.U)
      dut.io.from_dispatch(0).bits.pdst.poke(10.U)
      dut.io.from_dispatch(0).bits.old_pdst.poke(5.U)
      dut.clock.step(1)

      dut.io.from_dispatch(0).valid.poke(false.B)
      dut.io.wb_res(0).valid.poke(true.B)
      dut.io.wb_res(0).bits.rob_ptr.flag.poke(false.B)
      dut.io.wb_res(0).bits.rob_ptr.value.poke(0.U)
      dut.clock.step(1)

      dut.io.wb_res(0).valid.poke(false.B)
      dut.io.local_redirect.valid.expect(true.B)
      dut.io.local_redirect.bits.target.expect(0x4004L.U)
      dut.io.local_redirect.bits.flush_itself.expect(false.B)
      dut.io.trap.valid.expect(false.B)
      dut.io.trap_return.expect(false.B)
      dut.io.commit(0).valid.expect(true.B)
      dut.io.commit(0).inst.expect("h0ff0000f".U)
    }
  }

  it should "keep normal instructions on the commit path" in {
    test(new Rob()) { dut =>
      initRob(dut)
      dut.clock.step(1)

      dut.io.from_dispatch(0).valid.poke(true.B)
      dut.io.from_dispatch(0).bits.pc.poke(0x3000.U)
      dut.io.from_dispatch(0).bits.inst.poke("h00a50533".U)
      dut.io.from_dispatch(0).bits.ldst.poke(10.U)
      dut.io.from_dispatch(0).bits.pdst.poke(10.U)
      dut.io.from_dispatch(0).bits.old_pdst.poke(5.U)
      dut.clock.step(1)

      dut.io.from_dispatch(0).valid.poke(false.B)
      dut.io.wb_res(0).valid.poke(true.B)
      dut.io.wb_res(0).bits.rob_ptr.flag.poke(false.B)
      dut.io.wb_res(0).bits.rob_ptr.value.poke(0.U)
      dut.clock.step(1)

      dut.io.wb_res(0).valid.poke(false.B)
      dut.io.local_redirect.valid.expect(false.B)
      dut.io.commit(0).valid.expect(true.B)
      dut.io.commit(0).inst.expect("h00a50533".U)
    }
  }
}
