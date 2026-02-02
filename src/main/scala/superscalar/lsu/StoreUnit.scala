package superscalar.lsu

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.backend.BackendParams
import superscalar.backend.exu.{MemoryRequest, WriteBackReq}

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
    val writeBack = Decoupled(new WriteBackReq)
    
    // TLB 接口
    val tlb = new TLBReq
    
    // StoreQueue 接口（握手型）
    val sq = new Bundle {
      val update_addr = Decoupled(new StoreQueueAddrUpdateReq)
      val redirect = Valid(new RedirectReq)
      val replay = Valid(new Bundle {
        val sqIdx = UInt(log2Ceil(ssParams.storeQueueSize).W)
      })
    }
    
    // LoadQueue 接口（用于 RAW 检查）
    val lq_raw = Flipped(new LoadQueueRAWCheckIO)
    
    // 控制信号
    val flush = Input(Bool())
    val redirect = Input(Bool())
  })
  
  private val backendParams = BackendParams()
  
  // ========== Stage 0: TLB Access ==========
  
  val s0_valid = io.memReq.valid
  val s0_req = io.memReq.bits
  val s0_ready = Wire(Bool())
  val s0_fire = s0_valid && s0_ready
  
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
  
  // TLB 请求
  io.tlb.req.valid := s0_valid && !s0_misalign_exception && !io.flush
  io.tlb.req.bits.vaddr := s0_req.addr
  io.tlb.req.bits.cmd := s0_req.uop.mem_cmd
  
  // ========== Stage 1: RAW Violation Check ==========
  
  val s1_valid = RegInit(false.B)
  val s1_req = Reg(new MemoryRequest)
  val s1_misalign_exception = RegInit(false.B)
  val s1_ready = Wire(Bool())
  val s1_fire = s1_valid && s1_ready
  
  // s0 可以推进当 s1 准备好接收
  s0_ready := s1_ready || !s1_valid
  io.memReq.ready := s0_ready && !io.flush
  
  // s1 流水线寄存器更新
  when (io.flush) {
    s1_valid := false.B
  }.elsewhen (s0_fire) {
    s1_valid := true.B
    s1_req := s0_req
    s1_misalign_exception := s0_misalign_exception
  }.elsewhen (s1_fire) {
    s1_valid := false.B
  }
  
  // 接收 TLB 响应
  val s1_paddr = io.tlb.resp.paddr
  val s1_tlb_miss = io.tlb.resp.miss
  val s1_tlb_exception = io.tlb.resp.exception
  val s1_exc_cause = io.tlb.resp.exc_cause
  
  // 合并异常：对齐异常优先于TLB异常
  val s1_has_exception = s1_misalign_exception || s1_tlb_exception
  val s1_exception_cause = Mux(s1_misalign_exception,
    freechips.rocketchip.rocket.Causes.misaligned_store.U,  // 对齐异常
    s1_exc_cause  // TLB异常（页错误或访问违例）
  )
  
  // RAW 违例检查：查询 LoadQueue 中是否有更年轻的、相同地址的 Load
  // 只在没有异常时进行RAW检查
  io.lq_raw.check.valid := s1_valid && !s1_tlb_miss && !s1_has_exception && !io.flush && !io.redirect
  io.lq_raw.check.bits.sqIdx := s1_req.uop.sqIdx
  io.lq_raw.check.bits.paddr := s1_paddr
  val s1_raw_violation = io.lq_raw.check.resp.violation
  val s1_raw_lqIdx = io.lq_raw.check.resp.lqIdx
  
  // ========== Stage 2: Update StoreQueue ==========
  
  val s2_valid = RegInit(false.B)
  val s2_req = Reg(new MemoryRequest)
  val s2_paddr = Reg(UInt(PAddrBits.W))
  val s2_tlb_miss = RegInit(false.B)
  val s2_has_exception = RegInit(false.B)
  val s2_exception_cause = Reg(UInt(ssParams.xlen.W))
  val s2_raw_violation = RegInit(false.B)
  val s2_raw_lqIdx = Reg(UInt(log2Ceil(backendParams.loadQueueSize).W))
  val s2_ready = Wire(Bool())
  val s2_fire = s2_valid && s2_ready
  
  // s1 可以推进当 s2 准备好接收
  s1_ready := s2_ready || !s2_valid
  
  // s2 流水线寄存器更新
  when (io.flush || io.redirect) {
    s2_valid := false.B
  }.elsewhen (s1_fire) {
    s2_valid := true.B
    s2_req := s1_req
    s2_paddr := s1_paddr
    s2_tlb_miss := s1_tlb_miss
    s2_has_exception := s1_has_exception
    s2_exception_cause := s1_exception_cause
    s2_raw_violation := s1_raw_violation
    s2_raw_lqIdx := s1_raw_lqIdx
  }.elsewhen (s2_fire) {
    s2_valid := false.B
  }
  
  // 更新 StoreQueue：标记地址已就绪（只在没有异常时更新）
  io.sq.update_addr.valid := s2_valid && !s2_tlb_miss && !s2_has_exception && !io.flush
  io.sq.update_addr.bits.sqIdx := s2_req.uop.sqIdx
  io.sq.update_addr.bits.paddr := s2_paddr
  io.sq.update_addr.bits.data := s2_req.data
  io.sq.update_addr.bits.mask := GenWriteMask(s2_req.addr, s2_req.uop.mem_size)
  
  // 如果发生 RAW 违例，发起重定向
  io.sq.redirect.valid := s2_raw_violation && !io.flush
  io.sq.redirect.bits.valid := s2_raw_violation
  io.sq.redirect.bits.robIdx := 0.U  // 将由 ROB 处理
  io.sq.redirect.bits.ftqPtr := 0.U.asTypeOf(new superscalar.frontend.FtqPtr)
  io.sq.redirect.bits.ftqOffset := 0.U
  
  // TLB miss 需要重发（异常不需要重发）
  io.sq.replay.valid := s2_valid && s2_tlb_miss && !s2_has_exception && !io.flush
  io.sq.replay.bits.sqIdx := s2_req.uop.sqIdx
  
  // ========== Stage 3: Writeback ==========
  
  val s3_valid = RegInit(false.B)
  val s3_req = Reg(new MemoryRequest)
  val s3_tlb_miss = RegInit(false.B)
  val s3_has_exception = RegInit(false.B)
  val s3_exception_cause = Reg(UInt(ssParams.xlen.W))
  val s3_raw_violation = RegInit(false.B)
  val s3_ready = io.writeBack.ready
  val s3_fire = s3_valid && s3_ready
  
  // s2 可以推进当 s3 准备好接收或 StoreQueue 准备好接收更新
  s2_ready := (s3_ready || !s3_valid) && io.sq.update_addr.ready
  
  // s3 流水线寄存器更新
  when (io.flush) {
    s3_valid := false.B
  }.elsewhen (s2_fire) {
    s3_valid := true.B
    s3_req := s2_req
    s3_tlb_miss := s2_tlb_miss
    s3_has_exception := s2_has_exception
    s3_exception_cause := s2_exception_cause
    s3_raw_violation := s2_raw_violation
  }.elsewhen (s3_fire) {
    s3_valid := false.B
  }
  
  // Store 指令在地址计算完成后即可写回（写回 x0）
  // 异常情况：写回异常原因码
  io.writeBack.valid := s3_valid && !s3_tlb_miss && !s3_raw_violation
  io.writeBack.bits.uop := s3_req.uop
  io.writeBack.bits.data := Mux(s3_has_exception, s3_exception_cause, 0.U)
  io.writeBack.bits.redirect := false.B
  io.writeBack.bits.redirect_pc := 0.U
  io.writeBack.bits.debug_pc := s3_req.uop.pc
  
  // ========== 调试信息 ==========
  when (s0_fire) {
    printf(p"[StoreUnit] s0_fire: vaddr=0x${Hexadecimal(s0_req.addr)}, " +
           p"sqIdx=${s0_req.uop.sqIdx}\n")
  }
  
  when (s1_fire) {
    printf(p"[StoreUnit] s1_fire: paddr=0x${Hexadecimal(s1_paddr)}, " +
           p"tlb_miss=${s1_tlb_miss}, raw_violation=${s1_raw_violation}\n")
  }
  
  when (s2_fire) {
    printf(p"[StoreUnit] s2_fire: update_sq sqIdx=${s2_req.uop.sqIdx}, " +
           p"paddr=0x${Hexadecimal(s2_paddr)}, mask=0x${Hexadecimal(GenWriteMask(s2_req.addr, s2_req.uop.mem_size))}\n")
  }
  
  when (s3_fire) {
    printf(p"[StoreUnit] s3_fire: writeback sqIdx=${s3_req.uop.sqIdx}, " +
           p"exception=${s3_has_exception}, exc_cause=0x${Hexadecimal(s3_exception_cause)}\n")
  }
  
  // 调试：流水线停顿
  when (s0_valid && !s0_ready) {
    printf(p"[StoreUnit] s0 stalled: s1_valid=${s1_valid}, s1_ready=${s1_ready}\n")
  }
  when (s1_valid && !s1_ready) {
    printf(p"[StoreUnit] s1 stalled: s2_valid=${s2_valid}, s2_ready=${s2_ready}\n")
  }
  when (s2_valid && !s2_ready) {
    printf(p"[StoreUnit] s2 stalled: s3_valid=${s3_valid}, s3_ready=${s3_ready}, sq_ready=${io.sq.update_addr.ready}\n")
  }
  when (s3_valid && !s3_ready) {
    printf(p"[StoreUnit] s3 stalled: writeBack not ready\n")
  }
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
