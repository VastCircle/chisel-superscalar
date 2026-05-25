package superscalar.lsu.dcache

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.lsu._

class ProbeQueue(params: NonBlockingDCacheParams)(implicit p: Parameters) extends SSModule {
  private val sInvalid :: sPending :: sWaitResp :: Nil = Enum(3)
  private def getBlockAddr(addr: UInt): UInt = addr(PAddrBits - 1, params.offsetBits)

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
      val id = UInt(log2Ceil(params.nProbeQEntries).W)
    })

    val pipe_resp = Flipped(Valid(new Bundle {
      val success = Bool()
      val id = UInt(log2Ceil(params.nProbeQEntries).W)
    }))

    val flush = Input(Bool())
  })

  val entries = Reg(Vec(params.nProbeQEntries, io.mem_probe.bits.cloneType))
  val states = RegInit(VecInit(Seq.fill(params.nProbeQEntries)(sInvalid)))

  val freeVec = VecInit(states.map(_ === sInvalid))
  val pendingVec = VecInit(states.map(_ === sPending))
  val waitRespVec = VecInit(states.map(_ === sWaitResp))

  val hasFreeEntry = freeVec.asUInt.orR
  val allocIdx = PriorityEncoder(freeVec.asUInt)
  val hasPendingProbe = pendingVec.asUInt.orR
  val issueIdx = PriorityEncoder(pendingVec.asUInt)

  val blockConflict = VecInit((0 until params.nProbeQEntries).map { i =>
    states(i) =/= sInvalid && getBlockAddr(entries(i).address) === getBlockAddr(io.mem_probe.bits.address)
  }).asUInt.orR

  io.mem_probe.ready := hasFreeEntry && !blockConflict
  when (io.mem_probe.fire) {
    entries(allocIdx) := io.mem_probe.bits
    states(allocIdx) := sPending
  }

  io.pipe_req.valid := hasPendingProbe
  io.pipe_req.bits.address := entries(issueIdx).address
  io.pipe_req.bits.source := entries(issueIdx).source
  io.pipe_req.bits.size := entries(issueIdx).size
  io.pipe_req.bits.param := entries(issueIdx).param
  io.pipe_req.bits.id := issueIdx

  when (io.pipe_req.fire) {
    states(issueIdx) := sWaitResp
  }

  when (io.pipe_resp.valid) {
    assert(states(io.pipe_resp.bits.id) === sWaitResp, "ProbeQueue response must match an inflight probe entry")
    states(io.pipe_resp.bits.id) := sInvalid
  }

  when (io.flush) {
    states.foreach(_ := sInvalid)
  }
}

object ProbeQueue {
  def apply(params: NonBlockingDCacheParams)(implicit p: Parameters): ProbeQueue = {
    Module(new ProbeQueue(params))
  }
}
