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
    dut.io.trapTarget.poke(0x80000000L.U)
    dut.io.trapReturnTarget.poke(0x1000L.U)
    dut.io.interrupt.valid.poke(false.B)
    dut.io.interrupt.bits.cause.poke(0.U)
    dut.io.wfiWake.poke(false.B)
    for (i <- 0 until 32) {
      dut.io.archRegMap(i).poke(i.U)
      dut.io.archRegRead(i).data.poke(0.U)
    }
    for (wb <- dut.io.wb_res) {
      wb.valid.poke(false.B)
      wb.bits.robPtr.flag.poke(false.B)
      wb.bits.robPtr.value.poke(0.U)
      wb.bits.exception.poke(false.B)
      wb.bits.exceptionVec.poke(0.U)
    }
    for (i <- 0 until dut.io.fromDispatch.length) {
      dut.io.fromDispatch(i).valid.poke(false.B)
      dut.io.fromDispatch(i).bits.exception.poke(false.B)
      dut.io.fromDispatch(i).bits.exceptionVec.poke(0.U)
    }
  }

  behavior of "ROB Trap Handling"

  it should "raise a local redirect when the head instruction completes with an exception" in {
    test(new Rob()) { dut =>
      initRob(dut)
      dut.clock.step(1)

      dut.io.fromDispatch(0).valid.poke(true.B)
      dut.io.fromDispatch(0).bits.pc.poke(0x1000.U)
      dut.io.fromDispatch(0).bits.inst.poke("h00000073".U)
      dut.io.fromDispatch(0).bits.ldst.poke(0.U)
      dut.io.fromDispatch(0).bits.pdst.poke(0.U)
      dut.io.fromDispatch(0).bits.old_pdst.poke(0.U)
      dut.clock.step(1)

      dut.io.fromDispatch(0).valid.poke(false.B)
      dut.io.wb_res(0).valid.poke(true.B)
      dut.io.wb_res(0).bits.robPtr.flag.poke(false.B)
      dut.io.wb_res(0).bits.robPtr.value.poke(0.U)
      dut.io.wb_res(0).bits.exception.poke(true.B)
      dut.io.wb_res(0).bits.exceptionVec.poke(11.U)
      dut.clock.step(1)

      dut.io.wb_res(0).valid.poke(false.B)
      dut.io.localRedirect.valid.expect(true.B)
      dut.io.localRedirect.bits.target.expect(0x80000000L.U)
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

      dut.io.fromDispatch(0).valid.poke(true.B)
      dut.io.fromDispatch(0).bits.pc.poke(BigInt("ffffffff80001cb0", 16).U)
      dut.io.fromDispatch(0).bits.inst.poke("h0005b703".U)
      dut.io.fromDispatch(0).bits.ldst.poke(14.U)
      dut.io.fromDispatch(0).bits.pdst.poke(14.U)
      dut.io.fromDispatch(0).bits.old_pdst.poke(0.U)
      dut.clock.step(1)

      dut.io.fromDispatch(0).valid.poke(false.B)
      dut.io.wb_res(0).valid.poke(true.B)
      dut.io.wb_res(0).bits.robPtr.flag.poke(false.B)
      dut.io.wb_res(0).bits.robPtr.value.poke(0.U)
      dut.io.wb_res(0).bits.exception.poke(true.B)
      dut.io.wb_res(0).bits.exceptionVec.poke(4.U)
      dut.io.wb_res(0).bits.memAddr.poke(badAddress.U)
      dut.clock.step(1)

      dut.io.wb_res(0).valid.poke(false.B)
      dut.io.trap.valid.expect(true.B)
      dut.io.trap.bits.cause.expect(4.U)
      dut.io.trap.bits.trapValue.expect(expectedTrapValue.U)
    }
  }

  it should "take a pending interrupt at the precise ROB head" in {
    test(new Rob()) { dut =>
      initRob(dut)
      dut.clock.step(1)

      dut.io.fromDispatch(0).valid.poke(true.B)
      dut.io.fromDispatch(0).bits.pc.poke(0x2000.U)
      dut.io.fromDispatch(0).bits.inst.poke("h00100093".U)
      dut.io.fromDispatch(0).bits.ldst.poke(1.U)
      dut.io.fromDispatch(0).bits.pdst.poke(1.U)
      dut.io.fromDispatch(0).bits.old_pdst.poke(0.U)
      dut.clock.step(1)

      dut.io.fromDispatch(0).valid.poke(false.B)
      dut.io.wb_res(0).valid.poke(true.B)
      dut.io.wb_res(0).bits.robPtr.flag.poke(false.B)
      dut.io.wb_res(0).bits.robPtr.value.poke(0.U)
      dut.clock.step(1)

      dut.io.wb_res(0).valid.poke(false.B)
      dut.io.interrupt.valid.poke(true.B)
      dut.io.interrupt.bits.cause.poke(7.U)
      dut.io.localRedirect.valid.expect(true.B)
      dut.io.localRedirect.bits.target.expect(0x80000000L.U)
      dut.io.localRedirect.bits.flushItself.expect(true.B)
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

      dut.io.fromDispatch(0).valid.poke(true.B)
      dut.io.fromDispatch(0).bits.pc.poke(0x2000.U)
      dut.io.fromDispatch(0).bits.inst.poke("h30200073".U)
      dut.io.fromDispatch(0).bits.ldst.poke(0.U)
      dut.io.fromDispatch(0).bits.pdst.poke(0.U)
      dut.io.fromDispatch(0).bits.old_pdst.poke(0.U)
      dut.clock.step(1)

      dut.io.fromDispatch(0).valid.poke(false.B)
      dut.io.wb_res(0).valid.poke(true.B)
      dut.io.wb_res(0).bits.robPtr.flag.poke(false.B)
      dut.io.wb_res(0).bits.robPtr.value.poke(0.U)
      dut.clock.step(1)

      dut.io.wb_res(0).valid.poke(false.B)
      dut.io.localRedirect.valid.expect(true.B)
      dut.io.localRedirect.bits.target.expect(0x1000L.U)
      dut.io.localRedirect.bits.flushItself.expect(false.B)
      dut.io.trap.valid.expect(false.B)
      dut.io.trapReturn.expect(true.B)
      dut.io.commit(0).valid.expect(true.B)
      dut.io.commit(0).inst.expect("h30200073".U)
    }
  }

  it should "commit flush_on_commit instructions before redirecting younger state" in {
    test(new Rob()) { dut =>
      initRob(dut)
      dut.clock.step(1)

      dut.io.fromDispatch(0).valid.poke(true.B)
      dut.io.fromDispatch(0).bits.pc.poke(0x4000.U)
      dut.io.fromDispatch(0).bits.inst.poke("h0ff0000f".U)
      dut.io.fromDispatch(0).bits.flush_on_commit.poke(true.B)
      dut.io.fromDispatch(0).bits.ldst.poke(10.U)
      dut.io.fromDispatch(0).bits.pdst.poke(10.U)
      dut.io.fromDispatch(0).bits.old_pdst.poke(5.U)
      dut.clock.step(1)

      dut.io.fromDispatch(0).valid.poke(false.B)
      dut.io.wb_res(0).valid.poke(true.B)
      dut.io.wb_res(0).bits.robPtr.flag.poke(false.B)
      dut.io.wb_res(0).bits.robPtr.value.poke(0.U)
      dut.clock.step(1)

      dut.io.wb_res(0).valid.poke(false.B)
      dut.io.localRedirect.valid.expect(true.B)
      dut.io.localRedirect.bits.target.expect(0x4004L.U)
      dut.io.localRedirect.bits.flushItself.expect(false.B)
      dut.io.trap.valid.expect(false.B)
      dut.io.trapReturn.expect(false.B)
      dut.io.commit(0).valid.expect(true.B)
      dut.io.commit(0).inst.expect("h0ff0000f".U)
    }
  }

  it should "keep normal instructions on the commit path" in {
    test(new Rob()) { dut =>
      initRob(dut)
      dut.clock.step(1)

      dut.io.fromDispatch(0).valid.poke(true.B)
      dut.io.fromDispatch(0).bits.pc.poke(0x3000.U)
      dut.io.fromDispatch(0).bits.inst.poke("h00a50533".U)
      dut.io.fromDispatch(0).bits.ldst.poke(10.U)
      dut.io.fromDispatch(0).bits.pdst.poke(10.U)
      dut.io.fromDispatch(0).bits.old_pdst.poke(5.U)
      dut.clock.step(1)

      dut.io.fromDispatch(0).valid.poke(false.B)
      dut.io.wb_res(0).valid.poke(true.B)
      dut.io.wb_res(0).bits.robPtr.flag.poke(false.B)
      dut.io.wb_res(0).bits.robPtr.value.poke(0.U)
      dut.clock.step(1)

      dut.io.wb_res(0).valid.poke(false.B)
      dut.io.localRedirect.valid.expect(false.B)
      dut.io.commit(0).valid.expect(true.B)
      dut.io.commit(0).inst.expect("h00a50533".U)
    }
  }
}
