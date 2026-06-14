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

  private val itlb = Module(new TLB(nITLBEntries, 1))
  private val dtlb = Module(new TLB(nDTLBEntries, numLsuPorts))
  private val ptw = Module(new PTW)
  private val ptwMemBridge = Module(new PTWMemBridge)
  private val missReqArb = Module(new RRArbiter(new PTWReq, numLsuPorts + 1))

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
  itlb.io.lookup(0).bits.access := MmuAccessType.fetch
  itlb.io.lookup(0).bits.isPaddr := false.B
  io.itlb.req.ready := itlb.io.lookup(0).ready
  io.itlb.resp.paddr := itlb.io.resp(0).paddr
  io.itlb.resp.miss := itlb.io.resp(0).miss
  io.itlb.resp.exception := itlb.io.resp(0).exception
  io.itlb.resp.excCause := itlb.io.resp(0).excCause
  io.itlb.resp.cacheable := itlb.io.resp(0).cacheable
  io.itlb.resp.mmio := itlb.io.resp(0).mmio

  for (i <- 0 until numLsuPorts) {
    dtlb.io.lookup(i).valid := io.dtlb(i).req.valid
    dtlb.io.lookup(i).bits.vaddr := io.dtlb(i).req.bits.vaddr
    dtlb.io.lookup(i).bits.asid := io.csr.satp(59, 44)
    dtlb.io.lookup(i).bits.cmd := io.dtlb(i).req.bits.cmd
    dtlb.io.lookup(i).bits.access := cmdToAccess(io.dtlb(i).req.bits.cmd)
    dtlb.io.lookup(i).bits.isPaddr := io.dtlb(i).req.bits.is_paddr
    io.dtlb(i).req.ready := dtlb.io.lookup(i).ready

    io.dtlb(i).resp.paddr := dtlb.io.resp(i).paddr
    io.dtlb(i).resp.miss := dtlb.io.resp(i).miss
    io.dtlb(i).resp.exception := dtlb.io.resp(i).exception
    io.dtlb(i).resp.exc_cause := dtlb.io.resp(i).excCause
    io.dtlb(i).resp.cacheable := dtlb.io.resp(i).cacheable
    io.dtlb(i).resp.mmio := dtlb.io.resp(i).mmio
  }

  val pendingItlbMiss = RegInit(false.B)
  val pendingItlbReq = Reg(new TLBMissReq)
  val pendingDtlbMiss = RegInit(VecInit(Seq.fill(numLsuPorts)(false.B)))
  val pendingDtlbReq = Reg(Vec(numLsuPorts, new TLBMissReq))

  when (io.sfence.valid) {
    pendingItlbMiss := false.B
    pendingDtlbMiss.foreach(_ := false.B)
  } .otherwise {
    when (itlb.io.missReq(0).valid && !pendingItlbMiss) {
      pendingItlbMiss := true.B
      pendingItlbReq := itlb.io.missReq(0).bits
    }
    for (i <- 0 until numLsuPorts) {
      when (dtlb.io.missReq(i).valid && !pendingDtlbMiss(i)) {
        pendingDtlbMiss(i) := true.B
        pendingDtlbReq(i) := dtlb.io.missReq(i).bits
      }
    }
    when (missReqArb.io.in(0).fire) {
      pendingItlbMiss := false.B
    }
    for (i <- 0 until numLsuPorts) {
      when (missReqArb.io.in(i + 1).fire) {
        pendingDtlbMiss(i) := false.B
      }
    }
  }

  missReqArb.io.in(0).valid := pendingItlbMiss
  missReqArb.io.in(0).bits.vaddr := pendingItlbReq.vaddr
  missReqArb.io.in(0).bits.access := pendingItlbReq.access
  missReqArb.io.in(0).bits.targetIsInst := true.B

  for (i <- 0 until numLsuPorts) {
    missReqArb.io.in(i + 1).valid := pendingDtlbMiss(i)
    missReqArb.io.in(i + 1).bits.vaddr := pendingDtlbReq(i).vaddr
    missReqArb.io.in(i + 1).bits.access := pendingDtlbReq(i).access
    missReqArb.io.in(i + 1).bits.targetIsInst := false.B
  }

  ptw.io.req.valid := missReqArb.io.out.valid
  ptw.io.req.bits := missReqArb.io.out.bits
  missReqArb.io.out.ready := ptw.io.req.ready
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
