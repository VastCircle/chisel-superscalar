package superscalar.lsu

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.backend.BackendParams
import utility._


class stqPtr(entries: Int) extends CircularQueuePtr[stqPtr](
      entries
    ) {
  def this()(implicit p: Parameters) = this(p(SSCoreParamsKey).storeQueueSize)
}

object stqPtr {
  def apply(f: Bool, v: UInt)(implicit p: Parameters): stqPtr = {
    val ptr = Wire(new stqPtr)
    ptr.flag  := f
    ptr.value := v
    ptr
  }
  def inverse(ptr: stqPtr)(implicit p: Parameters): stqPtr =
    apply(!ptr.flag, ptr.value)
}




/**
 * StoreQueueRefactored - Store 队列（重构版，支持多表项分配）
 * 
 * - 支持每周期分配多个表项（最多dispatchWidth个）
 * - 支持多个地址更新端口（来自多个StoreUnit）
 * - 支持多个数据更新端口
 * - 支持多个Store-to-Load前递查询端口
 * - 支持多个提交端口（来自ROB）
 * 
 */
class StoreQueue(size: Int)(implicit p: Parameters) extends SSModule with HasCircularQueuePtrHelper {
  val io = IO(new StoreQueueIO)
  
  private val backendParams = BackendParams()
  
  // StoreQueue 存储
  val entries = Reg(Vec(size, new StoreQueueEntry))
  
  // 分配指针和提交指针

  val allocPtr = RegInit(stqPtr(false.B, 0.U))
  val commitPtr = RegInit(stqPtr(false.B, 0.U))
  
  // 初始化所有条目为无效
  when (reset.asBool) {
    entries.foreach { entry =>
      entry.valid := false.B
      entry.committed := false.B
      entry.vaddr.valid := false.B
      entry.data.valid := false.B
    }
  }
  
  // ========== 多表项分配逻辑 ==========
  
  // 计算可用空间
  val numFree = (size.U -  distanceBetween(allocPtr,commitPtr)).asTypeOf(UInt((log2Ceil(size) + 1).W))
  // 统计有效的分配请求数量
  val allocReqs = io.allocate.map(_.valid)
  val numRequested = PopCount(allocReqs)
  
  
  // 输出分配响应
  io.allocateResp.stq_num := numFree
  io.allocateResp.stq_idx := allocPtr

  dontTouch(io.allocateResp)
  
  // 执行分配
  for (i <- 0 until ssParams.dispatchWidth) {
    
    when (io.allocate(i).valid) {
      val allocIdx = (allocPtr + PopCount(allocReqs.take(i)))
      val entry = entries(allocIdx.value)

      val new_entry = WireInit(0.U.asTypeOf(new StoreQueueEntry))
      new_entry.uop := io.allocate(i).bits
      new_entry.valid := true.B
      entry := new_entry
      // 调试输出
      // printf(p"[StoreQueueRefactored] Allocate[$i]: sqIdx=${allocIdx}, vaddr=0x${Hexadecimal(io.allocate(i).bits.vaddr.bits)}\n")
    }
  }
  
  // 更新分配指针
  allocPtr := (allocPtr + numRequested)
  
  // ========== 地址更新逻辑 ==========
  for (i <- 0 until backendParams.numLsuExu) {

    io.update_addr(i).ready := true.B
    
    when (io.update_addr(i).fire) {
      val idx = io.update_addr(i).bits.sqIdx
      val entry = entries(idx)
      
      when (entry.valid) {
        entry.vaddr.valid := true.B
        entry.paddr := io.update_addr(i).bits.paddr
        entry.mask := io.update_addr(i).bits.mask
        
        // 调试输出
        // printf(p"[StoreQueueRefactored] Update Addr[$i]: sqIdx=${idx}, " +
        //        p"paddr=0x${Hexadecimal(io.update_addr(i).bits.paddr)}, " +
        //        p"mask=0x${Hexadecimal(io.update_addr(i).bits.mask)}\n")
      }
    }
  }
  
  // ========== 数据更新逻辑 ==========
  // 使用握手信号：StoreQueue 总是准备好接收数据更新（无背压）
  for (i <- 0 until backendParams.numLsuExu) {
    // StoreQueue 总是准备好接收数据更新
    io.update_data(i).ready := true.B
    
    when (io.update_data(i).fire) {
      val idx = io.update_data(i).bits.sqIdx
      val entry = entries(idx)
      
      when (entry.valid) {
        entry.data.bits := io.update_data(i).bits.data
        entry.data.valid := true.B
        
        // 调试输出
        // printf(p"[StoreQueueRefactored] Update Data[$i]: sqIdx=${idx}, " +
        //        p"data=0x${Hexadecimal(io.update_data(i).bits.data)}\n")
      }
    }
  }
  
  // ========== Store-to-Load 前递逻辑 ==========
  
  // 字节级地址重叠检查函数
  def byteOverlap(storePaddr: UInt, storeMask: UInt, 
                  loadPaddr: UInt, loadSize: UInt): Bool = {
    val cacheLineAddrBits = 6  // 64-byte cache line
    val cacheLineMatch = storePaddr(PAddrBits-1, cacheLineAddrBits) === 
                         loadPaddr(PAddrBits-1, cacheLineAddrBits)
    
    // 计算字节范围
    val storeStart = storePaddr(5, 0)  // 字节偏移（0-63）
    val storeEnd = storeStart + PopCount(storeMask)
    val loadStart = loadPaddr(5, 0)
    val loadEnd = loadStart + (1.U << loadSize)  // loadSize: 0->1, 1->2, 2->4, 3->8
    
    // 检查字节重叠：!(storeEnd <= loadStart || loadEnd <= storeStart)
    val byteOverlap = !((storeEnd <= loadStart) || (loadEnd <= storeStart))
    
    cacheLineMatch && byteOverlap
  }
  
  for (i <- 0 until backendParams.numLsuExu) {
    // 默认 ready：不背压
    io.forward(i).req.ready := true.B
    // 默认不响应
    io.forward(i).resp.valid := false.B
    io.forward(i).resp.bits.data_ready := false.B
    io.forward(i).resp.bits.data := 0.U
    io.forward(i).resp.bits.mask := 0.U

    // 仅在 req.fire 时做一次查询，下一拍返回（与 SBuffer 对齐的 1-cycle latency）
    val f0_fire = io.forward(i).req.fire
    val f0_vaddr = io.forward(i).req.bits.vaddr
    val f0_paddr = io.forward(i).req.bits.paddr
    val f0_size  = io.forward(i).req.bits.size
    val f0_lqIdx = io.forward(i).req.bits.lqIdx

    val forwardVaddr = f0_vaddr
    val forwardPaddr = f0_paddr
    val forwardSize  = f0_size
    val forwardLqIdx = f0_lqIdx
    
    // 查找所有匹配的 Store entry
    val forwardMatches = entries.zipWithIndex.map { case (entry, idx) =>
      // 基本有效性检查
      val isValid = entry.valid && entry.vaddr.valid && entry.data.valid
      
      // 字节级地址匹配
      val addrMatch = byteOverlap(
        entry.paddr, entry.mask,
        forwardPaddr, forwardSize
      )
      
      // 年龄比较：使用 sqIdx 和 commitPtr 判断 Store 是否比 Load 更老
      // 更老的 Store 是指：在 StoreQueue 中位置更靠前（sqIdx 更小）
      // 使用循环队列指针比较：如果 sqIdx < commitPtr.value，说明在 wrap 之后
      val entrySqIdx = entry.uop.stq_ptr.value
      val sameFlag = (entrySqIdx >= commitPtr.value) === (forwardLqIdx >= commitPtr.value)
      val isOlder = Mux(sameFlag,
        entrySqIdx < forwardLqIdx,  // same flag: 直接比较
        entrySqIdx >= commitPtr.value  // different flag: entry 在 wrap 之后，更老
      )
      
      (isValid && addrMatch && isOlder, entry, idx.U, entrySqIdx)
    }
    
    val hasForwardMatch = forwardMatches.map(_._1).reduce(_ || _)
    
    // 如果有多个匹配，选择最老的（sqIdx 最小的）
    val matchVec = VecInit(forwardMatches.map(_._1))
    val matchSqIndices = VecInit(forwardMatches.map(_._4))
    
    // 找到所有匹配的 entry，选择 sqIdx 最小的
    val oldestMatchOH = Wire(Vec(size, Bool()))
    oldestMatchOH := 0.U.asTypeOf(Vec(size, Bool()))
    
    when (hasForwardMatch) {
      // 找到所有匹配的 sqIdx
      val matchSqIdxVec = (0 until size).map { j =>
        Mux(matchVec(j), matchSqIndices(j), size.U)
      }
      val minSqIdx = matchSqIdxVec.reduce((a, b) => Mux(a < b, a, b))
      
      // 找到 sqIdx 最小的 entry
      for (j <- 0 until size) {
        when (matchVec(j) && (matchSqIndices(j) === minSqIdx)) {
          oldestMatchOH(j) := true.B
        }
      }
    }
    
    val oldestMatchIdx = OHToUInt(oldestMatchOH)
    val forwardEntry = entries(oldestMatchIdx)
    
    // 提取对应字节的数据
    // StoreQueue 的 data 是 64 位，mask 是 8 位（每字节一个 bit）
    // Store 数据按小端序存储：data[7:0] 对应最低地址字节
    val storePaddr = forwardEntry.paddr
    val loadPaddr = forwardPaddr
    
    // 计算 Load 相对于 Store 的字节偏移（在 8 字节对齐范围内）
    val storeByteOffset = storePaddr(2, 0)  // Store 的字节偏移（0-7）
    val loadByteOffset = loadPaddr(2, 0)    // Load 的字节偏移（0-7）
    // 计算偏移差，处理可能的 wrap-around（虽然理论上不会发生，因为都在同一个 cache line）
    val byteOffsetDiff = Mux(loadByteOffset >= storeByteOffset,
      loadByteOffset - storeByteOffset,
      (8.U + loadByteOffset) - storeByteOffset
    )
    
    // 从 Store 的 64 位数据中提取 Load 需要的字节
    // Store 数据按小端序存储：data[7:0] 对应 storeByteOffset，data[15:8] 对应 storeByteOffset+1，等等
    val forwardDataBytes = Wire(Vec(8, UInt(8.W)))
    val forwardMaskBytes = Wire(Vec(8, Bool()))  // 标记哪些字节实际从 store 中获取
    for (j <- 0 until 8) {
      val loadByteAddr = loadByteOffset + j.U  // Load 需要的字节地址
      val storeByteIdx = Mux(loadByteAddr >= storeByteOffset,
        loadByteAddr - storeByteOffset,  // Load 在 Store 之后
        (8.U + loadByteAddr) - storeByteOffset  // Load 在 Store 之前（wrap around，但理论上不会发生）
      )
      
      val byteCovered = storeByteIdx < 8.U && forwardEntry.mask(storeByteIdx)
      forwardMaskBytes(j) := byteCovered
      
      when (byteCovered) {
        // 从 64 位数据中提取对应字节
        // 使用 Mux1H 选择对应的字节
        forwardDataBytes(j) := Mux1H(
          (0 until 8).map(i => (storeByteIdx === i.U) -> forwardEntry.data.bits(8*(i+1)-1, 8*i))
        )
      } .otherwise {
        forwardDataBytes(j) := 0.U
      }
    }
    
    // 根据 load size 选择需要的字节数
    // 注意：符号扩展应该在 LoadUnit 中根据 mem_signed 进行，这里只提取数据
    val forwardData = MuxLookup(forwardSize, 0.U)(Seq(
      0.U -> Cat(0.U(56.W), forwardDataBytes(0)),  // Byte: 1 byte
      1.U -> Cat(0.U(48.W), forwardDataBytes(1), forwardDataBytes(0)),  // Half: 2 bytes
      2.U -> Cat(0.U(32.W), forwardDataBytes(3), forwardDataBytes(2), 
                 forwardDataBytes(1), forwardDataBytes(0)),  // Word: 4 bytes
      3.U -> Cat(forwardDataBytes(7), forwardDataBytes(6), forwardDataBytes(5), forwardDataBytes(4),
                 forwardDataBytes(3), forwardDataBytes(2), forwardDataBytes(1), forwardDataBytes(0))  // Double: 8 bytes
    ))
    
    // 构造前递掩码（只包含 Load 需要的字节）
    val forwardMask = MuxLookup(forwardSize, 0.U)(Seq(
      0.U -> Cat(0.U(7.W), forwardMaskBytes(0)),  // Byte: 只标记第 0 字节
      1.U -> Cat(0.U(6.W), forwardMaskBytes(1), forwardMaskBytes(0)),  // Half: 标记第 0-1 字节
      2.U -> Cat(0.U(4.W), forwardMaskBytes(3), forwardMaskBytes(2), 
                 forwardMaskBytes(1), forwardMaskBytes(0)),  // Word: 标记第 0-3 字节
      3.U -> Cat(forwardMaskBytes(7), forwardMaskBytes(6), forwardMaskBytes(5), forwardMaskBytes(4),
                 forwardMaskBytes(3), forwardMaskBytes(2), forwardMaskBytes(1), forwardMaskBytes(0))  // Double: 标记第 0-7 字节
    ))
    
    val f1_valid = RegNext(f0_fire, init = false.B)
    val f1_hit   = RegNext(hasForwardMatch && f0_fire, init = false.B)
    val f1_data_ready = RegNext(Mux(hasForwardMatch, forwardEntry.data.valid, false.B), init = false.B)
    val f1_data = RegNext(forwardData, init = 0.U)
    val f1_mask = RegNext(forwardMask, init = 0.U)

    io.forward(i).resp.valid := f1_valid 
    io.forward(i).resp.bits.hit := f1_hit
    io.forward(i).resp.bits.data_ready := f1_data_ready
    io.forward(i).resp.bits.data := f1_data
    io.forward(i).resp.bits.mask := f1_mask
    
    // 调试输出
    // when (RegNext(hasForwardMatch && f0_fire, init = false.B)) {
    //   printf(p"[StoreQueueRefactored] Forward[$i]: paddr=0x${Hexadecimal(forwardPaddr)}, " +
    //          p"sqIdx=${forwardEntry.uop.stq_ptr.value}, data_ready=${f1_data_ready}, " +
    //          p"data=0x${Hexadecimal(f1_data)}, mask=0x${Hexadecimal(f1_mask)}\n")
    // }
  }

  // ========== 提交解耦：ROB 标记 committed，SQ 按序 drain 到 SBuffer ==========

  // Step A: ROB commit 仅负责置位 entry.committed（不直接推动 commitPtr）
  for (i <- 0 until ssParams.commitWidth) {
    when (io.commit(i).valid) {
      val idx = io.commit(i).bits.sqIdx
      when (entries(idx).valid) {
        entries(idx).committed := true.B
      }
    }
  }

  // Step B: SQ 自己按 program order（commitPtr）向 SBuffer 提交
  val headEntry = entries(commitPtr.value)
  val headCanDrain = headEntry.valid && headEntry.committed && headEntry.vaddr.valid && headEntry.data.valid
        
  // 构造 SBuffer enq 请求（仅当 headCanDrain 时有效）
  val sbufferEntry = WireInit(0.U.asTypeOf(new SBufferEnqReq))
  when (headCanDrain) {
    sbufferEntry.paddr := headEntry.paddr
    sbufferEntry.data  := headEntry.data.bits
    sbufferEntry.mask  := headEntry.mask
  }

  // SBuffer 是单端口：每周期最多 drain 1 条
  io.sbuffer.valid := headCanDrain
  io.sbuffer.bits := sbufferEntry

 
  when (io.sbuffer.fire) {
    // 释放队头 entry
    headEntry.valid := false.B
    headEntry.vaddr.valid := false.B
    headEntry.data.valid := false.B
    // 推进提交指针
    commitPtr := commitPtr + 1.U
  }

  
  // ========== Flush 逻辑 ==========
  // 只清空比分支指令年轻的条目（rob_idx > flush_robIdx）
  when (io.redirect.valid) {
    allocPtr := io.redirect.bits.stqPtr
    // entries.foreach { entry =>
    //   when (!entry.committed) {
    //     // 判断当前条目的 rob_idx 是否比分支指令年轻
    //     val entryRobIdx = entry.uop.rob_ptr
    //     val isYounger = entryRobIdx > io.redirect.bits.robPtr
    //     when(isYounger) {
    //     entry.valid := false.B
    //     entry.vaddr.valid := false.B
    //     entry.data.valid := false.B
    //   }
    // }
    // }
    // printf(p"[StoreQueueRefactored] Flush: clearing instructions younger than robIdx=${io.flush_robIdx}\n")
  }
  
  // ========== 性能计数器 ==========
  val perfAllocCount = RegInit(0.U(32.W))
  val perfCommitCount = RegInit(0.U(32.W))
  
  // when (numAllocated > 0.U) {
  //   perfAllocCount := perfAllocCount + numAllocated
  // }
  
  when (io.sbuffer.fire) {
    perfCommitCount := perfCommitCount + 1.U
  }
  
  // 周期性输出性能统计
  val perfCycleCounter = RegInit(0.U(32.W))
  perfCycleCounter := perfCycleCounter + 1.U
  
  when (perfCycleCounter === 10000.U) {
    // val occupancy = Mux(allocPtr >= commitPtr,
    //   allocPtr - commitPtr,
    //   size.U + allocPtr - commitPtr
    // )
    // printf(p"[StoreQueueRefactored Performance] Allocations: ${perfAllocCount}, Commits: ${perfCommitCount}, " +
    //        p"Occupancy: ${occupancy}/${size}\n")
    // perfCycleCounter := 0.U
  }
}

object StoreQueueRefactored {
  def apply(size: Int)(implicit p: Parameters): StoreQueue = {
    Module(new StoreQueue(size))
  }
}
