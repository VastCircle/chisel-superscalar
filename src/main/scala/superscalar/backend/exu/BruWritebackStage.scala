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
    val perfIn = Input(new BranchPredictionPerfEvents)
    val redirect = Flipped(Valid(new RedirectBundle))
    val redirectCandidate = Valid(new RedirectBundle)
    val out = Valid(new ExuOutBundle)
    val perfOut = Output(new BranchPredictionPerfEvents)
  })

  // TODO: 如果bru那边有做redirect 的话，这个privious_redirect 就是一个冗余项
  // Also cover results arriving immediately after a one-cycle flush pulse.
  val previousRedirect = RegNext(io.redirect, 0.U.asTypeOf(io.redirect))
  val inputKilled = io.in.bits.robPtr.needFlush(io.redirect) ||
    io.in.bits.robPtr.needFlush(previousRedirect)
  val capture = io.in.valid && !inputKilled
  val resultValid = RegNext(capture, false.B)
  val result = RegEnable(io.in.bits, capture)
  val perf = RegEnable(io.perfIn, capture)
  val previouslyKilled = result.robPtr.needFlush(previousRedirect)

  // The candidate must not depend on the current arbitration result: it may
  // itself win that arbitration. Current older redirects only suppress WB.
  io.redirectCandidate.valid := resultValid && !previouslyKilled && result.redirect.valid
  io.redirectCandidate.bits := result.redirect.bits

  io.out.valid := resultValid && !previouslyKilled && !result.robPtr.needFlush(io.redirect)
  io.out.bits := result
  io.out.bits.redirect.valid := io.redirectCandidate.valid && io.out.valid
  io.perfOut := Mux(io.out.valid, perf, BranchPredictionPerfEvents.zero)
}
