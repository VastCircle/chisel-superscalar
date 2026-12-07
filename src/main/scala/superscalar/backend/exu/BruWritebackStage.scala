package superscalar.backend.exu

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.{BranchPredictionPerfEvents, RedirectBundle}
import superscalar.backend.BackendBundles.ExuOutBundle
import superscalar.common._

/** Keep branch completion and recovery on the same registered boundary. */
class BruWritebackStage(implicit p: Parameters) extends SSModule {
  val io = IO(new Bundle {
    val in = Flipped(Valid(new ExuOutBundle))
    val perf_in = Input(new BranchPredictionPerfEvents)
    val redirect = Flipped(Valid(new RedirectBundle))
    val redirect_candidate = Valid(new RedirectBundle)
    val out = Valid(new ExuOutBundle)
    val perf_out = Output(new BranchPredictionPerfEvents)
  })

  // TODO: 如果bru那边有做redirect 的话，这个privious_redirect 就是一个冗余项
  // Also cover results arriving immediately after a one-cycle flush pulse.
  val previous_redirect = RegNext(io.redirect, 0.U.asTypeOf(io.redirect))
  val input_killed = io.in.bits.rob_ptr.needFlush(io.redirect) ||
    io.in.bits.rob_ptr.needFlush(previous_redirect)
  val capture = io.in.valid && !input_killed
  val result_valid = RegNext(capture, false.B)
  val result = RegEnable(io.in.bits, capture)
  val perf = RegEnable(io.perf_in, capture)
  val previously_killed = result.rob_ptr.needFlush(previous_redirect)

  // The candidate must not depend on the current arbitration result: it may
  // itself win that arbitration. Current older redirects only suppress WB.
  io.redirect_candidate.valid := result_valid && !previously_killed && result.redirect.valid
  io.redirect_candidate.bits := result.redirect.bits

  io.out.valid := result_valid && !previously_killed && !result.rob_ptr.needFlush(io.redirect)
  io.out.bits := result
  io.out.bits.redirect.valid := io.redirect_candidate.valid && io.out.valid
  io.perf_out := Mux(io.out.valid, perf, BranchPredictionPerfEvents.zero)
}
