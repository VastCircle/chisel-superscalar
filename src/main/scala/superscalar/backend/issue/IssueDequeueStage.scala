package superscalar.backend.issue

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.RedirectBundle
import superscalar.common._

/** Registered issue boundary with one extra slot for downstream backpressure.
  * Input ready depends only on registered occupancy, never on downstream
  * ready or the current redirect. Both resident uops are independently killed:
  * issue order need not be ROB age order, even within one execution port.
  */
class IssueDequeueStage(implicit p: Parameters) extends SSModule {
  val io = IO(new Bundle {
    val in = Flipped(Decoupled(new MicroOp))
    val out = Decoupled(new MicroOp)
    val redirect = Flipped(Valid(new RedirectBundle))
  })

  val headValid = RegInit(false.B)
  val tailValid = RegInit(false.B)
  val head = Reg(new MicroOp)
  val tail = Reg(new MicroOp)

  val headKilled = head.rob_ptr.needFlush(io.redirect)
  val tailKilled = tail.rob_ptr.needFlush(io.redirect)
  val inputKilled = io.in.bits.rob_ptr.needFlush(io.redirect)

  io.in.ready := !tailValid
  io.out.valid := headValid && !headKilled
  io.out.bits := head

  val keepHead = headValid && !headKilled && !io.out.fire
  val keepTail = tailValid && !tailKilled
  val accept = io.in.fire && !inputKilled

  // Compact survivors, then append the newly accepted uop. When both slots
  // were full, input ready stays low for this cycle even if one is consumed.
  // The spare slot otherwise sustains one enqueue/dequeue per cycle.
  when (!keepHead) {
    when (keepTail) {
      head := tail
    }.elsewhen (accept) {
      head := io.in.bits
    }
  }
  when (keepHead && accept) {
    tail := io.in.bits
  }
  headValid := keepHead || keepTail || accept
  tailValid := keepHead && (keepTail || accept)

  assert(!tailValid || headValid, "Issue dequeue slots must remain compact")
  assert(!(keepTail && accept), "Issue dequeue stage overflow")
}
