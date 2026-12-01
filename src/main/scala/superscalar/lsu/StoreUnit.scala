package superscalar.lsu

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.backend.BackendParams
import superscalar.backend.exu.{MemoryRequest}
import superscalar.backend.BackendBundles.ExuOutBundle
import superscalar._
import superscalar.backend.rob._
import utility.DataHoldBypass

/**
 * StoreUnit - Store 指令执行单元（握手型流水线）
 * 
 * StoreUnit 是一个 4 级流水线，负责执行 Store 指令的地址计算：
 * - s0：接收访存请求，访问 TLB
 * - s1：接收 TLB 响应，进行 RAW 违例检查
 * - s2：更新 StoreQueue
 * - s3：写回（表示地址计算完成）
 * 
 * 握手信号：每个流水级都有 valid/ready/fire 信号
 * - s0_fire: memReq.fire
 * - s1_fire: s1_valid && s1_ready
 * - s2_fire: s2_valid && s2_ready
 * - s3_fire: writeBack.fire
 * 
 */
class StoreUnit(implicit p: Parameters) extends SSModule {
  val io = IO(new Bundle {
    // 输入：来自 AguExu 的访存请求（握手型）
    val memReq = Flipped(Decoupled(new MemoryRequest))
    val replay = Flipped(Decoupled(new MemoryRequest))
    
    // 输出：写回请求（握手型）
    val writeBack = Decoupled(new ExuOutBundle)
    
    // TLB 接口
    val tlb = new TLBReq
    
    // StoreQueue 接口（握手型）
    val sq = new Bundle {
      val update_addr = Decoupled(new StoreQueueAddrUpdateReq)
      val redirect = Valid(new RedirectBundle)
    }
    
    // LoadQueue 接口（用于 RAW 检查）
    val lq_raw = Flipped(new LoadQueueRAWCheckIO)
    val loadConflict = Output(Valid(new StoreLoadQuery))
    
    // 控制信号
    val redirect = Flipped(Valid(new RedirectBundle))

    // Read-only visibility for the U280 stall-capture ILA.
    val debug = Output(new StoreUnitDebugSignals)

  })
  
  private val backendParams = BackendParams()

  
  // ========== 流水线控制信号（与 LoadUnit 风格一致） ==========
  val s0_valid, s1_valid, s2_valid, s3_valid = WireInit(false.B)
  val s0_ready, s1_ready, s2_ready, s3_ready = WireInit(false.B)
  val s0_fire, s1_fire, s2_fire, s3_fire = WireInit(false.B)
  val s0_flush, s1_flush, s2_flush, s3_flush = WireInit(false.B)
  
  // ========== Stage 0: TLB Access ==========
  s0_valid := io.replay.valid || io.memReq.valid
  val s0_req = Mux(io.replay.valid, io.replay.bits, io.memReq.bits)

  s0_flush := s0_req.uop.rob_ptr.needFlush(io.redirect)
  
  // 地址对齐检查
  val s0_misaligned = MuxLookup(s0_req.uop.mem_size, false.B)(Seq(
    0.U -> false.B,                    // Byte: 总是对齐
    1.U -> (s0_req.vaddr(0) =/= 0.U),   // Half: 检查最低位
    2.U -> (s0_req.vaddr(1, 0) =/= 0.U), // Word: 检查低2位
    3.U -> (s0_req.vaddr(2, 0) =/= 0.U)  // Double: 检查低3位
  ))
  
  // 检查是否跨16B边界（简化实现：假设不支持跨边界访存）
  val s0_cross_16b = (s0_req.vaddr(3, 0) + (1.U << s0_req.uop.mem_size)) > 16.U
  val s0_misalign_exception = s0_misaligned
  
  // ready/fire：s0 是否能推进完全由 s1_ready 与 flush 决定
  s0_ready := s1_ready 
  s0_fire := s0_valid && s1_ready  && !s0_flush

  io.memReq.ready := !io.replay.valid && s0_ready
  io.replay.ready := s0_ready 


  // TLB 请求
  // TLBReq 沿用旧契约：当 is_paddr=1 时，vaddr 字段实际承载物理地址。
  io.tlb.req.valid := s0_fire && !s0_misalign_exception 
  io.tlb.req.bits.vaddr := Mux(s0_req.paddr_valid, s0_req.paddr, s0_req.vaddr)
  io.tlb.req.bits.cmd := s0_req.uop.mem_cmd
  io.tlb.req.bits.size := s0_req.uop.mem_size
  io.tlb.req.bits.is_paddr := s0_req.paddr_valid
  
  // ========== Stage 1: RAW Violation Check ==========

  // s1_valid/ready/fire
  s1_valid := generatePipeControl(s0_fire, s1_fire, s1_flush)
  s1_ready := !s1_valid || s2_ready || s1_flush
  s1_fire := s1_valid && s2_ready && !s1_flush


  val s1_tlb_valid = RegEnable(io.tlb.req.valid, s0_fire)
  val s1_req = RegEnable(s0_req, 0.U.asTypeOf(s0_req), s0_fire)
  val s1_misalign_exception = RegEnable(s0_misalign_exception, false.B, s0_fire)
  
  // 接收 TLB 响应
  val s1_paddr = DataHoldBypass(io.tlb.resp.paddr, RegNext(s0_fire))
  val s1_exc_cause = DataHoldBypass(io.tlb.resp.exc_cause, RegNext(s0_fire))
  val s1_tlb_miss = DataHoldBypass(io.tlb.resp.miss, RegNext(s0_fire))
  val s1_tlb_exception = DataHoldBypass(io.tlb.resp.exception, RegNext(s0_fire))
  val s1_cacheable_from_tlb = DataHoldBypass(
    !io.tlb.resp.miss && !io.tlb.resp.exception && io.tlb.resp.cacheable,
    RegNext(s0_fire)
  )

  val s1_cacheable = Mux(s1_misalign_exception, true.B, s1_cacheable_from_tlb)
  val s1_mmio_from_tlb = DataHoldBypass(io.tlb.resp.mmio, RegNext(s0_fire))
  val s1_mmio = Mux(s1_misalign_exception, false.B, s1_mmio_from_tlb)
  // PMP normally arrives after this store enters S2. Save an early response
  // if S1 stalls until after the single-cycle TLB response pulse.
  val s1_pmp_hold_valid = RegInit(false.B)
  val s1_pmp_hold_exception = RegInit(false.B)
  val s1_pmp_hold_cacheable = RegInit(false.B)
  val s1_pmp_hold_mmio = RegInit(false.B)
  // A response following last cycle's S1 transfer belongs to that older S2
  // request; only an unconsumed response can be saved for the current S1.
  val s1_pmp_for_this_req = io.tlb.resp.pmp_valid && !RegNext(s1_fire, false.B)
  val s1_pmp_available = s1_pmp_hold_valid || s1_pmp_for_this_req
  val s1_pmp_exception = Mux(s1_pmp_hold_valid,
    s1_pmp_hold_exception, io.tlb.resp.pmp_exception)
  val s1_pmp_cacheable = Mux(s1_pmp_hold_valid,
    s1_pmp_hold_cacheable, io.tlb.resp.pmp_cacheable)
  val s1_pmp_mmio = Mux(s1_pmp_hold_valid,
    s1_pmp_hold_mmio, io.tlb.resp.pmp_mmio)

  s1_flush := s1_req.uop.rob_ptr.needFlush(io.redirect)
 
  
  // 合并异常：对齐异常优先于TLB异常
  val s1_has_exception = s1_misalign_exception || s1_tlb_exception
  val s1_exception_cause = Mux(s1_misalign_exception,
    freechips.rocketchip.rocket.Causes.misaligned_store.U,  // 对齐异常
    s1_exc_cause  // TLB异常（页错误或访问违例）
  )

  when (s1_flush || s1_fire) {
    s1_pmp_hold_valid := false.B
  } .elsewhen (s1_valid && s1_pmp_for_this_req && !s1_fire) {
    s1_pmp_hold_valid := true.B
    s1_pmp_hold_exception := io.tlb.resp.pmp_exception
    s1_pmp_hold_cacheable := io.tlb.resp.pmp_cacheable
    s1_pmp_hold_mmio := io.tlb.resp.pmp_mmio
  }

  // ========== Stage 2: Update StoreQueue ==========

  // s2_valid/ready/fire
  s2_valid := generatePipeControl(s1_fire, s2_fire, s2_flush)
  val s2_req = RegEnable(s1_req, 0.U.asTypeOf(new MemoryRequest), s1_fire)
  val s2_paddr = RegEnable(s1_paddr, 0.U(PAddrBits.W), s1_fire)
  val s2_tlb_miss = RegEnable(s1_tlb_miss, false.B, s1_fire)
  val s2_tlb_exception = RegEnable(s1_has_exception, false.B, s1_fire)

  val s2_pmp_early_valid = RegEnable(s1_pmp_available, false.B, s1_fire)
  val s2_pmp_early_exception = RegEnable(s1_pmp_exception, false.B, s1_fire)
  val s2_pmp_early_cacheable = RegEnable(s1_pmp_cacheable, false.B, s1_fire)
  val s2_pmp_early_mmio = RegEnable(s1_pmp_mmio, false.B, s1_fire)
  val s2_pmp_late_valid = DataHoldBypass(io.tlb.resp.pmp_valid, RegNext(s1_fire, false.B))
  val s2_pmp_late_exception = DataHoldBypass(io.tlb.resp.pmp_exception, RegNext(s1_fire, false.B))
  val s2_pmp_late_cacheable = DataHoldBypass(io.tlb.resp.pmp_cacheable, RegNext(s1_fire, false.B))
  val s2_pmp_late_mmio = DataHoldBypass(io.tlb.resp.pmp_mmio, RegNext(s1_fire, false.B))
  val s2_pmp_valid = s2_pmp_early_valid || s2_pmp_late_valid
  val s2_pmp_exception_raw = Mux(s2_pmp_early_valid,
    s2_pmp_early_exception, s2_pmp_late_exception)
  val s2_pmp_cacheable = Mux(s2_pmp_early_valid,
    s2_pmp_early_cacheable, s2_pmp_late_cacheable)
  val s2_pmp_mmio = Mux(s2_pmp_early_valid,
    s2_pmp_early_mmio, s2_pmp_late_mmio)
  // A TLB miss/page fault also has a pmp_valid pulse, but its cacheability
  // fields are not meaningful until translation succeeds.
  val s2_pmp_usable = s2_pmp_valid && !s2_tlb_miss && !s2_tlb_exception
  val s2_pmp_exception = s2_pmp_valid && !s2_tlb_miss && !s2_tlb_exception && s2_pmp_exception_raw
  val s2_has_exception = s2_tlb_exception || s2_pmp_exception
  val s2_exception_cause = Mux(
    s2_pmp_exception,
    freechips.rocketchip.rocket.Causes.store_access.U(ssParams.xlen.W),
    RegEnable(s1_exception_cause, 0.U(ssParams.xlen.W), s1_fire)
  )
  val s2_cacheable = Mux(s2_pmp_usable, s2_pmp_cacheable, RegEnable(s1_cacheable, true.B, s1_fire))
  val s2_mmio = Mux(s2_pmp_usable, s2_pmp_mmio, RegEnable(s1_mmio, false.B, s1_fire))

  s2_flush := s2_req.uop.rob_ptr.needFlush(io.redirect)
  // A TLB miss is not an architectural exception.  Record its virtual
  // address now, with paddr.valid left low, so the PTW wakeup can replay the
  // store after the refill.  Only completed translations participate in
  // conflict/RAW checks below.
  val s2_sq_update_needed = s2_valid && (s2_tlb_miss || s2_pmp_valid) &&
    !s2_has_exception && !s2_flush
  val s2_pmp_pending = s2_valid && !s2_tlb_miss && !s2_tlb_exception && !s2_pmp_valid

  // Exception stores bypass the SQ update port.  Legal stores wait for the
  // SQ address update to be accepted before leaving S2.
  s2_ready := !s2_valid || s2_flush ||
    (s3_ready && !s2_pmp_pending && (!s2_sq_update_needed || io.sq.update_addr.ready))
  s2_fire := s2_valid && !s2_flush && s3_ready &&
    !s2_pmp_pending && (!s2_sq_update_needed || io.sq.update_addr.ready)

  io.sq.update_addr.valid := s2_sq_update_needed
  io.sq.update_addr.bits.sqIdx := s2_req.uop.stq_ptr.value
  io.sq.update_addr.bits.vaddr := s2_req.vaddr
  io.sq.update_addr.bits.paddr.bits := s2_paddr
  io.sq.update_addr.bits.data := s2_req.data
  io.sq.update_addr.bits.mask := GenWriteMask(s2_req.vaddr, s2_req.uop.mem_size)
  io.sq.update_addr.bits.uncache := !s2_cacheable
  io.sq.update_addr.bits.mmio := s2_mmio
  io.sq.update_addr.bits.paddr.valid := !s2_tlb_miss && !s2_has_exception

  // Publish the translated address in the same stage that PMP permits the
  // StoreQueue update.  Keep it asserted through an S2 stall so younger loads
  // cannot pass this store before the SQ address becomes visible.
  io.loadConflict.valid := s2_sq_update_needed && !s2_tlb_miss
  io.loadConflict.bits.sqIdx := s2_req.uop.stq_ptr
  io.loadConflict.bits.paddr := s2_paddr
  io.loadConflict.bits.mask := GenWriteMask(s2_req.vaddr, s2_req.uop.mem_size)

  // RAW 违例检查：查询 LoadQueue 中是否有更年轻的、相同地址的 Load
  // 只在没有异常时进行RAW检查
  io.lq_raw.check.valid := s2_valid && !s2_tlb_miss && !s2_has_exception && !s2_flush
  io.lq_raw.check.bits.sqIdx := s2_req.uop.stq_ptr
  io.lq_raw.check.bits.paddr := s2_paddr
  io.lq_raw.check.bits.mask := GenWriteMask(s2_req.vaddr, s2_req.uop.mem_size)

  // ========== Stage 3: Writeback ==========

  // s3_valid/ready/fire
  s3_ready := io.writeBack.ready || s3_flush
  // 注意：s3_fire 必须是 writeBack.fire，不能只看 s3_valid && ready（否则 raw_violation 时会“假 fire”）
  s3_valid := generatePipeControl(s2_fire, s3_fire, s3_flush)

  val s3_req = RegEnable(s2_req, 0.U.asTypeOf(new MemoryRequest), s2_fire)
  val s3_tlb_miss = RegEnable(s2_tlb_miss, false.B, s2_fire)
  val s3_has_exception = RegEnable(s2_has_exception, false.B, s2_fire)
  val s3_exception_cause = RegEnable(s2_exception_cause, 0.U(ssParams.xlen.W), s2_fire)
  val s3_paddr = RegEnable(s2_paddr, 0.U(PAddrBits.W), s2_fire)
  val s3_mmio = RegEnable(s2_mmio, false.B, s2_fire)


  val s3_raw_violation = RegEnable(io.lq_raw.check.resp.violation,s2_fire)
  val s3_raw_ldIdx = RegEnable(io.lq_raw.check.resp.ldIdx,s2_fire)
  val s3_raw_robPtr = RegEnable(io.lq_raw.check.resp.robPtr,s2_fire)
  val s3_raw_ftqPtr = RegEnable(io.lq_raw.check.resp.ftqPtr,s2_fire)
  val s3_raw_pc = RegEnable(io.lq_raw.check.resp.pc,s2_fire)
  val s3_raw_stIdx = RegEnable(io.lq_raw.check.resp.stIdx,s2_fire)
  
  // 如果发生 RAW 违例，发起重定向
  val s3_raw_load_flush = s3_raw_robPtr.needFlush(io.redirect)

  io.sq.redirect <> DontCare
  io.sq.redirect.valid := s3_valid && s3_raw_violation && !s3_flush && !s3_raw_load_flush
  io.sq.redirect.bits.ftqPtr := s3_raw_ftqPtr
  io.sq.redirect.bits.ldqPtr := s3_raw_ldIdx
  io.sq.redirect.bits.robPtr := s3_raw_robPtr
  io.sq.redirect.bits.target := s3_raw_pc
  io.sq.redirect.bits.flushItself := true.B
  io.sq.redirect.bits.stqPtr := s3_raw_stIdx

  s3_flush := s3_req.uop.rob_ptr.needFlush(io.redirect)
  
  // Store 指令在地址计算完成后即可写回（写回 x0）
  // 异常情况：写回异常原因码
  io.writeBack.valid := s3_valid && !s3_tlb_miss 
  io.writeBack.bits.uop := s3_req.uop
  io.writeBack.bits.data := Mux(s3_has_exception, s3_exception_cause, 0.U)
  io.writeBack.bits.debug_pc := s3_req.uop.pc
  
  io.writeBack.bits.redirect <> DontCare

  io.writeBack.bits.robPtr := s3_req.uop.rob_ptr

  io.writeBack.bits.pdest := s3_req.uop.pdst
  io.writeBack.bits.exception := s3_has_exception
  io.writeBack.bits.rfWen := s3_req.uop.dst_rtype =/= RT_X
  io.writeBack.bits.exceptionVec := s3_exception_cause(15, 0)
  io.writeBack.bits.memAddr := s3_req.vaddr
  io.writeBack.bits.isMMIO := s3_mmio
  io.writeBack.bits.sfence := 0.U.asTypeOf(io.writeBack.bits.sfence)


  s3_fire := s3_valid && io.writeBack.ready && !s3_flush

  val debugControl = Wire(Vec(26, Bool()))
  debugControl(0) := io.replay.valid
  debugControl(1) := io.replay.ready
  debugControl(2) := s0_valid
  debugControl(3) := s0_ready
  debugControl(4) := s0_fire
  debugControl(5) := s1_valid
  debugControl(6) := s1_ready
  debugControl(7) := s1_fire
  debugControl(8) := s1_tlb_miss
  debugControl(9) := s1_tlb_exception
  debugControl(10) := s2_valid
  debugControl(11) := s2_ready
  debugControl(12) := s2_fire
  debugControl(13) := s2_tlb_miss
  debugControl(14) := s2_has_exception
  debugControl(15) := s2_pmp_pending
  debugControl(16) := s2_sq_update_needed
  debugControl(17) := s3_valid
  debugControl(18) := s3_ready
  debugControl(19) := s3_fire
  debugControl(20) := s3_tlb_miss
  debugControl(21) := s3_has_exception
  debugControl(22) := io.writeBack.valid
  debugControl(23) := io.writeBack.ready
  debugControl(24) := io.sq.update_addr.valid
  debugControl(25) := io.sq.update_addr.ready
  io.debug.control := debugControl.asUInt

  val debugPcExtension = 64 - ssParams.vaddrBitsExtended
  io.debug.stagePc(0) := Cat(Fill(debugPcExtension, s0_req.uop.pc(ssParams.vaddrBitsExtended - 1)), s0_req.uop.pc)
  io.debug.stagePc(1) := Cat(Fill(debugPcExtension, s1_req.uop.pc(ssParams.vaddrBitsExtended - 1)), s1_req.uop.pc)
  io.debug.stagePc(2) := Cat(Fill(debugPcExtension, s2_req.uop.pc(ssParams.vaddrBitsExtended - 1)), s2_req.uop.pc)
  io.debug.stagePc(3) := Cat(Fill(debugPcExtension, s3_req.uop.pc(ssParams.vaddrBitsExtended - 1)), s3_req.uop.pc)
  io.debug.stageVaddr(0) := s0_req.vaddr
  io.debug.stageVaddr(1) := s1_req.vaddr
  io.debug.stageVaddr(2) := s2_req.vaddr
  io.debug.stagePaddr := s2_paddr
  io.debug.stageRobPtr(0) := Cat(s0_req.uop.rob_ptr.flag, s0_req.uop.rob_ptr.value)
  io.debug.stageRobPtr(1) := Cat(s1_req.uop.rob_ptr.flag, s1_req.uop.rob_ptr.value)
  io.debug.stageRobPtr(2) := Cat(s2_req.uop.rob_ptr.flag, s2_req.uop.rob_ptr.value)
  io.debug.stageRobPtr(3) := Cat(s3_req.uop.rob_ptr.flag, s3_req.uop.rob_ptr.value)
  io.debug.stageStqPtr(0) := Cat(s0_req.uop.stq_ptr.flag, s0_req.uop.stq_ptr.value)
  io.debug.stageStqPtr(1) := Cat(s1_req.uop.stq_ptr.flag, s1_req.uop.stq_ptr.value)
  io.debug.stageStqPtr(2) := Cat(s2_req.uop.stq_ptr.flag, s2_req.uop.stq_ptr.value)
  io.debug.stageStqPtr(3) := Cat(s3_req.uop.stq_ptr.flag, s3_req.uop.stq_ptr.value)


}

/**
 * GenWriteMask - Store 写掩码生成逻辑
 * 
 * 根据 Store 指令的大小和地址偏移，生成字节掩码
 * 
 */
object GenWriteMask {
  def apply(addr: UInt, size: UInt)(implicit p: Parameters): UInt = {
    val offset = addr(2, 0)  // 字节偏移
    val mask = MuxLookup(size, 0.U)(Seq(
      0.U -> "b00000001".U,  // Byte (SB)
      1.U -> "b00000011".U,  // Half (SH)
      2.U -> "b00001111".U,  // Word (SW)
      3.U -> "b11111111".U   // Double (SD)
    ))
    
    mask 
  }
}

object StoreUnit {
  def apply()(implicit p: Parameters): StoreUnit = {
    Module(new StoreUnit)
  }
}
