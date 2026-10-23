package superscalar.lsu

import chisel3._
import chisel3.util._
import freechips.rocketchip.rocket.Causes
import freechips.rocketchip.rocket.constants.MemoryOpConstants
import org.chipsalliance.cde.config.Parameters
import superscalar.RedirectBundle
import superscalar.backend.BackendBundles.ExuOutBundle
import superscalar.backend.exu.MemoryRequest
import superscalar.common._
import superscalar.lsu.dcache.NonBlockingDCacheParams
import superscalar.mmu.{MmuConstants, TLBWakeup}

class AtomicsUnit(params: NonBlockingDCacheParams = NonBlockingDCacheParams())(implicit p: Parameters)
  extends SSModule
  with MemoryOpConstants {
  val io = IO(new Bundle {
    val memReq = Flipped(Decoupled(new MemoryRequest))
    val writeBack = Decoupled(new ExuOutBundle)
    val tlb = new TLBReq
    val dcache = new Bundle {
      val req = Decoupled(new DCacheAtomicReq)
      val resp = Input(Valid(new DCacheAtomicResp(params)))
    }
    val redirect = Flipped(Valid(new RedirectBundle))
    val tlbWakeup = Input(Valid(new TLBWakeup))
    val mshrReady = Input(Vec(params.nMSHRs, Bool()))
    val storeDrainEmpty = Input(Bool())
    val flushSbReq = Output(Bool())
    val atomicBusy = Output(Bool())
    val atomicInFlight = Output(Bool())
    val lrscHold = Output(Bool())
  })

  val sIdle :: sWaitDrain :: sTlbReq :: sTlbResp :: sPmpResp :: sTlbMiss :: sDcacheReq :: sDcacheResp :: sWaitMiss :: sWb :: Nil = Enum(10)
  val state = RegInit(sIdle)

  val reqReg = Reg(new MemoryRequest)
  val paddrReg = Reg(UInt(PAddrBits.W))
  val wbReg = Reg(new ExuOutBundle)
  val waitMshrValid = RegInit(false.B)
  val waitMshrId = Reg(UInt(log2Ceil(params.nMSHRs).W))
  val dcacheIssued = RegInit(false.B)

  val reqFlush = state =/= sIdle && !dcacheIssued && reqReg.uop.rob_ptr.needFlush(io.redirect)
  when (reqFlush) {
    state := sIdle
    waitMshrValid := false.B
    dcacheIssued := false.B
  }

  io.atomicBusy := state =/= sIdle
  io.atomicInFlight := dcacheIssued
  io.lrscHold := state =/= sIdle && state =/= sWb &&
    reqReg.uop.mem_cmd === M_XSC && !dcacheIssued

  private def isMisaligned(addr: UInt, size: UInt): Bool = MuxLookup(size, false.B)(Seq(
    0.U -> false.B,
    1.U -> (addr(0) =/= 0.U),
    2.U -> (addr(1, 0) =/= 0.U),
    3.U -> (addr(2, 0) =/= 0.U)
  ))

  private def isStoreLike(cmd: UInt): Bool = cmd === M_XSC || isAMO(cmd)

  private def makeWriteBack(data: UInt, exception: Bool, cause: UInt, isMmio: Bool): ExuOutBundle = {
    val wb = WireInit(0.U.asTypeOf(new ExuOutBundle))
    wb.uop := reqReg.uop
    wb.pdest := reqReg.uop.pdst
    wb.data := data
    wb.rfWen := reqReg.uop.dst_rtype =/= RT_X
    wb.robPtr := reqReg.uop.rob_ptr
    wb.redirect := 0.U.asTypeOf(wb.redirect)
    wb.exception := exception
    wb.exceptionVec := cause
    wb.debug_pc := reqReg.uop.pc
    wb.memAddr := reqReg.vaddr
    wb.isMMIO := isMmio
    wb.sfence := 0.U.asTypeOf(wb.sfence)
    wb
  }

  io.memReq.ready := state === sIdle && !reqFlush
  io.tlb.req.valid := state === sTlbReq && !reqFlush
  io.tlb.req.bits.vaddr := Mux(reqReg.paddr_valid, reqReg.paddr, reqReg.vaddr)
  io.tlb.req.bits.cmd := reqReg.uop.mem_cmd
  io.tlb.req.bits.size := reqReg.uop.mem_size
  io.tlb.req.bits.is_paddr := reqReg.paddr_valid

  io.dcache.req.valid := state === sDcacheReq && !reqFlush
  io.dcache.req.bits.vaddr := reqReg.vaddr
  io.dcache.req.bits.paddr := paddrReg
  io.dcache.req.bits.robPtr := reqReg.uop.rob_ptr
  io.dcache.req.bits.cmd := reqReg.uop.mem_cmd
  io.dcache.req.bits.size := reqReg.uop.mem_size
  io.dcache.req.bits.data := reqReg.data

  io.writeBack.valid := state === sWb
  io.writeBack.bits := wbReg
  io.flushSbReq := state =/= sIdle && state =/= sWb

  val reqVpn = reqReg.vaddr(38, 12)
  val misaligned = isMisaligned(reqReg.vaddr, reqReg.uop.mem_size)
  val misalignedCause = Mux(reqReg.uop.mem_cmd === M_XLR, Causes.misaligned_load.U, Causes.misaligned_store.U)
  val accessFaultCause = Mux(isStoreLike(reqReg.uop.mem_cmd), Causes.store_access.U, Causes.load_access.U)

  switch (state) {
    is (sIdle) {
      when (io.memReq.fire) {
        reqReg := io.memReq.bits
        waitMshrValid := false.B
        dcacheIssued := false.B
        state := sWaitDrain
      }
    }

    is (sWaitDrain) {
      when (misaligned) {
        wbReg := makeWriteBack(0.U, true.B, misalignedCause, false.B)
        state := sWb
      } .elsewhen (io.storeDrainEmpty) {
        state := sTlbReq
      }
    }

    is (sTlbReq) {
      when (io.tlb.req.fire) {
        state := sTlbResp
      }
    }

    is (sTlbResp) {
      when (io.tlb.resp.exception) {
        wbReg := makeWriteBack(0.U, true.B, io.tlb.resp.exc_cause, false.B)
        state := sWb
      } .elsewhen (io.tlb.resp.miss) {
        state := sTlbMiss
      } .otherwise {
        paddrReg := io.tlb.resp.paddr
        state := sPmpResp
      }
    }

    // XiangShan's atomic path also consumes the data-side PMP result after
    // translation.  Do not issue an AMO/SC request until this response is
    // valid; atomics cannot speculatively touch DCache and then be killed.
    is (sPmpResp) {
      when (io.tlb.resp.pmp_valid) {
        when (io.tlb.resp.pmp_exception || !io.tlb.resp.pmp_cacheable || io.tlb.resp.pmp_mmio) {
          wbReg := makeWriteBack(0.U, true.B, accessFaultCause, io.tlb.resp.pmp_mmio)
          state := sWb
        } .otherwise {
          state := sDcacheReq
        }
      }
    }

    is (sTlbMiss) {
      when (io.tlbWakeup.valid && io.tlbWakeup.bits.vpn === reqVpn) {
        state := sTlbReq
      }
    }

    is (sDcacheReq) {
      when (io.dcache.req.fire) {
        dcacheIssued := true.B
        state := sDcacheResp
      }
    }

    is (sDcacheResp) {
      when (io.dcache.resp.valid) {
        when (io.dcache.resp.bits.replay) {
          waitMshrValid := io.dcache.resp.bits.mshrIdValid
          waitMshrId := io.dcache.resp.bits.mshrId
          state := Mux(io.dcache.resp.bits.mshrIdValid, sWaitMiss, sDcacheReq)
        } .otherwise {
          val scData = Mux(io.dcache.resp.bits.scFail, 1.U, 0.U)
          val wbData = Mux(reqReg.uop.mem_cmd === M_XSC, scData, io.dcache.resp.bits.data)
          wbReg := makeWriteBack(wbData, false.B, 0.U, false.B)
          state := sWb
        }
      }
    }

    is (sWaitMiss) {
      when (waitMshrValid && io.mshrReady(waitMshrId)) {
        waitMshrValid := false.B
        state := sDcacheReq
      }
    }

    is (sWb) {
      when (io.writeBack.fire) {
        dcacheIssued := false.B
        state := sIdle
      }
    }
  }
}
