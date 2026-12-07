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
    val mem_req = Flipped(Decoupled(new MemoryRequest))
    val write_back = Decoupled(new ExuOutBundle)
    val tlb = new TLBReq
    val dcache = new Bundle {
      val req = Decoupled(new DCacheAtomicReq)
      val resp = Input(Valid(new DCacheAtomicResp(params)))
    }
    val redirect = Flipped(Valid(new RedirectBundle))
    val tlb_wakeup = Input(Valid(new TLBWakeup))
    val mshr_ready = Input(Vec(params.nMSHRs, Bool()))
    val store_drain_empty = Input(Bool())
    val flush_sb_req = Output(Bool())
    val atomic_busy = Output(Bool())
    val atomic_in_flight = Output(Bool())
    val lrsc_hold = Output(Bool())
  })

  val s_idle :: s_wait_drain :: s_tlb_req :: s_tlb_resp :: s_pmp_resp :: s_tlb_miss :: s_dcache_req :: s_dcache_resp :: s_wait_miss :: s_wb :: Nil = Enum(10)
  val state = RegInit(s_idle)

  val req_reg = Reg(new MemoryRequest)
  val paddr_reg = Reg(UInt(pAddrBits.W))
  val wb_reg = Reg(new ExuOutBundle)
  val wait_mshr_valid = RegInit(false.B)
  val wait_mshr_id = Reg(UInt(log2Ceil(params.nMSHRs).W))
  val dcache_issued = RegInit(false.B)

  val req_flush = state =/= s_idle && !dcache_issued && req_reg.uop.rob_ptr.needFlush(io.redirect)
  when (req_flush) {
    state := s_idle
    wait_mshr_valid := false.B
    dcache_issued := false.B
  }

  io.atomic_busy := state =/= s_idle
  io.atomic_in_flight := dcache_issued
  io.lrsc_hold := state =/= s_idle && state =/= s_wb &&
    req_reg.uop.mem_cmd === M_XSC && !dcache_issued

  private def isMisaligned(addr: UInt, size: UInt): Bool = MuxLookup(size, false.B)(Seq(
    0.U -> false.B,
    1.U -> (addr(0) =/= 0.U),
    2.U -> (addr(1, 0) =/= 0.U),
    3.U -> (addr(2, 0) =/= 0.U)
  ))

  private def isStoreLike(cmd: UInt): Bool = cmd === M_XSC || isAMO(cmd)

  private def makeWriteBack(data: UInt, exception: Bool, cause: UInt, is_mmio: Bool): ExuOutBundle = {
    val wb = WireInit(0.U.asTypeOf(new ExuOutBundle))
    wb.uop := req_reg.uop
    wb.pdest := req_reg.uop.pdst
    wb.data := data
    wb.rf_wen := req_reg.uop.dst_rtype =/= RT_X
    wb.rob_ptr := req_reg.uop.rob_ptr
    wb.redirect := 0.U.asTypeOf(wb.redirect)
    wb.exception := exception
    wb.exception_vec := cause
    wb.debug_pc := req_reg.uop.pc
    wb.mem_addr := req_reg.vaddr
    wb.is_mmio := is_mmio
    wb.sfence := 0.U.asTypeOf(wb.sfence)
    wb
  }

  io.mem_req.ready := state === s_idle && !req_flush
  io.tlb.req.valid := state === s_tlb_req && !req_flush
  io.tlb.req.bits.vaddr := Mux(req_reg.paddr_valid, req_reg.paddr, req_reg.vaddr)
  io.tlb.req.bits.cmd := req_reg.uop.mem_cmd
  io.tlb.req.bits.size := req_reg.uop.mem_size
  io.tlb.req.bits.is_paddr := req_reg.paddr_valid

  io.dcache.req.valid := state === s_dcache_req && !req_flush
  io.dcache.req.bits.vaddr := req_reg.vaddr
  io.dcache.req.bits.paddr := paddr_reg
  io.dcache.req.bits.rob_ptr := req_reg.uop.rob_ptr
  io.dcache.req.bits.cmd := req_reg.uop.mem_cmd
  io.dcache.req.bits.size := req_reg.uop.mem_size
  io.dcache.req.bits.data := req_reg.data

  io.write_back.valid := state === s_wb
  io.write_back.bits := wb_reg
  io.flush_sb_req := state =/= s_idle && state =/= s_wb

  val req_vpn = req_reg.vaddr(38, 12)
  val misaligned = isMisaligned(req_reg.vaddr, req_reg.uop.mem_size)
  val misaligned_cause = Mux(req_reg.uop.mem_cmd === M_XLR, Causes.misaligned_load.U, Causes.misaligned_store.U)
  val access_fault_cause = Mux(isStoreLike(req_reg.uop.mem_cmd), Causes.store_access.U, Causes.load_access.U)

  switch (state) {
    is (s_idle) {
      when (io.mem_req.fire) {
        req_reg := io.mem_req.bits
        wait_mshr_valid := false.B
        dcache_issued := false.B
        state := s_wait_drain
      }
    }

    is (s_wait_drain) {
      when (misaligned) {
        wb_reg := makeWriteBack(0.U, true.B, misaligned_cause, false.B)
        state := s_wb
      } .elsewhen (io.store_drain_empty) {
        state := s_tlb_req
      }
    }

    is (s_tlb_req) {
      when (io.tlb.req.fire) {
        state := s_tlb_resp
      }
    }

    is (s_tlb_resp) {
      when (io.tlb.resp.exception) {
        wb_reg := makeWriteBack(0.U, true.B, io.tlb.resp.exc_cause, false.B)
        state := s_wb
      } .elsewhen (io.tlb.resp.miss) {
        state := s_tlb_miss
      } .otherwise {
        paddr_reg := io.tlb.resp.paddr
        state := s_pmp_resp
      }
    }

    // XiangShan's atomic path also consumes the data-side PMP result after
    // translation.  Do not issue an AMO/SC request until this response is
    // valid; atomics cannot speculatively touch DCache and then be killed.
    is (s_pmp_resp) {
      when (io.tlb.resp.pmp_valid) {
        when (io.tlb.resp.pmp_exception || !io.tlb.resp.pmp_cacheable || io.tlb.resp.pmp_mmio) {
          wb_reg := makeWriteBack(0.U, true.B, access_fault_cause, io.tlb.resp.pmp_mmio)
          state := s_wb
        } .otherwise {
          state := s_dcache_req
        }
      }
    }

    is (s_tlb_miss) {
      when (io.tlb_wakeup.valid && io.tlb_wakeup.bits.vpn === req_vpn) {
        state := s_tlb_req
      }
    }

    is (s_dcache_req) {
      when (io.dcache.req.fire) {
        dcache_issued := true.B
        state := s_dcache_resp
      }
    }

    is (s_dcache_resp) {
      when (io.dcache.resp.valid) {
        when (io.dcache.resp.bits.replay) {
          wait_mshr_valid := io.dcache.resp.bits.mshr_id_valid
          wait_mshr_id := io.dcache.resp.bits.mshr_id
          state := Mux(io.dcache.resp.bits.mshr_id_valid, s_wait_miss, s_dcache_req)
        } .otherwise {
          val sc_data = Mux(io.dcache.resp.bits.sc_fail, 1.U, 0.U)
          val wb_data = Mux(req_reg.uop.mem_cmd === M_XSC, sc_data, io.dcache.resp.bits.data)
          wb_reg := makeWriteBack(wb_data, false.B, 0.U, false.B)
          state := s_wb
        }
      }
    }

    is (s_wait_miss) {
      when (wait_mshr_valid && io.mshr_ready(wait_mshr_id)) {
        wait_mshr_valid := false.B
        state := s_dcache_req
      }
    }

    is (s_wb) {
      when (io.write_back.fire) {
        dcache_issued := false.B
        state := s_idle
      }
    }
  }
}
