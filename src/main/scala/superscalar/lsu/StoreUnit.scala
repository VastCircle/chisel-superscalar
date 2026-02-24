package superscalar.lsu

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.backend.BackendParams
import superscalar.backend.exu.{MemoryRequest}
import superscalar.backend.BackendBundles.ExuOutBundle
import superscalar._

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
    
    // 输出：写回请求（握手型）
    val writeBack = Decoupled(new ExuOutBundle)
    
    // TLB 接口
    val tlb = new TLBReq
    
    // StoreQueue 接口（握手型）
    val sq = new Bundle {
      val update_addr = Decoupled(new StoreQueueAddrUpdateReq)
      val redirect = Valid(new RedirectBundle)
      val replay = Valid(new Bundle {
        val sqIdx = UInt(log2Ceil(ssParams.storeQueueSize).W)
      })
    }
    
    // LoadQueue 接口（用于 RAW 检查）
    val lq_raw = Flipped(new LoadQueueRAWCheckIO)
    
    // 控制信号
    // val flush = Input(Bool())
    // val redirect = Input(Bool())
    val redirect = Flipped(Valid(new RedirectBundle))

  })
  
  private val backendParams = BackendParams()
  
  // ========== 流水线控制信号（与 LoadUnit 风格一致） ==========
  val s0_valid, s1_valid, s2_valid, s3_valid = Wire(Bool())
  val s0_ready, s1_ready, s2_ready, s3_ready = Wire(Bool())
  val s0_fire, s1_fire, s2_fire, s3_fire = Wire(Bool())

  // val s0_flush = io.flush || io.redirect
  // val s1_flush = io.flush || io.redirect
  // val s2_flush = io.flush || io.redirect
  // val s3_flush = io.flush

  val s0_flush = io.redirect.valid
  val s1_flush = io.redirect.valid    
  val s2_flush = io.redirect.valid    
  val s3_flush = io.redirect.valid

  // ========== Stage 0: TLB Access ==========
  s0_valid := io.memReq.valid
  val s0_req = io.memReq.bits
  
  // 地址对齐检查
  val s0_misaligned = MuxLookup(s0_req.uop.mem_size, false.B)(Seq(
    0.U -> false.B,                    // Byte: 总是对齐
    1.U -> (s0_req.addr(0) =/= 0.U),   // Half: 检查最低位
    2.U -> (s0_req.addr(1, 0) =/= 0.U), // Word: 检查低2位
    3.U -> (s0_req.addr(2, 0) =/= 0.U)  // Double: 检查低3位
  ))
  
  // 检查是否跨16B边界（简化实现：假设不支持跨边界访存）
  val s0_cross_16b = (s0_req.addr(3, 0) + (1.U << s0_req.uop.mem_size)) > 16.U
  val s0_misalign_exception = s0_misaligned && s0_cross_16b
  
  // ready/fire：s0 是否能推进完全由 s1_ready 与 flush 决定
  s0_ready := s1_ready && !s0_flush
  s0_fire := s0_valid && s1_ready
  io.memReq.ready := s0_ready

  // TLB 请求
  io.tlb.req.valid := s0_fire && !s0_misalign_exception && !s0_flush
  io.tlb.req.bits.vaddr := s0_req.addr
  io.tlb.req.bits.cmd := s0_req.uop.mem_cmd
  
  // ========== Stage 1: RAW Violation Check ==========

  // s1_valid/ready/fire
  s1_valid := generatePipeControl(s0_fire, s1_fire, s1_flush, s0_flush)
  s1_ready := !s1_valid || s2_ready
  s1_fire := s1_valid && s2_ready

  val s1_req = RegEnable(s0_req, 0.U.asTypeOf(s0_req), s0_fire)
  val s1_misalign_exception = RegEnable(s0_misalign_exception, false.B, s0_fire)
  
  // 接收 TLB 响应
  // TODO : 现在没有tlb , 先不翻译了
  // val s1_paddr = io.tlb.resp.paddr
  // val s1_tlb_miss = io.tlb.resp.miss
  // val s1_tlb_exception = io.tlb.resp.exception
  // val s1_exc_cause = io.tlb.resp.exc_cause
  val s1_paddr = s1_req.addr
  val s1_exc_cause = 0.U(ssParams.xlen.W) 
  val s1_tlb_miss = false.B 
  val s1_tlb_exception = false.B 
 
  
  // 合并异常：对齐异常优先于TLB异常
  val s1_has_exception = s1_misalign_exception || s1_tlb_exception
  val s1_exception_cause = Mux(s1_misalign_exception,
    freechips.rocketchip.rocket.Causes.misaligned_store.U,  // 对齐异常
    s1_exc_cause  // TLB异常（页错误或访问违例）
  )
  
  // RAW 违例检查：查询 LoadQueue 中是否有更年轻的、相同地址的 Load
  // 只在没有异常时进行RAW检查
  io.lq_raw.check.valid := s1_valid && !s1_tlb_miss && !s1_has_exception && !s1_flush && !io.redirect.valid
  io.lq_raw.check.bits.sqIdx := s1_req.uop.stq_ptr.value
  io.lq_raw.check.bits.paddr := s1_paddr
  val s1_raw_violation = io.lq_raw.check.resp.violation
  val s1_raw_lqIdx = io.lq_raw.check.resp.lqIdx
  
  // ========== Stage 2: Update StoreQueue ==========

  // s2_valid/ready/fire
  s2_valid := generatePipeControl(s1_fire, s2_fire, s2_flush, s1_flush)
  // s2 需要同时满足：下一级能接收 + StoreQueue update_addr ready
  s2_ready := (!s2_valid) || (s3_ready && io.sq.update_addr.ready)
  s2_fire := s2_valid && s3_ready && io.sq.update_addr.ready

  val s2_req = RegEnable(s1_req, 0.U.asTypeOf(new MemoryRequest), s1_fire)
  val s2_paddr = RegEnable(s1_paddr, 0.U(PAddrBits.W), s1_fire)
  val s2_tlb_miss = RegEnable(s1_tlb_miss, false.B, s1_fire)
  val s2_has_exception = RegEnable(s1_has_exception, false.B, s1_fire)
  val s2_exception_cause = RegEnable(s1_exception_cause, 0.U(ssParams.xlen.W), s1_fire)
  val s2_raw_violation = RegEnable(s1_raw_violation, false.B, s1_fire)
  val s2_raw_lqIdx = RegEnable(s1_raw_lqIdx, 0.U(log2Ceil(backendParams.loadQueueSize).W), s1_fire)
  
  // 更新 StoreQueue：标记地址已就绪（只在没有异常时更新）
  io.sq.update_addr.valid := s2_valid && !s2_tlb_miss && !s2_has_exception && !s2_flush
  io.sq.update_addr.bits.sqIdx := s2_req.uop.stq_ptr.value
  io.sq.update_addr.bits.paddr := s2_paddr
  io.sq.update_addr.bits.data := s2_req.data
  io.sq.update_addr.bits.mask := GenWriteMask(s2_req.addr, s2_req.uop.mem_size)
  
  // 如果发生 RAW 违例，发起重定向

  // TODO: 先忽略部分端口
  io.sq.redirect <> DontCare
  io.sq.redirect.valid := s2_raw_violation && !s2_flush
  io.sq.redirect.bits.robPtr := s2_req.uop.rob_ptr
  io.sq.redirect.bits.ftqPtr := s2_req.uop.ftqPtr
  // io.sq.redirect.bits.ftq_offset := s2_req.uop.ftq_offset
  
  // TLB miss 需要重发（异常不需要重发）
  io.sq.replay.valid := s2_valid && s2_tlb_miss && !s2_has_exception && !s2_flush
  io.sq.replay.bits.sqIdx := s2_req.uop.stq_ptr.value
  
  // ========== Stage 3: Writeback ==========

  // s3_valid/ready/fire
  s3_ready := io.writeBack.ready
  // 注意：s3_fire 必须是 writeBack.fire，不能只看 s3_valid && ready（否则 raw_violation 时会“假 fire”）
  s3_valid := generatePipeControl(s2_fire, s3_fire, s3_flush, s2_flush)

  val s3_req = RegEnable(s2_req, 0.U.asTypeOf(new MemoryRequest), s2_fire)
  val s3_tlb_miss = RegEnable(s2_tlb_miss, false.B, s2_fire)
  val s3_has_exception = RegEnable(s2_has_exception, false.B, s2_fire)
  val s3_exception_cause = RegEnable(s2_exception_cause, 0.U(ssParams.xlen.W), s2_fire)
  val s3_raw_violation = RegEnable(s2_raw_violation, false.B, s2_fire)
  
  // Store 指令在地址计算完成后即可写回（写回 x0）
  // 异常情况：写回异常原因码
  io.writeBack.valid := s3_valid && !s3_tlb_miss && !s3_raw_violation
  io.writeBack.bits.uop := s3_req.uop
  io.writeBack.bits.data := Mux(s3_has_exception, s3_exception_cause, 0.U)
  io.writeBack.bits.debug_pc := s3_req.uop.pc
  
  io.writeBack.bits.redirect <> DontCare

  io.writeBack.bits.robPtr := s3_req.uop.rob_ptr

  io.writeBack.bits.pdest := s3_req.uop.pdst
  io.writeBack.bits.exception := false.B  // ALU 不产生异常
  io.writeBack.bits.rfWen := s3_req.uop.dst_rtype =/= RT_X
  io.writeBack.bits.exceptionVec := 0.U
  io.writeBack.bits.memAddr := 0.U


  s3_fire := io.writeBack.fire
  
  // // ========== 调试信息 ==========
  // when (s0_fire) {
  //   printf(p"[StoreUnit] s0_fire: vaddr=0x${Hexadecimal(s0_req.addr)}, " +
  //          p"sqIdx=${s0_req.uop.sqIdx}\n")
  // }
  
  // when (s1_fire) {
  //   printf(p"[StoreUnit] s1_fire: paddr=0x${Hexadecimal(s1_paddr)}, " +
  //          p"tlb_miss=${s1_tlb_miss}, raw_violation=${s1_raw_violation}\n")
  // }
  
  // when (s2_fire) {
  //   printf(p"[StoreUnit] s2_fire: update_sq sqIdx=${s2_req.uop.sqIdx}, " +
  //          p"paddr=0x${Hexadecimal(s2_paddr)}, mask=0x${Hexadecimal(GenWriteMask(s2_req.addr, s2_req.uop.mem_size))}\n")
  // }
  
  // when (s3_fire) {
  //   printf(p"[StoreUnit] s3_fire: writeback sqIdx=${s3_req.uop.sqIdx}, " +
  //          p"exception=${s3_has_exception}, exc_cause=0x${Hexadecimal(s3_exception_cause)}\n")
  // }
  
  // // 调试：流水线停顿
  // when (s0_valid && !s0_ready) {
  //   printf(p"[StoreUnit] s0 stalled: s1_valid=${s1_valid}, s1_ready=${s1_ready}\n")
  // }
  // when (s1_valid && !s1_ready) {
  //   printf(p"[StoreUnit] s1 stalled: s2_valid=${s2_valid}, s2_ready=${s2_ready}\n")
  // }
  // when (s2_valid && !s2_ready) {
  //   printf(p"[StoreUnit] s2 stalled: s3_valid=${s3_valid}, s3_ready=${s3_ready}, sq_ready=${io.sq.update_addr.ready}\n")
  // }
  // when (s3_valid && !s3_ready) {
  //   printf(p"[StoreUnit] s3 stalled: writeBack not ready\n")
  // }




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
    
    mask << offset
  }
}

object StoreUnit {
  def apply()(implicit p: Parameters): StoreUnit = {
    Module(new StoreUnit)
  }
}
