package superscalar.lsu

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.backend.BackendParams
import superscalar.backend.exu.MemoryRequest
import utility._
import freechips.rocketchip.rocket.M_XWR


class StqPtr(entries: Int) extends CircularQueuePtr[StqPtr](
      entries
    ) {
  def this()(implicit p: Parameters) = this(p(SSCoreParamsKey).storeQueueSize)
}

object StqPtr {
  def apply(f: Bool, v: UInt)(implicit p: Parameters): StqPtr = {
    val ptr = Wire(new StqPtr)
    ptr.flag  := f
    ptr.value := v
    ptr
  }
  def inverse(ptr: StqPtr)(implicit p: Parameters): StqPtr =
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

  val alloc_ptr = RegInit(StqPtr(false.B, 0.U))
  val commit_ptr = RegInit(StqPtr(false.B, 0.U))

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

  io.to_load_queue.data_ready := entries.map(_.data.valid)
  io.to_load_queue.drain_ptr := commit_ptr

  // ========== 多表项分配逻辑 ==========

  // 计算可用空间
  val num_free = (size.U -  distanceBetween(alloc_ptr,commit_ptr)).asTypeOf(UInt((log2Ceil(size) + 1).W))
  // 统计有效的分配请求数量
  val alloc_reqs = io.allocate.map(_.valid)
  val num_requested = PopCount(alloc_reqs)


  // 输出分配响应
  io.allocate_resp.stq_num := num_free
  io.allocate_resp.stq_ptr := alloc_ptr
  io.empty := !entries.map(_.valid).reduce(_ || _)

  dontTouch(io.allocate_resp)

  // 执行分配
  for (i <- 0 until ssParams.dispatchWidth) {

    when (io.allocate(i).valid) {
      val allocated_ptr = (alloc_ptr + PopCount(alloc_reqs.take(i)))
      val entry = entries(allocated_ptr.value)

      val new_entry = WireInit(0.U.asTypeOf(new StoreQueueEntry))
      new_entry.uop := io.allocate(i).bits
      new_entry.valid := true.B
      entry := new_entry
      can_replay_regs(allocated_ptr.value) := false.B
      // 调试输出
      // printf(p"[StoreQueueRefactored] Allocate[$i]: sqIdx=${allocIdx}, vaddr=0x${Hexadecimal(io.allocate(i).bits.vaddr.bits)}\n")
    }
  }

  // 更新分配指针
  alloc_ptr := (alloc_ptr + num_requested)

  // ========== 地址更新逻辑 ==========
  for (i <- 0 until backendParams.numLsuExu) {

    io.update_addr(i).ready := true.B

    when (io.update_addr(i).fire) {
      val idx = io.update_addr(i).bits.stq_idx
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
    when (io.tlb_wakeup.valid && entry.valid && !entry.paddr.valid && entry.vaddr.valid &&
      (entry.vaddr.bits(38, 12) === io.tlb_wakeup.bits.vpn)) {
      can_replay_regs(idx) := true.B
    }
  }

  val need_replay_vec = entries.zipWithIndex.map { case (entry, idx) =>
    entry.valid && !entry.paddr.valid && can_replay_regs(idx) && entry.vaddr.valid
  }

  val replay_idx = PriorityEncoder(need_replay_vec)
  val replay_entry = entries(replay_idx)

  io.replay.valid := need_replay_vec.reduce(_ || _)
  io.replay.bits.uop := replay_entry.uop
  io.replay.bits.vaddr := replay_entry.vaddr.bits
  io.replay.bits.paddr := replay_entry.paddr.bits
  io.replay.bits.data := replay_entry.data.bits
  io.replay.bits.paddr_valid := replay_entry.paddr.valid






  // ========== 数据更新逻辑 ==========
  // 使用握手信号：StoreQueue 总是准备好接收数据更新（无背压）
  for (i <- 0 until backendParams.numLsuExu) {
    // StoreQueue 总是准备好接收数据更新
    io.update_data(i).ready := true.B

    when (io.update_data(i).fire) {
      val idx = io.update_data(i).bits.stq_idx
      val entry = entries(idx)

      when (entry.valid) {
        entry.data.bits := io.update_data(i).bits.data
        entry.data.valid := true.B

      }
    }
  }

  // ========== Store-to-Load 前递逻辑 ==========

  // 字节级地址重叠检查函数
  def byteOverlap(store_paddr: UInt, store_mask: UInt,
                  load_paddr: UInt, load_size: UInt): Bool = {
    val cacheLineAddrBits = 6  // 64B cache line 粒度
    val cache_line_match = store_paddr(pAddrBits-1, cacheLineAddrBits) === load_paddr(pAddrBits-1, cacheLineAddrBits)

    // 计算字节范围（64B 行内偏移）
    val store_start = store_paddr(5, 0)
    val store_end = store_start + PopCount(store_mask)
    val load_start = load_paddr(5, 0)
    val load_end = load_start + (1.U << load_size)  // loadSize: 0->1, 1->2, 2->4, 3->8

    val byte_overlap = !((store_end <= load_start) || (load_end <= store_start))

    cache_line_match && byte_overlap

  }

  def byteOverlap(store_paddr: UInt, store_mask: UInt,
                  load_paddr: UInt): Bool = {

    // 这样比较加法器的位宽明显小一点
    // 计算字节范围（64B 行内偏移）
    val addr_match = store_paddr(pAddrBits-1, 3) === load_paddr(pAddrBits-1, 3)
    val store_start = store_paddr(2, 0)
    val store_end = store_start + PopCount(store_mask)
    val load_addr = load_paddr(2, 0)

    val byte_overlap  = load_addr >= store_start && load_addr < store_end
    addr_match && byte_overlap
  }



  for (i <- 0 until backendParams.numLsuExu) {
    // 默认 ready：不背压
    io.forward(i).req.ready := true.B

    // 仅在 req.fire 时做一次查询，下一拍返回（与 SBuffer 对齐的 1-cycle latency）
    val f0_fire = io.forward(i).req.fire
    val f0_vaddr = io.forward(i).req.bits.vaddr
    val f0_paddr = io.forward(i).req.bits.paddr
    val f0_size  = io.forward(i).req.bits.size
    val f0_stq_ptr = io.forward(i).req.bits.stq_ptr

    val forward_vaddr = f0_vaddr
    val forward_paddr = f0_paddr
    val forward_size  = f0_size
    val forward_stq_ptr = f0_stq_ptr

    // ========== 1) 找出所有“地址重叠且比该 Load 老”的 Store ==========
    val older_vec = VecInit(entries.map(_.uop.stq_ptr < forward_stq_ptr))
    val match_vec = Wire(Vec(8, Vec(size, Bool())))

    class ForwardMetaSnapshot extends Bundle {
      val ptr = new StqPtr
      val data_valid = Bool()
      val byte_offset = UInt(3.W)
    }

    class ForwardCandidate extends Bundle {
      val hit = Bool()
      val ptr = new StqPtr
      val data = UInt(8.W)
      val data_valid = Bool()
      val select = UInt(size.W)
    }

    // Register the candidate bitmap and only the metadata that can change
    // the selected entry or byte lane across the response edge. Store payload
    // remains in the SQ array and is read in the response cycle.
    val f1_match_vec = Reg(Vec(8, Vec(size, Bool())))
    val f1_meta = Reg(Vec(size, new ForwardMetaSnapshot))
    val f1_load_offset = Reg(UInt(3.W))

    val forward_data_bytes = WireInit(VecInit(Seq.fill(8)(0.U(8.W))))
    val forward_mask_bytes = WireInit(VecInit(Seq.fill(8)(false.B)))
    val data_ready_bytes = WireInit(VecInit(Seq.fill(8)(false.B)))
    val ready_mask = WireInit(VecInit(Seq.fill(size)(false.B)))
    val waiting_stores = Wire(Vec(8, UInt(size.W)))

    dontTouch(data_ready_bytes)
    dontTouch(forward_data_bytes)
    dontTouch(forward_mask_bytes)
    dontTouch(ready_mask)

    // First stage: perform address/age eligibility checks and register the
    // candidate bitmap with the age/data-valid/byte-offset metadata.
    //
    // The load is aligned before it reaches this query in the normal scalar
    // path.  Keep the physical-word compare shared and restrict all per-byte
    // arithmetic to the 4-bit in-word lane.  The previous implementation
    // formed `forwardPaddr + k.U` for every byte, which synthesized eight
    // full-width adders and put their carry chains on the DTLB -> SQ path.
    val load_word_addr = forward_paddr(pAddrBits - 1, 3)
    val load_byte_offset = Cat(0.U(1.W), forward_paddr(2, 0))
    val load_bytes = MuxLookup(f0_size, 0.U(4.W))(Seq(
      0.U -> 1.U(4.W),
      1.U -> 2.U(4.W),
      2.U -> 4.U(4.W),
      3.U -> 8.U(4.W)
    ))
    val load_in_word = load_byte_offset + load_bytes <= 8.U(4.W)
    val load_byte_lanes = (0 until 8).map(k => load_byte_offset + k.U(4.W))

    // These values are independent of the load byte lane, so compute them
    // once per StoreQueue entry instead of once for every byte candidate.
    val store_word_matches = entries.map { entry =>
      entry.paddr.bits(pAddrBits - 1, 3) === load_word_addr
    }
    val store_byte_starts = entries.map { entry =>
      Cat(0.U(1.W), entry.paddr.bits(2, 0))
    }
    val store_byte_ends = entries.zip(store_byte_starts).map { case (entry, start) =>
      start + PopCount(entry.mask)
    }

    for (k <- 0 until 8) {
      val load_lane = load_byte_lanes(k)
      val load_mask = k.U(4.W) < load_bytes
      dontTouch(load_mask)

      for (((entry, idx), (store_start, store_end)) <-
        entries.zipWithIndex.zip(store_byte_starts.zip(store_byte_ends))) {
        val lane_overlap = load_lane >= store_start && load_lane < store_end
        val addr_match = store_word_matches(idx) && lane_overlap
        // Data-invalid stores must still match: the youngest one blocks older data.
        // `loadInWord` also suppresses the optimized lane compare for an
        // exceptional/cross-word query that should never be forwarded.
        match_vec(k)(idx) := addr_match && older_vec(idx) && load_mask && load_in_word &&
          entry.valid && entry.vaddr.valid
      }
    }

    when (f0_fire) {
      f1_match_vec := match_vec
      f1_load_offset := f0_paddr(2, 0)
      for ((entry, idx) <- entries.zipWithIndex) {
        f1_meta(idx).ptr := entry.uop.stq_ptr
        f1_meta(idx).data_valid := entry.data.valid
        f1_meta(idx).byte_offset := entry.paddr.bits(2, 0)
      }
    }

    // Second stage: choose the youngest registered candidate for each byte,
    // then select its byte data and construct the response.
    for (k <- 0 until 8) {
      val load_byte_addr = f1_load_offset + k.U
      val candidates = (0 until size).map { idx =>
        val entry = entries(idx)
        val meta = f1_meta(idx)
        val store_idx = load_byte_addr - meta.byte_offset
        val candidate = Wire(new ForwardCandidate)
        // If a slot was reused at this edge, its live data belongs to a
        // different Store than the registered candidate.
        val slot_generation_matches = entry.uop.stq_ptr.flag === meta.ptr.flag &&
          entry.uop.stq_ptr.value === meta.ptr.value
        candidate.hit := f1_match_vec(k)(idx) && slot_generation_matches
        candidate.ptr := meta.ptr
        candidate.data := Mux1H((0 until 8).map(byte =>
          (store_idx === byte.U) -> entry.data.bits(8 * (byte + 1) - 1, 8 * byte)))
        candidate.data_valid := meta.data_valid
        candidate.select := (BigInt(1) << idx).U(size.W)
        candidate
      }

      val selected = ParallelOperation(candidates, (left: ForwardCandidate, right: ForwardCandidate) => {
        val take_right = right.hit && (!left.hit || right.ptr > left.ptr)
        val result = Wire(new ForwardCandidate)
        result := Mux(take_right, right, left)
        result.hit := left.hit || right.hit
        result
      })

      forward_data_bytes(k) := Mux(selected.hit && selected.data_valid, selected.data, 0.U)
      forward_mask_bytes(k) := selected.hit
      data_ready_bytes(k) := !selected.hit || selected.data_valid
      waiting_stores(k) := Mux(selected.hit && !selected.data_valid, selected.select, 0.U)
    }

    // Carry the physical entry's one-hot selection instead of re-reading entries.
    ready_mask := ParallelOR(waiting_stores.toSeq).asTypeOf(ready_mask)


    // 组合 64bit 数据和 8bit 掩码（按 Load 的 8B 窗口）
    val forward_data = Cat((7 to 0 by -1).map(i => forward_data_bytes(i)))
    val forward_mask = forward_mask_bytes.asUInt

    val f1_valid = RegNext(f0_fire, init = false.B)

    io.forward(i).resp.valid := f1_valid
    io.forward(i).resp.bits.hit := f1_valid && forward_mask.orR
    io.forward(i).resp.bits.data_ready := Mux(f1_valid, data_ready_bytes, VecInit(Seq.fill(8)(false.B)))
    io.forward(i).resp.bits.data := Mux(f1_valid, forward_data, 0.U)
    io.forward(i).resp.bits.mask := Mux(f1_valid, forward_mask, 0.U)
    io.forward(i).resp.bits.stq_idx := Mux(f1_valid, PriorityEncoder(ready_mask), 0.U)


  }

  // ========== 提交解耦：ROB 标记 committed，SQ 按序 drain 到 SBuffer ==========

  // Step A: ROB commit 仅负责置位 entry.committed（不直接推动 commitPtr）
  for (i <- 0 until ssParams.commitWidth) {
    when (io.commit(i).valid) {
      val idx = io.commit(i).bits.stq_idx
      when (entries(idx).valid) {
        entries(idx).committed := true.B
      }
    }
  }

  // Step B: SQ 自己按 program order（commitPtr）向 SBuffer 提交
  val head_entry = entries(commit_ptr.value)
  val head_can_drain = head_entry.valid && head_entry.committed && head_entry.vaddr.valid && head_entry.data.valid
  val head_to_sbuffer = head_can_drain && !head_entry.uncache
  val head_to_uncache = head_can_drain && head_entry.uncache

  val debug_control = Wire(Vec(16, Bool()))
  debug_control(0) := head_can_drain
  debug_control(1) := head_to_sbuffer
  debug_control(2) := head_to_uncache
  debug_control(3) := io.sbuffer.valid
  debug_control(4) := io.sbuffer.ready
  debug_control(5) := io.uncache.valid
  debug_control(6) := io.uncache.ready
  debug_control(7) := io.replay.valid
  debug_control(8) := io.commit.map(_.valid).reduce(_ || _)
  debug_control(9) := io.allocate.map(_.valid).reduce(_ || _)
  debug_control(10) := io.update_addr.map(_.valid).reduce(_ || _)
  debug_control(11) := io.update_addr.map(_.ready).reduce(_ && _)
  debug_control(12) := io.update_data.map(_.valid).reduce(_ || _)
  debug_control(13) := io.update_data.map(_.ready).reduce(_ && _)
  debug_control(14) := io.redirect.valid
  debug_control(15) := !io.empty
  io.debug.control := debug_control.asUInt

  io.debug.valid := VecInit(entries.map(_.valid)).asUInt
  io.debug.committed := VecInit(entries.map(_.committed)).asUInt
  io.debug.vaddr_valid := VecInit(entries.map(_.vaddr.valid)).asUInt
  io.debug.paddr_valid := VecInit(entries.map(_.paddr.valid)).asUInt
  io.debug.data_valid := VecInit(entries.map(_.data.valid)).asUInt
  io.debug.alloc_ptr := Cat(alloc_ptr.flag, alloc_ptr.value)
  io.debug.drain_ptr := Cat(commit_ptr.flag, commit_ptr.value)
  io.debug.head_pc := Cat(
    Fill(64 - ssParams.vaddrBitsExtended, head_entry.uop.pc(ssParams.vaddrBitsExtended - 1)),
    head_entry.uop.pc
  )
  io.debug.head_rob_ptr := Cat(head_entry.uop.rob_ptr.flag, head_entry.uop.rob_ptr.value)
  io.debug.head_stq_ptr := Cat(commit_ptr.flag, commit_ptr.value)
  io.debug.head_vaddr := head_entry.vaddr.bits
  io.debug.head_paddr := head_entry.paddr.bits
  io.debug.head_data := head_entry.data.bits
  io.debug.head_mask := head_entry.mask
  io.debug.dgen_valid := VecInit(io.update_data.map(_.valid)).asUInt
  io.debug.dgen_ready := VecInit(io.update_data.map(_.ready)).asUInt
  io.debug.dgen_index := io.update_data.head.bits.stq_idx
  io.debug.dgen_data := io.update_data.head.bits.data

  // 构造 SBuffer enq 请求（仅当 headCanDrain 时有效）
  val sbuffer_entry = WireInit(0.U.asTypeOf(new SBufferEnqReq))
  when (head_can_drain) {
    sbuffer_entry.vaddr := head_entry.vaddr.bits
    sbuffer_entry.paddr := head_entry.paddr.bits
    sbuffer_entry.data  := head_entry.data.bits
    sbuffer_entry.mask  := head_entry.mask
  }

  // SBuffer 是单端口：每周期最多 drain 1 条
  io.sbuffer.valid := head_to_sbuffer
  io.sbuffer.bits := sbuffer_entry

  io.uncache.valid := head_to_uncache
  io.uncache.bits.cmd := M_XWR
  io.uncache.bits.paddr := head_entry.paddr.bits
  io.uncache.bits.size := head_entry.uop.mem_size
  io.uncache.bits.data := head_entry.data.bits
  io.uncache.bits.mask := head_entry.mask


  when (io.sbuffer.fire || io.uncache.fire) {
    // 释放队头 entry
    head_entry.valid := false.B
    head_entry.committed := false.B
    head_entry.uncache := false.B
    head_entry.vaddr.valid := false.B
    head_entry.paddr.valid := false.B
    head_entry.data.valid := false.B
    // 推进提交指针
    commit_ptr := commit_ptr + 1.U
  }


  // ========== Flush 逻辑 ==========
  // Only speculative stores still have a live ROB age. Committed stores may
  // remain here after their ROB slot has been reused, so preserve them.
  when (io.redirect.valid) {
    alloc_ptr := io.redirect.bits.stq_ptr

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

  when (io.debug_snapshot) {
    printf(
      p"  SQ alloc=${alloc_ptr.flag}${alloc_ptr.value} commit=${commit_ptr.flag}${commit_ptr.value} " +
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
  val perf_alloc_count = RegInit(0.U(32.W))
  val perf_commit_count = RegInit(0.U(32.W))

  // when (numAllocated > 0.U) {
  //   perfAllocCount := perfAllocCount + numAllocated
  // }

  when (io.sbuffer.fire || io.uncache.fire) {
    perf_commit_count := perf_commit_count + 1.U
  }

  when (io.replay.fire) {
    can_replay_regs(replay_idx) := false.B
  }

  // 周期性输出性能统计
  val perf_cycle_counter = RegInit(0.U(32.W))
  perf_cycle_counter := perf_cycle_counter + 1.U

  when (perf_cycle_counter === 10000.U) {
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
