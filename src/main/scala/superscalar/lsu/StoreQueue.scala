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
  io.allocateResp.stq_idx := allocPtr.value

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
  
  // ========== 多端口地址更新逻辑 ==========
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
  
  // ========== 多端口数据更新逻辑 ==========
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
        printf(p"[StoreQueueRefactored] Update Data[$i]: sqIdx=${idx}, " +
               p"data=0x${Hexadecimal(io.update_data(i).bits.data)}\n")
      }
    }
  }
  
  // ========== 多端口 Store-to-Load 前递逻辑 ==========
  for (i <- 0 until backendParams.numLsuExu) {
    val forwardVaddr = io.forward(i).vaddr
    val forwardPaddr = io.forward(i).paddr
    val forwardSize = io.forward(i).size
    val forwardLqIdx = io.forward(i).lqIdx
    
    val forwardMatches = entries.zipWithIndex.map { case (entry, idx) =>
      val isValid = entry.valid && entry.vaddr.valid
      val addrMatch = (entry.paddr(PAddrBits-1, 6) === forwardPaddr(PAddrBits-1, 6))
      val isOlder = idx.U < forwardLqIdx
      
      (isValid && addrMatch && isOlder, entry, idx.U)
    }
    
    val hasForwardMatch = forwardMatches.map(_._1).reduce(_ || _)
    val forwardMatchBits = VecInit(forwardMatches.map(_._1))
    val forwardIdx = PriorityEncoder(forwardMatchBits.reverse)
    val actualForwardIdx = (size - 1).U - forwardIdx
    val forwardEntry = entries(actualForwardIdx)
    
    io.forward(i).valid := hasForwardMatch
    io.forward(i).data_ready := forwardEntry.data.valid
    io.forward(i).data := forwardEntry.data.bits
    io.forward(i).mask := forwardEntry.mask
    
    // 调试输出
    when (hasForwardMatch) {
      printf(p"[StoreQueueRefactored] Forward[$i]: paddr=0x${Hexadecimal(forwardPaddr)}, " +
             p"data_ready=${io.forward(i).data_ready}, data=0x${Hexadecimal(io.forward(i).data)}\n")
    }
  }

  io.sbuffer <> DontCare

  // ========== 多端口提交逻辑 ==========
  for (i <- 0 until ssParams.commitWidth) {
    when (io.commit(i).valid) {
      val idx = io.commit(i).bits.sqIdx
      
      // 只有当提交的是头部时才真正提交到SBuffer
      when (idx === commitPtr.value) {
        val commitEntry = entries(commitPtr.value)
        val canCommit = commitEntry.valid && commitEntry.vaddr.valid && commitEntry.data.valid
        

        val sbufferEntry = WireInit(0.U.asTypeOf(new SBufferEntry))
        sbufferEntry.valid := true.B
        sbufferEntry.paddr := commitEntry.paddr
        sbufferEntry.age := 0.U
        
        val cacheLineBytes = 64
        val offset = commitEntry.paddr(5, 0)
        
        for (j <- 0 until cacheLineBytes) {
          sbufferEntry.data(j) := 0.U
          sbufferEntry.mask(j) := false.B
        }
        
        val storeBytes = ssParams.xlen / 8
        for (j <- 0 until storeBytes) {
          val byteIdx = offset + j.U
          when (byteIdx < cacheLineBytes.U && commitEntry.mask(j)) {
            sbufferEntry.data(byteIdx) := commitEntry.data.bits((j+1)*8-1, j*8)
            sbufferEntry.mask(byteIdx) := true.B
          }
        }

        io.sbuffer.valid := canCommit && (idx === commitPtr.value)
        io.sbuffer.bits := sbufferEntry
 
          
          // TODO ： 这里没有加入反压
        when (io.sbuffer.fire) {
          commitEntry.valid := false.B
          commitEntry.committed := true.B
          commitPtr := commitPtr + 1.U
            
            // 调试输出
            printf(p"[StoreQueueRefactored] Commit[$i] to SBuffer: sqIdx=${commitPtr}, " +
                   p"paddr=0x${Hexadecimal(commitEntry.paddr)}, data=0x${Hexadecimal(commitEntry.data.bits)}\n")
        }

      }
    }
  }
  
  // 默认sbuffer信号

  
  // ========== Flush 逻辑 ==========
  when (io.flush) {
    entries.foreach { entry =>
      when (!entry.committed) {
        entry.valid := false.B
        entry.vaddr.valid := false.B
        entry.data.valid := false.B
      }
    }
    printf(p"[StoreQueueRefactored] Flush: clearing all uncommitted operations\n")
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
