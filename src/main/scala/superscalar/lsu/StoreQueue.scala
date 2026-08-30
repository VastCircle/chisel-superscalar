package superscalar.lsu

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.backend.BackendParams
import superscalar.backend.exu.MemoryRequest
import utility._
import freechips.rocketchip.rocket.M_XWR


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
  val can_replay_regs = RegInit(VecInit.fill(size)(false.B))
  
  // 分配指针和提交指针

  val allocPtr = RegInit(stqPtr(false.B, 0.U))
  val commitPtr = RegInit(stqPtr(false.B, 0.U))
  
  // 初始化所有条目为无效
  when (reset.asBool) {
    entries.foreach { entry =>
      entry.valid := false.B
      entry.committed := false.B
      entry.uncache := false.B
      entry.vaddr.valid := false.B
      entry.data.valid := false.B
    }
  }

  io.toLoadQueue.data_ready := entries.map(_.data.valid)
  io.toLoadQueue.drain_ptr := commitPtr
  
  // ========== 多表项分配逻辑 ==========
  
  // 计算可用空间
  val numFree = (size.U -  distanceBetween(allocPtr,commitPtr)).asTypeOf(UInt((log2Ceil(size) + 1).W))
  // 统计有效的分配请求数量
  val allocReqs = io.allocate.map(_.valid)
  val numRequested = PopCount(allocReqs)
  
  
  // 输出分配响应
  io.allocateResp.stq_num := numFree
  io.allocateResp.stq_idx := allocPtr
  io.empty := !entries.map(_.valid).reduce(_ || _)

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
      can_replay_regs(allocIdx.value) := false.B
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
        entry.vaddr.bits := io.update_addr(i).bits.vaddr
        entry.vaddr.valid := true.B
        entry.paddr := io.update_addr(i).bits.paddr
        entry.mask := io.update_addr(i).bits.mask
        entry.uncache := io.update_addr(i).bits.uncache
      }
    }
  }


  entries.zipWithIndex.foreach { case (entry, idx) =>
    when (io.tlbWakeup.valid && entry.valid && !entry.paddr.valid && entry.vaddr.valid &&
      (entry.vaddr.bits(38, 12) === io.tlbWakeup.bits.vpn)) {
      can_replay_regs(idx) := true.B
    }
  }

  val need_replay_vec = entries.zipWithIndex.map { case (entry, idx) =>
    entry.valid && !entry.paddr.valid && can_replay_regs(idx) && entry.vaddr.valid
  }

  val replayIdx = PriorityEncoder(need_replay_vec)
  val replayEntry = entries(replayIdx)

  io.replay.valid := need_replay_vec.reduce(_ || _)
  io.replay.bits.uop := replayEntry.uop
  io.replay.bits.vaddr := replayEntry.vaddr.bits
  io.replay.bits.paddr := replayEntry.paddr.bits
  io.replay.bits.data := replayEntry.data.bits
  io.replay.bits.paddr_valid := replayEntry.paddr.valid

    



  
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
        
      }
    }
  }
  
  // ========== Store-to-Load 前递逻辑 ==========
  
  // 字节级地址重叠检查函数
  def byteOverlap(storePaddr: UInt, storeMask: UInt, 
                  loadPaddr: UInt, loadSize: UInt): Bool = {
    val cacheLineAddrBits = 6  // 64B cache line 粒度
    val cacheLineMatch = storePaddr(PAddrBits-1, cacheLineAddrBits) === loadPaddr(PAddrBits-1, cacheLineAddrBits)
    
    // 计算字节范围（64B 行内偏移）
    val storeStart = storePaddr(5, 0)
    val storeEnd = storeStart + PopCount(storeMask)
    val loadStart = loadPaddr(5, 0)
    val loadEnd = loadStart + (1.U << loadSize)  // loadSize: 0->1, 1->2, 2->4, 3->8
    
    val byteOverlap = !((storeEnd <= loadStart) || (loadEnd <= storeStart))
    
    cacheLineMatch && byteOverlap

  }

  def byteOverlap(storePaddr: UInt, storeMask: UInt, 
                  loadPaddr: UInt): Bool = {
    
    // 这样比较加法器的位宽明显小一点
    // 计算字节范围（64B 行内偏移）
    val addrMatch = storePaddr(PAddrBits-1, 3) === loadPaddr(PAddrBits-1, 3)
    val storeStart = storePaddr(2, 0)
    val storeEnd = storeStart + PopCount(storeMask)
    val loadAddr = loadPaddr(2, 0)

    val byteOverlap  = loadAddr >= storeStart && loadAddr < storeEnd
    addrMatch && byteOverlap
  }


  
  for (i <- 0 until backendParams.numLsuExu) {
    // 默认 ready：不背压
    io.forward(i).req.ready := true.B

    // 仅在 req.fire 时做一次查询，下一拍返回（与 SBuffer 对齐的 1-cycle latency）
    val f0_fire = io.forward(i).req.fire
    val f0_vaddr = io.forward(i).req.bits.vaddr
    val f0_paddr = io.forward(i).req.bits.paddr
    val f0_size  = io.forward(i).req.bits.size
    val f0_stqIdx = io.forward(i).req.bits.stqIdx

    val forwardVaddr = f0_vaddr
    val forwardPaddr = f0_paddr
    val forwardSize  = f0_size
    val forwardStqIdx = f0_stqIdx
    
    // ========== 1) 找出所有“地址重叠且比该 Load 老”的 Store ==========
    val olderVec       = WireInit(VecInit(Seq.fill(size)(false.B)))
    val dataValidVec   = WireInit(VecInit(Seq.fill(size)(false.B)))

    for ((entry, idx) <- entries.zipWithIndex) {
      val entryIdx = idx.U

      val entryStqIdx = entry.uop.stq_ptr
      val isOlder = entryStqIdx < forwardStqIdx

      olderVec(idx)     := isOlder
      dataValidVec(idx) := entry.data.valid

    }


    val loadByteOffset = forwardPaddr(2, 0) // Load 起始字节偏移（8B 内）

    val forwardDataBytes = WireInit(VecInit(Seq.fill(8)(0.U(8.W))))
    val forwardMaskBytes = WireInit(VecInit(Seq.fill(8)(false.B)))
    val dataReadyBytes = WireInit(VecInit(Seq.fill(8)(false.B)))
    val forwardHits = WireInit(VecInit(Seq.fill(8)(false.B)))
    val readyMask = WireInit(VecInit(Seq.fill(size)(false.B)))

    dontTouch(dataReadyBytes)
    dontTouch(forwardDataBytes)
    dontTouch(forwardMaskBytes)
    dontTouch(forwardHits)
    dontTouch(readyMask)

    // 对每个字节 k，选出“最近的老 Store”提供的数据
    for (k <- 0 until 8) {

      val loadByteAddr = forwardPaddr(2, 0) + k.U // Load 第 k 个字节的地址（8B 内）
      val loadAddr = forwardPaddr + k.U
      val loadMask = k.U < (1.U << f0_size)

      dontTouch(loadMask)

      // 
      val (final_stq_ptr, final_hit) = entries.zipWithIndex.foldLeft((stqPtr(false.B, 0.U), false.B)) { case ((bestPtr, hit), (entry, idx)) =>


        val addrMatch = byteOverlap(entry.paddr.bits, entry.mask, loadAddr)
        val baseCanUse = addrMatch && olderVec(idx)  && loadMask && entry.valid && entry.vaddr.valid


        dontTouch(addrMatch)
        dontTouch(baseCanUse)

        val storeByteOffset = entry.paddr.bits(2, 0)

        val storeIdx = loadByteAddr - storeByteOffset
        val temp_ptr = WireInit(bestPtr)

        when (baseCanUse) {

          val entryStqIdx = entry.uop.stq_ptr
          when(!hit) {
            temp_ptr := entryStqIdx
            // 从该 Store 的 64 位数据中提取对应字节
            val byteData = Mux1H((0 until 8).map(i => (storeIdx === i.U) -> entry.data.bits(8*(i+1)-1, 8*i)))

            forwardDataBytes(k) := byteData
            forwardMaskBytes(k) := true.B

          }.elsewhen ((entryStqIdx > bestPtr)) {
            temp_ptr := entryStqIdx

            // 从该 Store 的 64 位数据中提取对应字节
            val byteData = Mux1H((0 until 8).map(i => (storeIdx === i.U) -> entry.data.bits(8*(i+1)-1, 8*i)))

            forwardDataBytes(k) := byteData
            forwardMaskBytes(k) := true.B
          }
        }

        (temp_ptr,hit | baseCanUse)
    }

    dontTouch(final_stq_ptr)

     dataReadyBytes(k) := !loadMask || entries(final_stq_ptr.value).data.valid || !final_hit // 最后的那个data没有valid 直接就让load_replay
     // 理论上，只要前面有地址匹配上，就认为命中了
     forwardHits(k) := final_hit
     when (final_hit) {
       readyMask(final_stq_ptr.value) := !entries(final_stq_ptr.value).data.valid 
     }

  }


    val hasOlderAddrMatchNoData = !dataReadyBytes.asUInt.andR

    // 任意字节被前递覆盖
    val hasForwardByte = forwardMaskBytes.asUInt.orR

    // 组合 64bit 数据和 8bit 掩码（按 Load 的 8B 窗口）
    val forwardData = Cat((7 to 0 by -1).map(i => forwardDataBytes(i)))
    val forwardMask = forwardMaskBytes.asUInt

    val f1_valid = RegNext(f0_fire, init = false.B)
    val f1_hit   = RegNext(forwardHits.asUInt.orR && f0_fire, init = false.B)
    // 只要存在老的地址匹配但数据未就绪的 store，就认为 data_ready=0
    val f1_data_ready = RegNext(dataReadyBytes, init = VecInit(Seq.fill(8)(false.B)))
    val f1_data = RegNext(forwardData, init = 0.U)
    
    val f1_mask = RegNext(forwardMask, init = 0.U)
    val f1_ready_mask = RegNext(readyMask, init = VecInit(Seq.fill(size)(false.B)))

    io.forward(i).resp.valid := f1_valid 
    io.forward(i).resp.bits.hit := f1_hit
    io.forward(i).resp.bits.data_ready := f1_data_ready
    io.forward(i).resp.bits.data := f1_data
    io.forward(i).resp.bits.mask := f1_mask
    io.forward(i).resp.bits.stq_idx := PriorityEncoder(f1_ready_mask)
    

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
  val headToSbuffer = headCanDrain && !headEntry.uncache
  val headToUncache = headCanDrain && headEntry.uncache
        
  // 构造 SBuffer enq 请求（仅当 headCanDrain 时有效）
  val sbufferEntry = WireInit(0.U.asTypeOf(new SBufferEnqReq))
  when (headCanDrain) {
    sbufferEntry.vaddr := headEntry.vaddr.bits
    sbufferEntry.paddr := headEntry.paddr.bits
    sbufferEntry.data  := headEntry.data.bits
    sbufferEntry.mask  := headEntry.mask
  }

  // SBuffer 是单端口：每周期最多 drain 1 条
  io.sbuffer.valid := headToSbuffer
  io.sbuffer.bits := sbufferEntry

  io.uncache.valid := headToUncache
  io.uncache.bits.cmd := M_XWR
  io.uncache.bits.paddr := headEntry.paddr.bits
  io.uncache.bits.size := headEntry.uop.mem_size
  io.uncache.bits.data := headEntry.data.bits
  io.uncache.bits.mask := headEntry.mask

 
  when (io.sbuffer.fire || io.uncache.fire) {
    // 释放队头 entry
    headEntry.valid := false.B
    headEntry.uncache := false.B
    headEntry.vaddr.valid := false.B
    headEntry.paddr.valid := false.B
    headEntry.data.valid := false.B
    // 推进提交指针
    commitPtr := commitPtr + 1.U
  }

  
  // ========== Flush 逻辑 ==========
  // 只清空比分支指令年轻的条目（rob_idx > flush_robIdx）
  when (io.redirect.valid) {
    allocPtr := io.redirect.bits.stqPtr

    entries.zipWithIndex.foreach { case (entry, idx) =>
      when (entry.uop.rob_ptr.needFlush(io.redirect)) {
        entry.valid := false.B
        can_replay_regs(idx) := false.B
      }
    }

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

  when (io.debugSnapshot) {
    printf(
      p"  SQ alloc=${allocPtr.flag}${allocPtr.value} commit=${commitPtr.flag}${commitPtr.value} " +
      p"replay_valid=${io.replay.valid}\n"
    )
    for (i <- 0 until size) {
      val entry = entries(i)
      when (entry.valid) {
        printf(
          p"  SQ[$i] pc=0x${Hexadecimal(entry.uop.pc)} comm=${entry.committed} uncache=${entry.uncache} " +
          p"pvalid=${entry.paddr.valid} dvalid=${entry.data.valid} canReplay=${can_replay_regs(i)} " +
          p"paddr=0x${Hexadecimal(entry.paddr.bits)}\n"
        )
      }
    }
  }
  
  // ========== 性能计数器 ==========
  val perfAllocCount = RegInit(0.U(32.W))
  val perfCommitCount = RegInit(0.U(32.W))
  
  // when (numAllocated > 0.U) {
  //   perfAllocCount := perfAllocCount + numAllocated
  // }
  
  when (io.sbuffer.fire || io.uncache.fire) {
    perfCommitCount := perfCommitCount + 1.U
  }

  when (io.replay.fire) {
    can_replay_regs(replayIdx) := false.B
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
