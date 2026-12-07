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
    val forward_valid = RegInit(false.B)
    val backward_ready = RegInit(true.B)
    val skid_valid = RegInit(false.B)

    val input_flush = in.bits.uop.rob_ptr.needFlush(redirect)
    val input_fire = in.fire && !input_flush
    val input_bits = Wire(chiselTypeOf(out.bits))
    input_bits := in.bits
    val forward_bits = RegEnable(input_bits, input_fire)
    val forward_flush = forward_bits.uop.rob_ptr.needFlush(redirect)
    val skid_bits = Reg(chiselTypeOf(out.bits))
    val skid_flush = skid_bits.uop.rob_ptr.needFlush(redirect)

    // Only local registered state reaches the upstream ready path. The
    // existing Forward register can refill as it hands its old request to
    // either the execution unit or the reserve slot.
    in.ready := !forward_valid || backward_ready
    val forward_fire = forward_valid && backward_ready && !forward_flush
    when (input_fire) {
      forward_valid := true.B
    }.elsewhen (forward_flush || forward_fire) {
      forward_valid := false.B
    }

    // Normal traffic bypasses the reserve slot, keeping the existing one
    // cycle latency. A saved request is older in this port's transfer order.
    out.valid := (skid_valid && !skid_flush) || forward_fire
    out.bits := Mux(skid_valid, skid_bits, forward_bits)

    // Delayed backpressure can admit one last request after out.ready falls.
    // Save that request before the Forward register is allowed to refill.
    val capture_skid = forward_fire && !out.ready
    when (capture_skid) {
      skid_bits := forward_bits
      skid_valid := true.B
    }.elsewhen (skid_flush || out.ready) {
      skid_valid := false.B
    }
    backward_ready := out.ready

    assert(!(skid_valid && backward_ready),
      "MEM register-read reserve must drain before the next Forward transfer")
  }
}
