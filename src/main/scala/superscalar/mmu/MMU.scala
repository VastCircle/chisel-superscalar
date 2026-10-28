package superscalar.mmu

import chisel3._
import chisel3.util._
import freechips.rocketchip.tilelink._
import org.chipsalliance.cde.config.Parameters
import bus.tilelink._
import superscalar.common._
import superscalar.lsu.TLBReq

class MMUIO(numLsuPorts: Int)(implicit p: Parameters) extends SSBundle {
  val itlb = Flipped(new ITLBReq)
  val dtlb = Vec(numLsuPorts, Flipped(new TLBReq))
  val csr = Input(new MmuCsrContext)
  val sfence = Input(Valid(new SfenceReq))
  val ptwMem = new TLBundle(SSTileLink.ptwBundleParams(1))
  val wakeup = Output(Valid(new TLBWakeup))
}

class MMU(
  numLsuPorts: Int,
  nITLBEntries: Int = 8,
  nDTLBEntries: Int = 16
)(implicit p: Parameters) extends SSModule
  with freechips.rocketchip.rocket.constants.MemoryOpConstants {
  val io = IO(new MMUIO(numLsuPorts))
  private val pendingMissQueueSize = 16
  require(isPow2(pendingMissQueueSize), "pendingMissQueueSize must be power-of-two")

  // Keep ITLB translation and fetch permission in the same response cycle;
  // ICache S1 consumes both as one request. Data-side PMP remains retimed
  // behind DTLB translation and is consumed by LSU S2.
  private val itlb = Module(new TLB(nITLBEntries, 1, delayPmp = false))
  private val dtlb = Module(new TLB(nDTLBEntries, numLsuPorts, delayPmp = true))
  private val ptw = Module(new PTW)
  private val ptwMemBridge = Module(new PTWMemBridge)

  private def cmdToAccess(cmd: UInt): UInt = {
    val isStoreLike = cmd === M_XWR || cmd === M_XSC || isAMO(cmd)
    Mux(isStoreLike, MmuAccessType.store, MmuAccessType.load)
  }

  itlb.io.csr := io.csr
  dtlb.io.csr := io.csr
  itlb.io.sfence := io.sfence
  dtlb.io.sfence := io.sfence

  itlb.io.lookup(0).valid := io.itlb.req.valid
  itlb.io.lookup(0).bits.vaddr := io.itlb.req.bits.vaddr
  itlb.io.lookup(0).bits.asid := io.csr.satp(59, 44)
  itlb.io.lookup(0).bits.cmd := 0.U
  itlb.io.lookup(0).bits.size := log2Ceil(ssParams.fetchBytes).U
  itlb.io.lookup(0).bits.access := MmuAccessType.fetch
  itlb.io.lookup(0).bits.isPaddr := false.B
  io.itlb.req.ready := itlb.io.lookup(0).ready
  io.itlb.resp.paddr := itlb.io.resp(0).paddr
  io.itlb.resp.miss := itlb.io.resp(0).miss
  io.itlb.resp.exception := itlb.io.resp(0).exception
  io.itlb.resp.excCause := itlb.io.resp(0).excCause
  io.itlb.resp.cacheable := itlb.io.resp(0).cacheable
  io.itlb.resp.mmio := itlb.io.resp(0).mmio
  io.itlb.resp.pmpValid := itlb.io.resp(0).pmpValid
  io.itlb.resp.pmpException := itlb.io.resp(0).pmpException

  for (i <- 0 until numLsuPorts) {
    dtlb.io.lookup(i).valid := io.dtlb(i).req.valid
    dtlb.io.lookup(i).bits.vaddr := io.dtlb(i).req.bits.vaddr
    dtlb.io.lookup(i).bits.asid := io.csr.satp(59, 44)
    dtlb.io.lookup(i).bits.cmd := io.dtlb(i).req.bits.cmd
    dtlb.io.lookup(i).bits.size := io.dtlb(i).req.bits.size
    dtlb.io.lookup(i).bits.access := cmdToAccess(io.dtlb(i).req.bits.cmd)
    dtlb.io.lookup(i).bits.isPaddr := io.dtlb(i).req.bits.is_paddr
    io.dtlb(i).req.ready := dtlb.io.lookup(i).ready

    io.dtlb(i).resp.paddr := dtlb.io.resp(i).paddr
    io.dtlb(i).resp.miss := dtlb.io.resp(i).miss
    io.dtlb(i).resp.exception := dtlb.io.resp(i).exception
    io.dtlb(i).resp.exc_cause := dtlb.io.resp(i).excCause
    io.dtlb(i).resp.cacheable := dtlb.io.resp(i).cacheable
    io.dtlb(i).resp.mmio := dtlb.io.resp(i).mmio
    io.dtlb(i).resp.pmp_valid := dtlb.io.resp(i).pmpValid
    io.dtlb(i).resp.pmp_exception := dtlb.io.resp(i).pmpException
    io.dtlb(i).resp.pmp_cacheable := dtlb.io.resp(i).pmpCacheable
    io.dtlb(i).resp.pmp_mmio := dtlb.io.resp(i).pmpMmio
  }

  private val pendingMissPtrWidth = log2Ceil(pendingMissQueueSize)
  val pendingMisses = RegInit(VecInit(Seq.fill(pendingMissQueueSize)(0.U.asTypeOf(Valid(new PTWReq)))))
  val pendingDeqPtr = RegInit(0.U(pendingMissPtrWidth.W))
  val pendingEnqPtr = RegInit(0.U(pendingMissPtrWidth.W))
  val pendingCount = RegInit(0.U(log2Ceil(pendingMissQueueSize + 1).W))

  private def sameMiss(a: PTWReq, b: PTWReq): Bool = {
    (a.targetIsInst === b.targetIsInst) &&
      (a.access === b.access) &&
      (a.vaddr(38, 12) === b.vaddr(38, 12))
  }

  private def wrapPtr(ptr: UInt, inc: UInt): UInt = {
    (ptr + inc)(pendingMissPtrWidth - 1, 0)
  }

  val missCandidates = Wire(Vec(numLsuPorts + 1, Valid(new PTWReq)))
  missCandidates.foreach(_ := 0.U.asTypeOf(Valid(new PTWReq)))
  missCandidates(0).valid := itlb.io.missReq(0).valid
  missCandidates(0).bits.vaddr := itlb.io.missReq(0).bits.vaddr
  missCandidates(0).bits.access := itlb.io.missReq(0).bits.access
  missCandidates(0).bits.targetIsInst := true.B

  for (i <- 0 until numLsuPorts) {
    missCandidates(i + 1).valid := dtlb.io.missReq(i).valid
    missCandidates(i + 1).bits.vaddr := dtlb.io.missReq(i).bits.vaddr
    missCandidates(i + 1).bits.access := dtlb.io.missReq(i).bits.access
    missCandidates(i + 1).bits.targetIsInst := false.B
  }

  val pendingHead = pendingMisses(pendingDeqPtr)
  ptw.io.req.valid := pendingCount =/= 0.U
  ptw.io.req.bits := pendingHead.bits
  val deqFire = ptw.io.req.fire

  val enqueueMiss = Wire(Vec(numLsuPorts + 1, Bool()))
  enqueueMiss.foreach(_ := false.B)
  for (i <- 0 until numLsuPorts + 1) {
    val candidate = missCandidates(i)
    val duplicatePending = pendingMisses.map { entry =>
      entry.valid && candidate.valid && sameMiss(entry.bits, candidate.bits)
    }.reduce(_ || _)
    val duplicateSameCycle = (0 until i).map { j =>
      enqueueMiss(j) && candidate.valid && sameMiss(missCandidates(j).bits, candidate.bits)
    }.foldLeft(false.B)(_ || _)
    enqueueMiss(i) := candidate.valid && !duplicatePending && !duplicateSameCycle
  }

  val enqueueCount = PopCount(enqueueMiss)

  when (io.sfence.valid) {
    pendingMisses.foreach(_ := 0.U.asTypeOf(Valid(new PTWReq)))
    pendingDeqPtr := 0.U
    pendingEnqPtr := 0.U
    pendingCount := 0.U
  } .otherwise {
    val freeSlots = pendingMissQueueSize.U - pendingCount + deqFire.asUInt
    assert(enqueueCount <= freeSlots, "PTW pending miss queue overflow")

    when (deqFire) {
      pendingMisses(pendingDeqPtr).valid := false.B
      pendingDeqPtr := wrapPtr(pendingDeqPtr, 1.U)
    }

    for (i <- 0 until numLsuPorts + 1) {
      when (enqueueMiss(i)) {
        val enqOffset = PopCount(enqueueMiss.take(i))
        val enqIdx = wrapPtr(pendingEnqPtr, enqOffset)
        pendingMisses(enqIdx).valid := true.B
        pendingMisses(enqIdx).bits := missCandidates(i).bits
      }
    }

    when (enqueueCount =/= 0.U) {
      pendingEnqPtr := wrapPtr(pendingEnqPtr, enqueueCount)
    }

    pendingCount := pendingCount + enqueueCount - deqFire.asUInt
  }

  ptw.io.csr := io.csr
  ptw.io.flush := io.sfence.valid
  ptwMemBridge.io.req <> ptw.io.mem.req
  ptw.io.mem.resp := ptwMemBridge.io.resp
  ptw.io.mem.replay := ptwMemBridge.io.replay
  ptwMemBridge.io.mem <> io.ptwMem

  itlb.io.refill.valid := ptw.io.resp.valid && ptw.io.resp.bits.targetIsInst
  itlb.io.refill.bits := ptw.io.resp.bits.refill
  dtlb.io.refill.valid := ptw.io.resp.valid && !ptw.io.resp.bits.targetIsInst
  dtlb.io.refill.bits := ptw.io.resp.bits.refill

  io.wakeup.valid := ptw.io.resp.valid && !ptw.io.resp.bits.targetIsInst
  io.wakeup.bits.vpn := ptw.io.resp.bits.refill.vpn
}

object MMU {
  def apply(numLsuPorts: Int)(implicit p: Parameters): MMU = Module(new MMU(numLsuPorts))
}
