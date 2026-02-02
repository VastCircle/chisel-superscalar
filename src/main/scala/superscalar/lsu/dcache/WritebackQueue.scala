package superscalar.lsu.dcache

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.lsu._



/**
 * WritebackEntry - 写回队列条目
 * 
 * 状态机：
 * s_invalid -> s_release_req -> s_release_resp -> s_invalid
 * 
 */
class WritebackEntry(params: NonBlockingDCacheParams)(implicit p: Parameters) extends SSBundle {
  val valid = Bool()
  val paddr = UInt(PAddrBits.W)
  val data = Vec(params.wordsPerBlock, UInt(params.wordBits.W))
  val cmd = UInt(2.W)  // 0: Release, 1: ProbeAck
  val param = UInt(3.W)
  
  // 状态机状态
  val s_release_req = Bool()   // 需要发送 Release/ProbeAck
  val s_release_resp = Bool()  // 等待 ReleaseAck
}

/**
 * WritebackQueue - 写回队列
 * 
 * 功能：
 * 1. 接收来自 MainPipe 的写回请求
 * 2. 向 L2 发送 Release 或 ProbeAck
 * 3. 接收 L2 的 ReleaseAck
 * 4. 提供地址冲突检查接口
 * 
 */
class WritebackQueue(params: NonBlockingDCacheParams)(implicit p: Parameters) extends SSModule {
  val io = IO(new Bundle {
    // 分配接口（来自 MainPipe）
    val req = Flipped(Decoupled(new Bundle {
      val paddr = UInt(PAddrBits.W)
      val data = Vec(params.wordsPerBlock, UInt(params.wordBits.W))
      val cmd = UInt(2.W)  // 0: Release, 1: ProbeAck
      val param = UInt(3.W)
    }))
    
    // 简化的内存接口（Phase 2 暂不实现完整 TileLink）
    val mem_release = Decoupled(new Bundle {
      val paddr = UInt(PAddrBits.W)
      val data = Vec(params.wordsPerBlock, UInt(params.wordBits.W))
      val cmd = UInt(2.W)
      val param = UInt(3.W)
    })
    
    val mem_grant = Flipped(Decoupled(new Bundle {
      val dummy = Bool()
    }))
    
    // 地址冲突检查接口
    val block_addr = Output(Vec(params.nWBQEntries, Valid(UInt(PAddrBits.W))))
    
    // Flush 信号
    val flush = Input(Bool())
  })
  
  import params._
  
  // ========== WritebackQueue 数组 ==========
  val entries = Reg(Vec(nWBQEntries, new WritebackEntry(params)))
  
  // 初始化
  when (reset.asBool) {
    entries.foreach { e =>
      e.valid := false.B
      e.s_release_req := true.B
      e.s_release_resp := true.B
    }
  }
  
  // ========== 辅助函数 ==========
  def getBlockAddr(paddr: UInt): UInt = {
    paddr(PAddrBits-1, params.offsetBits)
  }
  
  // ========== 空闲条目查找 ==========
  val free_list = VecInit(entries.map(!_.valid))
  val has_free = free_list.reduce(_||_)
  val free_idx = PriorityEncoder(free_list)
  
  // ========== 请求分配逻辑 ==========
  io.req.ready := has_free
  
  when (io.req.fire) {
    val new_entry = WireInit(0.U.asTypeOf(new WritebackEntry(params)))
    new_entry.valid := true.B
    new_entry.paddr := io.req.bits.paddr
    new_entry.data := io.req.bits.data
    new_entry.cmd := io.req.bits.cmd
    new_entry.param := io.req.bits.param
    new_entry.s_release_req := false.B
    new_entry.s_release_resp := false.B
    
    entries(free_idx) := new_entry
    printf(p"[WritebackQueue] Allocated entry[$free_idx], cmd=${io.req.bits.cmd}\n")
  }
  
  // ========== Release/ProbeAck 发送逻辑 ==========
  val release_arb = Module(new Arbiter(UInt(log2Ceil(nWBQEntries).W), nWBQEntries))
  
  for (i <- 0 until nWBQEntries) {
    release_arb.io.in(i).valid := entries(i).valid && !entries(i).s_release_req
    release_arb.io.in(i).bits := i.U
  }
  
  io.mem_release.valid := release_arb.io.out.valid
  io.mem_release.bits.paddr := entries(release_arb.io.out.bits).paddr
  io.mem_release.bits.data := entries(release_arb.io.out.bits).data
  io.mem_release.bits.cmd := entries(release_arb.io.out.bits).cmd
  io.mem_release.bits.param := entries(release_arb.io.out.bits).param
  
  when (io.mem_release.fire) {
    val idx = release_arb.io.out.bits
    entries(idx).s_release_req := true.B
    
    // ProbeAck 不需要等待 ReleaseAck，直接完成
    when (entries(idx).cmd === 1.U) {
      entries(idx).s_release_resp := true.B
    }
    
    when (entries(idx).cmd === 0.U) {
      printf(p"[WritebackQueue] Entry[$idx] sent Release\n")
    } .otherwise {
      printf(p"[WritebackQueue] Entry[$idx] sent ProbeAck\n")
    }
  }
  
  release_arb.io.out.ready := io.mem_release.ready
  
  // ========== ReleaseAck 接收逻辑 ==========
  // 简化版：假设 ReleaseAck 按顺序返回
  val grant_entry_id = RegInit(0.U(log2Ceil(nWBQEntries).W))
  
  io.mem_grant.ready := true.B
  
  when (io.mem_grant.fire) {
    val idx = grant_entry_id
    entries(idx).s_release_resp := true.B
    grant_entry_id := (grant_entry_id + 1.U) % nWBQEntries.U
    printf(p"[WritebackQueue] Entry[$idx] received ReleaseAck\n")
  }
  
  // ========== 条目释放逻辑 ==========
  for (i <- 0 until nWBQEntries) {
    when (entries(i).valid && entries(i).s_release_req && entries(i).s_release_resp) {
      entries(i).valid := false.B
      entries(i).s_release_req := true.B
      entries(i).s_release_resp := true.B
      printf(p"[WritebackQueue] Entry[$i] released\n")
    }
  }
  
  // ========== 地址冲突检查接口 ==========
  for (i <- 0 until nWBQEntries) {
    io.block_addr(i).valid := entries(i).valid
    io.block_addr(i).bits := entries(i).paddr
  }
  
  // ========== Flush 处理 ==========
  when (io.flush) {
    entries.foreach { e =>
      e.valid := false.B
      e.s_release_req := true.B
      e.s_release_resp := true.B
    }
  }
}

object WritebackQueue {
  def apply(params: NonBlockingDCacheParams)(implicit p: Parameters): WritebackQueue = {
    Module(new WritebackQueue(params))
  }
}
