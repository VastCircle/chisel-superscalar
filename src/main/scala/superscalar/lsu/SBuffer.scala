package superscalar.lsu

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.backend.BackendParams

/**
 * SBuffer - Store Buffer
 * 
 * 缓存已提交但未写入 DCache 的 Store 数据，主要功能：
 * - 接收来自 StoreQueue 的已提交 Store
 * - 合并访问同一 cache 块的 Store
 * - 按照替换策略将 Store 写入 DCache
 * - 提供 Store-to-Load 数据前递
 * 
 */
class SBuffer(size: Int, cacheLineBytes: Int)(implicit p: Parameters) extends SSModule {
  val io = IO(new Bundle {
    // 输入：来自 StoreQueue 的 Store
    val enq = Flipped(Decoupled(new SBufferEntry))
    
    // 输出：写入 DCache
    val dcache = Decoupled(new DCacheStoreReq)
    
    // Store-to-Load 前递接口
    val forward = new StoreForwardIO
    
    // flush 信号（FENCE、原子指令等）
    val flush = Input(Bool())
  })
  
  private val backendParams = BackendParams()
  
  // SBuffer 存储（全相联）
  val entries = Reg(Vec(size, new SBufferEntry))
  
  // 初始化所有条目为无效
  when (reset.asBool) {
    entries.foreach { entry =>
      entry.valid := false.B
      entry.age := 0.U
    }
  }
  
  // ========== 入队逻辑 ==========
  
  // 查找是否有相同 cache 块的 entry
  val cacheLineAddrBits = log2Ceil(cacheLineBytes)
  val enqCacheLineAddr = io.enq.bits.paddr(PAddrBits-1, cacheLineAddrBits)
  
  val matchVec = entries.map { entry =>
    entry.valid && 
    (entry.paddr(PAddrBits-1, cacheLineAddrBits) === enqCacheLineAddr)
  }
  
  val hasMatch = matchVec.reduce(_ || _)
  val matchIdx = PriorityEncoder(matchVec)
  
  // 查找空闲 entry
  val freeVec = entries.map(!_.valid)
  val hasFree = freeVec.reduce(_ || _)
  val freeIdx = PriorityEncoder(freeVec)
  
  // 选择目标 entry：优先合并到已有 entry，否则分配新 entry
  val targetIdx = Mux(hasMatch, matchIdx, freeIdx)
  val canEnqueue = hasMatch || hasFree
  
  io.enq.ready := canEnqueue
  
  when (io.enq.fire) {
    val entry = entries(targetIdx)
    
    when (hasMatch) {
      // 合并到现有 entry
      for (i <- 0 until cacheLineBytes) {
        when (io.enq.bits.mask(i)) {
          entry.data(i) := io.enq.bits.data(i)
          entry.mask(i) := true.B
        }
      }
      entry.age := 0.U  // 重置年龄
      
      printf(p"[SBuffer] Merge: idx=${targetIdx}, " +
             p"paddr=0x${Hexadecimal(io.enq.bits.paddr)}\n")
    } .otherwise {
      // 分配新 entry
      entry.valid := true.B
      entry.paddr := io.enq.bits.paddr
      entry.data := io.enq.bits.data
      entry.mask := io.enq.bits.mask
      entry.age := 0.U
      
      printf(p"[SBuffer] Allocate: idx=${targetIdx}, " +
             p"paddr=0x${Hexadecimal(io.enq.bits.paddr)}\n")
    }
  }
  
  // ========== 替换逻辑 ==========
  
  // 计算占用率
  val occupancy = PopCount(entries.map(_.valid))
  val threshold = (size * 3 / 4).U  // 75% 阈值
  
  // PLRU 替换算法（简化版：选择最老的 entry）
  val ages = entries.map(e => Mux(e.valid, e.age, 0.U))
  val maxAge = ages.reduce((a, b) => Mux(a > b, a, b))
  val oldestVec = entries.map(e => e.valid && (e.age === maxAge))
  val oldestIdx = PriorityEncoder(oldestVec)
  
  // 超时阈值（2^20 周期约 1ms @ 1GHz）
  val timeoutThreshold = (1 << 20).U
  val hasTimeout = entries.map(e => e.valid && (e.age >= timeoutThreshold)).reduce(_ || _)
  
  // 决定是否需要替换
  val shouldReplace = (occupancy >= threshold) || hasTimeout || io.flush
  val replaceIdx = oldestIdx
  val replaceEntry = entries(replaceIdx)
  
  // DCache 写请求
  io.dcache.valid := shouldReplace && replaceEntry.valid
  io.dcache.bits.paddr := replaceEntry.paddr
  
  // 将 Vec[UInt(8.W)] 转换为 UInt
  val dcacheData = Wire(UInt((cacheLineBytes * 8).W))
  dcacheData := Cat(replaceEntry.data.reverse)
  io.dcache.bits.data := dcacheData
  
  // 将 Vec[Bool] 转换为 UInt
  val dcacheMask = Wire(UInt(cacheLineBytes.W))
  dcacheMask := Cat(replaceEntry.mask.reverse)
  io.dcache.bits.mask := dcacheMask
  
  when (io.dcache.fire) {
    replaceEntry.valid := false.B
    
    printf(p"[SBuffer] Write to DCache: idx=${replaceIdx}, " +
           p"paddr=0x${Hexadecimal(replaceEntry.paddr)}, " +
           p"occupancy=${occupancy}, hasTimeout=${hasTimeout}\n")
  }
  
  // ========== Store-to-Load 前递逻辑 ==========
  
  val forwardPaddr = io.forward.paddr
  val forwardSize = io.forward.size
  val forwardCacheLineAddr = forwardPaddr(PAddrBits-1, cacheLineAddrBits)
  
  val forwardMatchVec = entries.map { entry =>
    entry.valid && 
    (entry.paddr(PAddrBits-1, cacheLineAddrBits) === forwardCacheLineAddr)
  }
  
  val hasForwardMatch = forwardMatchVec.reduce(_ || _)
  val forwardMatchIdx = PriorityEncoder(forwardMatchVec)
  val forwardEntry = entries(forwardMatchIdx)
  
  // 提取对应字节的数据
  val offset = forwardPaddr(cacheLineAddrBits-1, 0)
  val numBytes = 1.U << forwardSize  // 0->1, 1->2, 2->4, 3->8
  
  // 构造前递数据
  val forwardDataBytes = Wire(Vec(8, UInt(8.W)))
  for (i <- 0 until 8) {
    val byteIdx = offset + i.U
    when (byteIdx < cacheLineBytes.U && forwardEntry.mask(byteIdx)) {
      forwardDataBytes(i) := forwardEntry.data(byteIdx)
    } .otherwise {
      forwardDataBytes(i) := 0.U
    }
  }
  
  val forwardData = Cat(forwardDataBytes.reverse)
  
  io.forward.valid := hasForwardMatch
  io.forward.data_ready := true.B  // SBuffer 中的数据总是 ready
  io.forward.data := forwardData
  
  // 构造前递掩码
  val forwardMaskBits = Wire(Vec(8, Bool()))
  for (i <- 0 until 8) {
    val byteIdx = offset + i.U
    when (byteIdx < cacheLineBytes.U) {
      forwardMaskBits(i) := forwardEntry.mask(byteIdx)
    } .otherwise {
      forwardMaskBits(i) := false.B
    }
  }
  io.forward.mask := Cat(forwardMaskBits.reverse)
  
  when (io.forward.valid) {
    printf(p"[SBuffer] Forward: paddr=0x${Hexadecimal(forwardPaddr)}, " +
           p"data=0x${Hexadecimal(forwardData)}\n")
  }
  
  // ========== 年龄更新 ==========
  entries.foreach { entry =>
    when (entry.valid && !io.dcache.fire) {
      entry.age := entry.age + 1.U
    }
  }
  
  // ========== Flush 逻辑 ==========
  // flush 信号会触发所有有效 entry 写入 DCache
  // 简化实现：通过 shouldReplace 逻辑处理
  // 实际实现中可能需要多周期来清空所有 entry
  
  when (io.flush) {
    printf(p"[SBuffer] Flush: occupancy=${occupancy}\n")
  }
  
  // ========== 调试信息 ==========
  
  // 性能计数器
  val perfOccupancy = RegInit(0.U(32.W))
  val perfMerges = RegInit(0.U(32.W))
  val perfReplacements = RegInit(0.U(32.W))
  val perfTimeouts = RegInit(0.U(32.W))
  
  perfOccupancy := occupancy
  
  when (io.enq.fire && hasMatch) {
    perfMerges := perfMerges + 1.U
  }
  
  when (io.dcache.fire) {
    perfReplacements := perfReplacements + 1.U
    when (hasTimeout) {
      perfTimeouts := perfTimeouts + 1.U
    }
  }
}

object SBuffer {
  def apply(size: Int, cacheLineBytes: Int = 64)(implicit p: Parameters): SBuffer = {
    Module(new SBuffer(size, cacheLineBytes))
  }
}

