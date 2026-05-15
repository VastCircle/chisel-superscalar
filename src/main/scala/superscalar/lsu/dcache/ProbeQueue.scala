package superscalar.lsu.dcache

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.lsu._

class ProbeQueue(params: NonBlockingDCacheParams)(implicit p: Parameters) extends SSModule {
  private val ptrWidth = log2Ceil(params.nProbeQEntries)

  val io = IO(new Bundle {
    val mem_probe = Flipped(Decoupled(new Bundle {
      val address = UInt(PAddrBits.W)
      val source = UInt(ssParams.idBits.W)
      val size = UInt(3.W)
      val param = UInt(3.W)
    }))

    val pipe_req = Decoupled(new Bundle {
      val address = UInt(PAddrBits.W)
      val source = UInt(ssParams.idBits.W)
      val size = UInt(3.W)
      val param = UInt(3.W)
    })

    val pipe_resp = Flipped(Valid(new Bundle {
      val success = Bool()
    }))

    val flush = Input(Bool())
  })

  val entries = Reg(Vec(params.nProbeQEntries, io.mem_probe.bits.cloneType))
  val head = RegInit(0.U(ptrWidth.W))
  val tail = RegInit(0.U(ptrWidth.W))
  val count = RegInit(0.U(log2Ceil(params.nProbeQEntries + 1).W))
  val probeInFlight = RegInit(false.B)

  val canEnqueue = count =/= params.nProbeQEntries.U
  val hasQueuedProbe = count =/= 0.U

  io.mem_probe.ready := canEnqueue
  when (io.mem_probe.fire) {
    entries(tail) := io.mem_probe.bits
    tail := Mux(tail === (params.nProbeQEntries - 1).U, 0.U, tail + 1.U)
    count := count + 1.U
  }

  io.pipe_req.valid := hasQueuedProbe && !probeInFlight
  io.pipe_req.bits := entries(head)

  when (io.pipe_req.fire) {
    probeInFlight := true.B
  }

  when (io.pipe_resp.valid) {
    when (probeInFlight) {
      probeInFlight := false.B
      when (hasQueuedProbe) {
        head := Mux(head === (params.nProbeQEntries - 1).U, 0.U, head + 1.U)
        count := count - 1.U
      }
    }
  }

  when (io.flush) {
    head := 0.U
    tail := 0.U
    count := 0.U
    probeInFlight := false.B
  }
}

object ProbeQueue {
  def apply(params: NonBlockingDCacheParams)(implicit p: Parameters): ProbeQueue = {
    Module(new ProbeQueue(params))
  }
}
