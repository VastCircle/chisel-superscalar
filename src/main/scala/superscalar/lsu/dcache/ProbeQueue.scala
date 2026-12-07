package superscalar.lsu.dcache

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.lsu._

class ProbeQueue(params: NonBlockingDCacheParams)(implicit p: Parameters) extends SSModule {
  private val s_invalid :: s_pending :: s_wait_resp :: Nil = Enum(3)
  private def getBlockAddr(addr: UInt): UInt = addr(pAddrBits - 1, params.offsetBits)

  val io = IO(new Bundle {
    val mem_probe = Flipped(Decoupled(new Bundle {
      val address = UInt(pAddrBits.W)
      val source = UInt(ssParams.idBits.W)
      val size = UInt(3.W)
      val param = UInt(3.W)
    }))

    val pipe_req = Decoupled(new Bundle {
      val address = UInt(pAddrBits.W)
      val source = UInt(ssParams.idBits.W)
      val size = UInt(3.W)
      val param = UInt(3.W)
      val id = UInt(log2Ceil(params.nProbeQEntries).W)
    })

    val pipe_resp = Flipped(Valid(new Bundle {
      val success = Bool()
      val id = UInt(log2Ceil(params.nProbeQEntries).W)
    }))

    val flush = Input(Bool())
  })

  val entries = Reg(Vec(params.nProbeQEntries, io.mem_probe.bits.cloneType))
  val states = RegInit(VecInit(Seq.fill(params.nProbeQEntries)(s_invalid)))

  val free_vec = VecInit(states.map(_ === s_invalid))
  val pending_vec = VecInit(states.map(_ === s_pending))
  val wait_resp_vec = VecInit(states.map(_ === s_wait_resp))

  val has_free_entry = free_vec.asUInt.orR
  val alloc_idx = PriorityEncoder(free_vec.asUInt)
  val has_pending_probe = pending_vec.asUInt.orR
  val issue_idx = PriorityEncoder(pending_vec.asUInt)

  val block_conflict = VecInit((0 until params.nProbeQEntries).map { i =>
    states(i) =/= s_invalid && getBlockAddr(entries(i).address) === getBlockAddr(io.mem_probe.bits.address)
  }).asUInt.orR

  io.mem_probe.ready := has_free_entry && !block_conflict
  when (io.mem_probe.fire) {
    entries(alloc_idx) := io.mem_probe.bits
    states(alloc_idx) := s_pending
  }

  io.pipe_req.valid := has_pending_probe
  io.pipe_req.bits.address := entries(issue_idx).address
  io.pipe_req.bits.source := entries(issue_idx).source
  io.pipe_req.bits.size := entries(issue_idx).size
  io.pipe_req.bits.param := entries(issue_idx).param
  io.pipe_req.bits.id := issue_idx

  when (io.pipe_req.fire) {
    states(issue_idx) := s_wait_resp
  }

  when (io.pipe_resp.valid) {
    assert(states(io.pipe_resp.bits.id) === s_wait_resp, "ProbeQueue response must match an inflight probe entry")
    states(io.pipe_resp.bits.id) := s_invalid
  }

  when (io.flush) {
    states.foreach(_ := s_invalid)
  }
}

object ProbeQueue {
  def apply(params: NonBlockingDCacheParams)(implicit p: Parameters): ProbeQueue = {
    Module(new ProbeQueue(params))
  }
}
