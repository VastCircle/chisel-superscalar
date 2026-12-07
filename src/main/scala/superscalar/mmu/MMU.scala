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
  val ptw_mem = new TLBundle(SSTileLink.ptwBundleParams(1))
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
  private val ptw_mem_bridge = Module(new PTWMemBridge)

  private def cmdToAccess(cmd: UInt): UInt = {
    val is_store_like = cmd === M_XWR || cmd === M_XSC || isAMO(cmd)
    Mux(is_store_like, MmuAccessType.store, MmuAccessType.load)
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
  itlb.io.lookup(0).bits.is_paddr := false.B
  io.itlb.req.ready := itlb.io.lookup(0).ready
  io.itlb.resp.paddr := itlb.io.resp(0).paddr
  io.itlb.resp.miss := itlb.io.resp(0).miss
  io.itlb.resp.exception := itlb.io.resp(0).exception
  io.itlb.resp.exc_cause := itlb.io.resp(0).exc_cause
  io.itlb.resp.cacheable := itlb.io.resp(0).cacheable
  io.itlb.resp.mmio := itlb.io.resp(0).mmio
  io.itlb.resp.pmp_valid := itlb.io.resp(0).pmp_valid
  io.itlb.resp.pmp_exception := itlb.io.resp(0).pmp_exception

  for (i <- 0 until numLsuPorts) {
    dtlb.io.lookup(i).valid := io.dtlb(i).req.valid
    dtlb.io.lookup(i).bits.vaddr := io.dtlb(i).req.bits.vaddr
    dtlb.io.lookup(i).bits.asid := io.csr.satp(59, 44)
    dtlb.io.lookup(i).bits.cmd := io.dtlb(i).req.bits.cmd
    dtlb.io.lookup(i).bits.size := io.dtlb(i).req.bits.size
    dtlb.io.lookup(i).bits.access := cmdToAccess(io.dtlb(i).req.bits.cmd)
    dtlb.io.lookup(i).bits.is_paddr := io.dtlb(i).req.bits.is_paddr
    io.dtlb(i).req.ready := dtlb.io.lookup(i).ready

    io.dtlb(i).resp.paddr := dtlb.io.resp(i).paddr
    io.dtlb(i).resp.miss := dtlb.io.resp(i).miss
    io.dtlb(i).resp.exception := dtlb.io.resp(i).exception
    io.dtlb(i).resp.exc_cause := dtlb.io.resp(i).exc_cause
    io.dtlb(i).resp.cacheable := dtlb.io.resp(i).cacheable
    io.dtlb(i).resp.mmio := dtlb.io.resp(i).mmio
    io.dtlb(i).resp.pmp_valid := dtlb.io.resp(i).pmp_valid
    io.dtlb(i).resp.pmp_exception := dtlb.io.resp(i).pmp_exception
    io.dtlb(i).resp.pmp_cacheable := dtlb.io.resp(i).pmp_cacheable
    io.dtlb(i).resp.pmp_mmio := dtlb.io.resp(i).pmp_mmio
  }

  private val pendingMissPtrWidth = log2Ceil(pendingMissQueueSize)
  val pending_misses = RegInit(VecInit(Seq.fill(pendingMissQueueSize)(0.U.asTypeOf(Valid(new PTWReq)))))
  val pending_deq_ptr = RegInit(0.U(pendingMissPtrWidth.W))
  val pending_enq_ptr = RegInit(0.U(pendingMissPtrWidth.W))
  val pending_count = RegInit(0.U(log2Ceil(pendingMissQueueSize + 1).W))

  private def sameMiss(a: PTWReq, b: PTWReq): Bool = {
    (a.target_is_inst === b.target_is_inst) &&
      (a.access === b.access) &&
      (a.vaddr(38, 12) === b.vaddr(38, 12))
  }

  private def wrapPtr(ptr: UInt, inc: UInt): UInt = {
    (ptr + inc)(pendingMissPtrWidth - 1, 0)
  }

  val miss_candidates = Wire(Vec(numLsuPorts + 1, Valid(new PTWReq)))
  miss_candidates.foreach(_ := 0.U.asTypeOf(Valid(new PTWReq)))
  miss_candidates(0).valid := itlb.io.miss_req(0).valid
  miss_candidates(0).bits.vaddr := itlb.io.miss_req(0).bits.vaddr
  miss_candidates(0).bits.access := itlb.io.miss_req(0).bits.access
  miss_candidates(0).bits.target_is_inst := true.B

  for (i <- 0 until numLsuPorts) {
    miss_candidates(i + 1).valid := dtlb.io.miss_req(i).valid
    miss_candidates(i + 1).bits.vaddr := dtlb.io.miss_req(i).bits.vaddr
    miss_candidates(i + 1).bits.access := dtlb.io.miss_req(i).bits.access
    miss_candidates(i + 1).bits.target_is_inst := false.B
  }

  val pending_head = pending_misses(pending_deq_ptr)
  ptw.io.req.valid := pending_count =/= 0.U
  ptw.io.req.bits := pending_head.bits
  val deq_fire = ptw.io.req.fire

  val enqueue_miss = Wire(Vec(numLsuPorts + 1, Bool()))
  enqueue_miss.foreach(_ := false.B)
  for (i <- 0 until numLsuPorts + 1) {
    val candidate = miss_candidates(i)
    val duplicate_pending = pending_misses.map { entry =>
      entry.valid && candidate.valid && sameMiss(entry.bits, candidate.bits)
    }.reduce(_ || _)
    val duplicate_same_cycle = (0 until i).map { j =>
      enqueue_miss(j) && candidate.valid && sameMiss(miss_candidates(j).bits, candidate.bits)
    }.foldLeft(false.B)(_ || _)
    enqueue_miss(i) := candidate.valid && !duplicate_pending && !duplicate_same_cycle
  }

  val enqueue_count = PopCount(enqueue_miss)

  when (io.sfence.valid) {
    pending_misses.foreach(_ := 0.U.asTypeOf(Valid(new PTWReq)))
    pending_deq_ptr := 0.U
    pending_enq_ptr := 0.U
    pending_count := 0.U
  } .otherwise {
    val free_slots = pendingMissQueueSize.U - pending_count + deq_fire.asUInt
    assert(enqueue_count <= free_slots, "PTW pending miss queue overflow")

    when (deq_fire) {
      pending_misses(pending_deq_ptr).valid := false.B
      pending_deq_ptr := wrapPtr(pending_deq_ptr, 1.U)
    }

    for (i <- 0 until numLsuPorts + 1) {
      when (enqueue_miss(i)) {
        val enq_offset = PopCount(enqueue_miss.take(i))
        val enq_idx = wrapPtr(pending_enq_ptr, enq_offset)
        pending_misses(enq_idx).valid := true.B
        pending_misses(enq_idx).bits := miss_candidates(i).bits
      }
    }

    when (enqueue_count =/= 0.U) {
      pending_enq_ptr := wrapPtr(pending_enq_ptr, enqueue_count)
    }

    pending_count := pending_count + enqueue_count - deq_fire.asUInt
  }

  ptw.io.csr := io.csr
  ptw.io.flush := io.sfence.valid
  ptw_mem_bridge.io.req <> ptw.io.mem.req
  ptw.io.mem.resp := ptw_mem_bridge.io.resp
  ptw.io.mem.replay := ptw_mem_bridge.io.replay
  ptw_mem_bridge.io.mem <> io.ptw_mem

  itlb.io.refill.valid := ptw.io.resp.valid && ptw.io.resp.bits.target_is_inst
  itlb.io.refill.bits := ptw.io.resp.bits.refill
  dtlb.io.refill.valid := ptw.io.resp.valid && !ptw.io.resp.bits.target_is_inst
  dtlb.io.refill.bits := ptw.io.resp.bits.refill

  io.wakeup.valid := ptw.io.resp.valid && !ptw.io.resp.bits.target_is_inst
  io.wakeup.bits.vpn := ptw.io.resp.bits.refill.vpn
}

object MMU {
  def apply(numLsuPorts: Int)(implicit p: Parameters): MMU = Module(new MMU(numLsuPorts))
}
