package superscalar.lsu.dcache

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.lsu._

/**
 * ProbeEntry - Probe 队列条目
 * 
 * 状态机：
 * s_invalid -> s_pipe_req -> s_wait_resp -> s_invalid
 * 
 */
class ProbeEntry(params: NonBlockingDCacheParams)(implicit p: Parameters) extends SSBundle {
  val valid = Bool()
  val paddr = UInt(PAddrBits.W)
  val param = UInt(3.W)  // TileLink param
  
  // 状态机状态
  val s_pipe_req = Bool()   // 需要发送到 MainPipe
  val s_wait_resp = Bool()  // 等待 MainPipe 响应
}

/**
 * ProbeQueue - Probe 队列
 * 
 * 功能：
 * 1. 接收来自 L2 的 Probe 请求
 * 2. 分配 ProbeEntry
 * 3. 将 Probe 请求转换并发送到 MainPipe
 * 4. 等待 MainPipe 响应
 * 5. 释放 ProbeEntry

 * 
 */
class ProbeQueue(params: NonBlockingDCacheParams)(implicit p: Parameters) extends SSModule {
  val io = IO(new Bundle {
    // 简化的内存接口（来自 L2）
    val mem_probe = Flipped(Decoupled(new Bundle {
      val paddr = UInt(PAddrBits.W)
      val param = UInt(3.W)
    }))
    
    // MainPipe 接口
    val pipe_req = Decoupled(new Bundle {
      val paddr = UInt(PAddrBits.W)
      val param = UInt(3.W)
    })
    
    val pipe_resp = Flipped(Valid(new Bundle {
      val success = Bool()
    }))
    
    // Flush 信号
    val flush = Input(Bool())
  })
  
  import params._
  
  // ========== ProbeQueue 数组 ==========
  val entries = Reg(Vec(nProbeQEntries, new ProbeEntry(params)))
  
  // 初始化
  when (reset.asBool) {
    entries.foreach { e =>
      e.valid := false.B
      e.s_pipe_req := true.B
      e.s_wait_resp := true.B
    }
  }
  
  // ========== 空闲条目查找 ==========
  val free_list = VecInit(entries.map(!_.valid))
  val has_free = free_list.reduce(_||_)
  val free_idx = PriorityEncoder(free_list)
  
  // ========== Probe 接收和分配逻辑 ==========
  io.mem_probe.ready := has_free
  
  when (io.mem_probe.fire) {
    val new_entry = WireInit(0.U.asTypeOf(new ProbeEntry(params)))
    new_entry.valid := true.B
    new_entry.paddr := io.mem_probe.bits.paddr
    new_entry.param := io.mem_probe.bits.param
    new_entry.s_pipe_req := false.B
    new_entry.s_wait_resp := false.B
    
    entries(free_idx) := new_entry
    printf(p"[ProbeQueue] Allocated entry[$free_idx], paddr=0x${Hexadecimal(io.mem_probe.bits.paddr)}\n")
  }
  
  // ========== 发送到 MainPipe 逻辑 ==========
  val pipe_arb = Module(new Arbiter(UInt(log2Ceil(nProbeQEntries).W), nProbeQEntries))
  
  for (i <- 0 until nProbeQEntries) {
    pipe_arb.io.in(i).valid := entries(i).valid && !entries(i).s_pipe_req
    pipe_arb.io.in(i).bits := i.U
  }
  
  io.pipe_req.valid := pipe_arb.io.out.valid
  io.pipe_req.bits.paddr := entries(pipe_arb.io.out.bits).paddr
  io.pipe_req.bits.param := entries(pipe_arb.io.out.bits).param
  
  when (io.pipe_req.fire) {
    val idx = pipe_arb.io.out.bits
    entries(idx).s_pipe_req := true.B
    printf(p"[ProbeQueue] Entry[$idx] sent to MainPipe\n")
  }
  
  pipe_arb.io.out.ready := io.pipe_req.ready
  
  // ========== 接收 MainPipe 响应逻辑 ==========
  // 简化版：假设响应按顺序返回
  val resp_entry_id = RegInit(0.U(log2Ceil(nProbeQEntries).W))
  
  when (io.pipe_resp.valid) {
    val idx = resp_entry_id
    entries(idx).s_wait_resp := true.B
    resp_entry_id := (resp_entry_id + 1.U) % nProbeQEntries.U
    printf(p"[ProbeQueue] Entry[$idx] received MainPipe response\n")
  }
  
  // ========== 条目释放逻辑 ==========
  for (i <- 0 until nProbeQEntries) {
    when (entries(i).valid && entries(i).s_pipe_req && entries(i).s_wait_resp) {
      entries(i).valid := false.B
      entries(i).s_pipe_req := true.B
      entries(i).s_wait_resp := true.B
      printf(p"[ProbeQueue] Entry[$i] released\n")
    }
  }
  
  // ========== Flush 处理 ==========
  when (io.flush) {
    entries.foreach { e =>
      e.valid := false.B
      e.s_pipe_req := true.B
      e.s_wait_resp := true.B
    }
  }
}

object ProbeQueue {
  def apply(params: NonBlockingDCacheParams)(implicit p: Parameters): ProbeQueue = {
    Module(new ProbeQueue(params))
  }
}
