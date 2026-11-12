package superscalar.backend.datapath

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.RedirectBundle
import superscalar.backend.{exu, regfile}

/** Inline Forward + Backward slice for a memory execution port. */
object MemRegisterReadStage {
  def connect(
    in: DecoupledIO[regfile.RegisterReadResp],
    out: DecoupledIO[exu.RegisterReadResp],
    redirect: ValidIO[RedirectBundle]
  )(implicit p: Parameters): Unit = {
    val forwardValid = RegInit(false.B)
    val backwardReady = RegInit(true.B)
    val skidValid = RegInit(false.B)

    val inputFlush = in.bits.uop.rob_ptr.needFlush(redirect)
    val inputFire = in.fire && !inputFlush
    val inputBits = Wire(chiselTypeOf(out.bits))
    inputBits := in.bits
    val forwardBits = RegEnable(inputBits, inputFire)
    val forwardFlush = forwardBits.uop.rob_ptr.needFlush(redirect)
    val skidBits = Reg(chiselTypeOf(out.bits))
    val skidFlush = skidBits.uop.rob_ptr.needFlush(redirect)

    // Only local registered state reaches the upstream ready path. The
    // existing Forward register can refill as it hands its old request to
    // either the execution unit or the reserve slot.
    in.ready := !forwardValid || backwardReady
    val forwardFire = forwardValid && backwardReady && !forwardFlush
    when (inputFire) {
      forwardValid := true.B
    }.elsewhen (forwardFlush || forwardFire) {
      forwardValid := false.B
    }

    // Normal traffic bypasses the reserve slot, keeping the existing one
    // cycle latency. A saved request is older in this port's transfer order.
    out.valid := (skidValid && !skidFlush) || forwardFire
    out.bits := Mux(skidValid, skidBits, forwardBits)

    // Delayed backpressure can admit one last request after out.ready falls.
    // Save that request before the Forward register is allowed to refill.
    val captureSkid = forwardFire && !out.ready
    when (captureSkid) {
      skidBits := forwardBits
      skidValid := true.B
    }.elsewhen (skidFlush || out.ready) {
      skidValid := false.B
    }
    backwardReady := out.ready

    assert(!(skidValid && backwardReady),
      "MEM register-read reserve must drain before the next Forward transfer")
  }
}
