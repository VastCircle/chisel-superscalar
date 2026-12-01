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
      entry.paddr.valid := false.B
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
    val olderVec = VecInit(entries.map(_.uop.stq_ptr < forwardStqIdx))
    val matchVec = Wire(Vec(8, Vec(size, Bool())))

    class ForwardMetaSnapshot extends Bundle {
      val ptr = new stqPtr
      val dataValid = Bool()
      val byteOffset = UInt(3.W)
    }

    class ForwardCandidate extends Bundle {
      val hit = Bool()
      val ptr = new stqPtr
      val data = UInt(8.W)
      val dataValid = Bool()
      val select = UInt(size.W)
    }

    // Register the candidate bitmap and only the metadata that can change
    // the selected entry or byte lane across the response edge. Store payload
    // remains in the SQ array and is read in the response cycle.
    val f1_match_vec = Reg(Vec(8, Vec(size, Bool())))
    val f1_meta = Reg(Vec(size, new ForwardMetaSnapshot))
    val f1_load_offset = Reg(UInt(3.W))

    val forwardDataBytes = WireInit(VecInit(Seq.fill(8)(0.U(8.W))))
    val forwardMaskBytes = WireInit(VecInit(Seq.fill(8)(false.B)))
    val dataReadyBytes = WireInit(VecInit(Seq.fill(8)(false.B)))
    val readyMask = WireInit(VecInit(Seq.fill(size)(false.B)))
    val waitingStores = Wire(Vec(8, UInt(size.W)))

    dontTouch(dataReadyBytes)
    dontTouch(forwardDataBytes)
    dontTouch(forwardMaskBytes)
    dontTouch(readyMask)

    // First stage: perform address/age eligibility checks and register the
    // candidate bitmap with the age/data-valid/byte-offset metadata.
    //
    // The load is aligned before it reaches this query in the normal scalar
    // path.  Keep the physical-word compare shared and restrict all per-byte
    // arithmetic to the 4-bit in-word lane.  The previous implementation
    // formed `forwardPaddr + k.U` for every byte, which synthesized eight
    // full-width adders and put their carry chains on the DTLB -> SQ path.
    val loadWordAddr = forwardPaddr(PAddrBits - 1, 3)
    val loadByteOffset = Cat(0.U(1.W), forwardPaddr(2, 0))
    val loadBytes = MuxLookup(f0_size, 0.U(4.W))(Seq(
      0.U -> 1.U(4.W),
      1.U -> 2.U(4.W),
      2.U -> 4.U(4.W),
      3.U -> 8.U(4.W)
    ))
    val loadInWord = loadByteOffset + loadBytes <= 8.U(4.W)
    val loadByteLanes = (0 until 8).map(k => loadByteOffset + k.U(4.W))

    // These values are independent of the load byte lane, so compute them
    // once per StoreQueue entry instead of once for every byte candidate.
    val storeWordMatches = entries.map { entry =>
      entry.paddr.bits(PAddrBits - 1, 3) === loadWordAddr
    }
    val storeByteStarts = entries.map { entry =>
      Cat(0.U(1.W), entry.paddr.bits(2, 0))
    }
    val storeByteEnds = entries.zip(storeByteStarts).map { case (entry, start) =>
      start + PopCount(entry.mask)
    }

    for (k <- 0 until 8) {
      val loadLane = loadByteLanes(k)
      val loadMask = k.U(4.W) < loadBytes
      dontTouch(loadMask)

      for (((entry, idx), (storeStart, storeEnd)) <-
        entries.zipWithIndex.zip(storeByteStarts.zip(storeByteEnds))) {
        val laneOverlap = loadLane >= storeStart && loadLane < storeEnd
        val addrMatch = storeWordMatches(idx) && laneOverlap
        // Data-invalid stores must still match: the youngest one blocks older data.
        // `loadInWord` also suppresses the optimized lane compare for an
        // exceptional/cross-word query that should never be forwarded.
        matchVec(k)(idx) := addrMatch && olderVec(idx) && loadMask && loadInWord &&
          entry.valid && entry.vaddr.valid
      }
    }

    when (f0_fire) {
      f1_match_vec := matchVec
      f1_load_offset := f0_paddr(2, 0)
      for ((entry, idx) <- entries.zipWithIndex) {
        f1_meta(idx).ptr := entry.uop.stq_ptr
        f1_meta(idx).dataValid := entry.data.valid
        f1_meta(idx).byteOffset := entry.paddr.bits(2, 0)
      }
    }

    // Second stage: choose the youngest registered candidate for each byte,
    // then select its byte data and construct the response.
    for (k <- 0 until 8) {
      val loadByteAddr = f1_load_offset + k.U
      val candidates = (0 until size).map { idx =>
        val entry = entries(idx)
        val meta = f1_meta(idx)
        val storeIdx = loadByteAddr - meta.byteOffset
        val candidate = Wire(new ForwardCandidate)
        // If a slot was reused at this edge, its live data belongs to a
        // different Store than the registered candidate.
        val slotGenerationMatches = entry.uop.stq_ptr.flag === meta.ptr.flag &&
          entry.uop.stq_ptr.value === meta.ptr.value
        candidate.hit := f1_match_vec(k)(idx) && slotGenerationMatches
        candidate.ptr := meta.ptr
        candidate.data := Mux1H((0 until 8).map(byte =>
          (storeIdx === byte.U) -> entry.data.bits(8 * (byte + 1) - 1, 8 * byte)))
        candidate.dataValid := meta.dataValid
        candidate.select := (BigInt(1) << idx).U(size.W)
        candidate
      }

      val selected = ParallelOperation(candidates, (left: ForwardCandidate, right: ForwardCandidate) => {
        val takeRight = right.hit && (!left.hit || right.ptr > left.ptr)
        val result = Wire(new ForwardCandidate)
        result := Mux(takeRight, right, left)
        result.hit := left.hit || right.hit
        result
      })

      forwardDataBytes(k) := Mux(selected.hit && selected.dataValid, selected.data, 0.U)
      forwardMaskBytes(k) := selected.hit
      dataReadyBytes(k) := !selected.hit || selected.dataValid
      waitingStores(k) := Mux(selected.hit && !selected.dataValid, selected.select, 0.U)
    }

    // Carry the physical entry's one-hot selection instead of re-reading entries.
    readyMask := ParallelOR(waitingStores.toSeq).asTypeOf(readyMask)


    // 组合 64bit 数据和 8bit 掩码（按 Load 的 8B 窗口）
    val forwardData = Cat((7 to 0 by -1).map(i => forwardDataBytes(i)))
    val forwardMask = forwardMaskBytes.asUInt

    val f1_valid = RegNext(f0_fire, init = false.B)

    io.forward(i).resp.valid := f1_valid 
    io.forward(i).resp.bits.hit := f1_valid && forwardMask.orR
    io.forward(i).resp.bits.data_ready := Mux(f1_valid, dataReadyBytes, VecInit(Seq.fill(8)(false.B)))
    io.forward(i).resp.bits.data := Mux(f1_valid, forwardData, 0.U)
    io.forward(i).resp.bits.mask := Mux(f1_valid, forwardMask, 0.U)
    io.forward(i).resp.bits.stq_idx := Mux(f1_valid, PriorityEncoder(readyMask), 0.U)
    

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

  val debugControl = Wire(Vec(16, Bool()))
  debugControl(0) := headCanDrain
  debugControl(1) := headToSbuffer
  debugControl(2) := headToUncache
  debugControl(3) := io.sbuffer.valid
  debugControl(4) := io.sbuffer.ready
  debugControl(5) := io.uncache.valid
  debugControl(6) := io.uncache.ready
  debugControl(7) := io.replay.valid
  debugControl(8) := io.commit.map(_.valid).reduce(_ || _)
  debugControl(9) := io.allocate.map(_.valid).reduce(_ || _)
  debugControl(10) := io.update_addr.map(_.valid).reduce(_ || _)
  debugControl(11) := io.update_addr.map(_.ready).reduce(_ && _)
  debugControl(12) := io.update_data.map(_.valid).reduce(_ || _)
  debugControl(13) := io.update_data.map(_.ready).reduce(_ && _)
  debugControl(14) := io.redirect.valid
  debugControl(15) := !io.empty
  io.debug.control := debugControl.asUInt

  io.debug.valid := VecInit(entries.map(_.valid)).asUInt
  io.debug.committed := VecInit(entries.map(_.committed)).asUInt
  io.debug.vaddrValid := VecInit(entries.map(_.vaddr.valid)).asUInt
  io.debug.paddrValid := VecInit(entries.map(_.paddr.valid)).asUInt
  io.debug.dataValid := VecInit(entries.map(_.data.valid)).asUInt
  io.debug.allocPtr := Cat(allocPtr.flag, allocPtr.value)
  io.debug.drainPtr := Cat(commitPtr.flag, commitPtr.value)
  io.debug.headPc := Cat(
    Fill(64 - ssParams.vaddrBitsExtended, headEntry.uop.pc(ssParams.vaddrBitsExtended - 1)),
    headEntry.uop.pc
  )
  io.debug.headRobPtr := Cat(headEntry.uop.rob_ptr.flag, headEntry.uop.rob_ptr.value)
  io.debug.headStqPtr := Cat(commitPtr.flag, commitPtr.value)
  io.debug.headVaddr := headEntry.vaddr.bits
  io.debug.headPaddr := headEntry.paddr.bits
  io.debug.headData := headEntry.data.bits
  io.debug.headMask := headEntry.mask
  io.debug.dgenValid := VecInit(io.update_data.map(_.valid)).asUInt
  io.debug.dgenReady := VecInit(io.update_data.map(_.ready)).asUInt
  io.debug.dgenIndex := io.update_data.head.bits.sqIdx
  io.debug.dgenData := io.update_data.head.bits.data
        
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
    headEntry.committed := false.B
    headEntry.uncache := false.B
    headEntry.vaddr.valid := false.B
    headEntry.paddr.valid := false.B
    headEntry.data.valid := false.B
    // 推进提交指针
    commitPtr := commitPtr + 1.U
  }

  
  // ========== Flush 逻辑 ==========
  // Only speculative stores still have a live ROB age. Committed stores may
  // remain here after their ROB slot has been reused, so preserve them.
  when (io.redirect.valid) {
    allocPtr := io.redirect.bits.stqPtr

    entries.zipWithIndex.foreach { case (entry, idx) =>
      when (entry.valid && !entry.committed && entry.uop.rob_ptr.needFlush(io.redirect)) {
        entry.valid := false.B
        entry.committed := false.B
        entry.uncache := false.B
        entry.vaddr.valid := false.B
        entry.paddr.valid := false.B
        entry.data.valid := false.B
        can_replay_regs(idx) := false.B
      }
    }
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
