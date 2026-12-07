package superscalar.lsu

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.backend.BackendParams
import utility._


class LdqPtr(entries: Int) extends CircularQueuePtr[LdqPtr](
      entries
    ) {
  def this()(implicit p: Parameters) = this(p(SSCoreParamsKey).loadQueueSize)
}

object LdqPtr {
  def apply(f: Bool, v: UInt)(implicit p: Parameters): LdqPtr = {
    val ptr = Wire(new LdqPtr)
    ptr.flag  := f
    ptr.value := v
    ptr
  }
  def inverse(ptr: LdqPtr)(implicit p: Parameters): LdqPtr =
    apply(!ptr.flag, ptr.value)
}

/**
 * LoadQueue - Load 队列
 *
 * 相比原版LoadQueue的改进：
 * - 支持每周期分配多个表项（最多dispatchWidth个）
 * - 支持多个更新端口（来自多个LoadUnit）
 * - 支持多个RAW检查端口（来自多个StoreUnit）
 * - 支持多个提交端口（来自ROB）
 *
 */
class LoadQueue(size: Int)(implicit p: Parameters) extends SSModule with HasCircularQueuePtrHelper {
  val io = IO(new LoadQueueIO)

  private val backendParams = BackendParams()
  private val dcacheParams = dcache.NonBlockingDCacheParams()

  // LoadQueue 存储
  val entries = RegInit(VecInit.fill(size)(0.U.asTypeOf(new LoadQueueEntry)))

  val can_replay_regs = RegInit(VecInit.fill(size)(false.B))
  val load_uncache_buffer = Module(new LoadQueueUncacheBuffer)

  load_uncache_buffer.io.req <> io.uncache_reqs
  load_uncache_buffer.io.write_back <> io.uncache_write_back
  load_uncache_buffer.io.uncache_req <> io.uncache.req
  load_uncache_buffer.io.uncache_resp <> io.uncache.resp
  load_uncache_buffer.io.rob_head := io.rob_head
  load_uncache_buffer.io.sq_drain_ptr := io.from_store_queue.drain_ptr
  load_uncache_buffer.io.redirect := io.redirect


  // 分配指针和提交指针
  val alloc_ptr = RegInit(LdqPtr(false.B, 0.U))
  val commit_ptr = RegInit(LdqPtr(false.B, 0.U))

  // ========== dispatch 阶段分配表项 ==========
  // 计算可用空间
  val num_free = (size.U -  distanceBetween(alloc_ptr,commit_ptr)).asTypeOf(UInt((log2Ceil(size) + 1).W))

  // 统计有效的分配请求数量
  val alloc_reqs = io.allocate.map(_.valid)
  val num_requested = PopCount(alloc_reqs)

  // 输出分配响应
  io.allocate_resp.ldq_num := num_free
  io.allocate_resp.ldq_ptr := alloc_ptr

  // dispatch 阶段分配表项
  for (i <- 0 until ssParams.dispatchWidth) {

    when (io.allocate(i).valid) {
      val alloc_next = (alloc_ptr + PopCount(alloc_reqs.take(i)))
      val entry = entries(alloc_next.value)

      val new_entry = WireInit(0.U.asTypeOf(new LoadQueueEntry))
      new_entry.uop := io.allocate(i).bits
      new_entry.valid := true.B
      new_entry.raw_check_valid := true.B
      new_entry.mshr_can_replay := false.B  // 新分配时，MSHR 还未 ready
      entry := new_entry

      can_replay_regs(alloc_next.value) := false.B  // 完成 replay 后清除标志
    }
  }

  // 更新分配指针
  alloc_ptr := alloc_ptr + PopCount(alloc_reqs)

  // 使用握手信号：LoadUnit 的 update 请求总是可以被接受
  for (i <- 0 until backendParams.numLsuExu) {
    val cached_update = io.update(i)
    cached_update.ready := true.B

    when (cached_update.fire) {
      val idx = cached_update.bits.lq_idx
      val entry = entries(idx)

      when (entry.valid) {
        entry.executed := cached_update.bits.success
        entry.vaddr.bits := cached_update.bits.vaddr
        entry.vaddr.valid := true.B
        entry.paddr := cached_update.bits.paddr
        entry.data := cached_update.bits.data
        entry.need_replay := cached_update.bits.need_replay
        entry.mshr_id := cached_update.bits.mshr_id
        entry.replay_case := cached_update.bits.replay_case
        entry.replay_stq_ptr := cached_update.bits.stq_ptr

        when (cached_update.bits.need_replay &&
          ((cached_update.bits.replay_case === LoadReplayCauses.dataArrayConflict.U) ||
           (cached_update.bits.replay_case === LoadReplayCauses.mshrBackpressure.U) ||
           (cached_update.bits.replay_case === LoadReplayCauses.storeLoadConflict.U))) {
          can_replay_regs(idx) := true.B
        }

        // 如果执行成功，清除 RAW 检查标记和 MSHR replay 标志
        when (cached_update.bits.success && !cached_update.bits.need_replay) {
          entry.raw_check_valid := false.B
        }
      }
    }
  }

  load_uncache_buffer.io.lq_update.ready := true.B
  when (load_uncache_buffer.io.lq_update.fire) {
    val idx = load_uncache_buffer.io.lq_update.bits.lq_idx
    val entry = entries(idx)

    when (entry.valid) {
      entry.executed := load_uncache_buffer.io.lq_update.bits.success
      entry.vaddr.bits := load_uncache_buffer.io.lq_update.bits.vaddr
      entry.vaddr.valid := true.B
      entry.paddr := load_uncache_buffer.io.lq_update.bits.paddr
      entry.data := load_uncache_buffer.io.lq_update.bits.data
      entry.need_replay := load_uncache_buffer.io.lq_update.bits.need_replay
      entry.mshr_id := load_uncache_buffer.io.lq_update.bits.mshr_id
      entry.replay_case := load_uncache_buffer.io.lq_update.bits.replay_case
      entry.replay_stq_ptr := load_uncache_buffer.io.lq_update.bits.stq_ptr

      when (load_uncache_buffer.io.lq_update.bits.need_replay &&
        ((load_uncache_buffer.io.lq_update.bits.replay_case === LoadReplayCauses.dataArrayConflict.U) ||
         (load_uncache_buffer.io.lq_update.bits.replay_case === LoadReplayCauses.mshrBackpressure.U))) {
        can_replay_regs(idx) := true.B
      }

      when (load_uncache_buffer.io.lq_update.bits.success && !load_uncache_buffer.io.lq_update.bits.need_replay) {
        entry.raw_check_valid := false.B
      }
    }
  }


  // ========== 多端口 RAW 违例检测逻辑 ==========
  // Select one oldest candidate with a balanced combinational tree. The
  // previous foldLeft made every candidate depend on the selected result of
  // the preceding candidate, creating a linear age/mux chain.
  def selectOldest(valids: Seq[Bool], uops: Seq[MicroOp]): (Bool, MicroOp) = {
    require(valids.nonEmpty && valids.length == uops.length)
    if (valids.length == 1) {
      (valids.head, uops.head)
    } else {
      val next = valids.zip(uops).grouped(2).map {
        case Seq((valid0, uop0), (valid1, uop1)) =>
          val selected_valid = valid0 || valid1
          val selected_uop = Wire(new MicroOp)
          when (!valid0) {
            selected_uop := uop1
          } .elsewhen (!valid1) {
            selected_uop := uop0
          } .elsewhen (!(uop1.ldq_ptr < uop0.ldq_ptr)) {
            // Keep the first candidate on an equal pointer, matching the
            // old foldLeft tie-break behavior.
            selected_uop := uop0
          } .otherwise {
            selected_uop := uop1
          }
          (selected_valid, selected_uop)
        case Seq((valid0, uop0)) =>
          (valid0, uop0)
      }.toSeq
      selectOldest(next.map(_._1), next.map(_._2))
    }
  }

  for (i <- 0 until backendParams.numLsuExu) {
    val raw_check_valid = io.raw_check(i).check.valid
    val raw_check_stq_ptr = io.raw_check(i).check.bits.stq_ptr
    val raw_check_paddr = io.raw_check(i).check.bits.paddr
    val raw_check_mask = io.raw_check(i).check.bits.mask

    val completed = entries.map { entry =>
      (entry.valid && entry.executed && entry.paddr.valid &&
        !entry.uop.rob_ptr.needFlush(io.redirect), entry.uop, entry.paddr.bits)
    }
    val in_flight = io.raw_in_flight.map { load =>
      (load.valid && !load.bits.uop.rob_ptr.needFlush(io.redirect), load.bits.uop, load.bits.paddr)
    }
    // Select full metadata, not just an LQ index: an S3 candidate has not
    // necessarily updated its LQ entry yet. Duplicate LQ/S3 hits are harmless.
    val candidates = completed ++ in_flight
    val violation_vec = candidates.map { case (valid, uop, paddr) =>
      valid && (uop.stq_ptr > raw_check_stq_ptr) &&
        LoadStoreConflict.byteOverlap(raw_check_paddr, raw_check_mask, paddr, uop.mem_size)
    }
    val (has_violation, oldest) = selectOldest(violation_vec, candidates.map(_._2))

    io.raw_check(i).check.resp.violation := raw_check_valid && has_violation
    io.raw_check(i).check.resp.ldq_ptr := oldest.ldq_ptr
    io.raw_check(i).check.resp.rob_ptr := oldest.rob_ptr
    io.raw_check(i).check.resp.ftq_ptr := oldest.ftq_ptr
    io.raw_check(i).check.resp.stq_ptr := oldest.stq_ptr
    io.raw_check(i).check.resp.pc := oldest.pc

  }

  // ========== 多端口提交逻辑 ==========
  for (i <- 0 until ssParams.commitWidth) {
    when (io.commit(i).valid) {
      val idx = io.commit(i).bits.lq_idx
      val entry = entries(idx)

      assert(entry.valid, "LoadQueue entry is not valid")

      entry.committed := true.B
      entry.valid := false.B
    }
  }


  commit_ptr := commit_ptr + PopCount(io.commit.map(_.valid))


  // ========== 重发逻辑 ==========
  // 1. 当 MSHR 完成 refill 时，设置所有使用该 MSHR 的 entry 的 mshr_can_replay 标志
  io.mshr_ready.zipWithIndex.foreach { case (ready, mshrIdx) =>
    when (ready) {
      // 找到所有使用该 MSHR 且需要 replay 的 entry，设置它们的 mshr_can_replay
      entries.zipWithIndex.foreach { case (entry, idx) =>

        when (entry.valid &&
          (entry.replay_case === LoadReplayCauses.mshrRefill.U) &&
          (entry.mshr_id === mshrIdx.U)) {
          can_replay_regs(idx) := true.B
        }
      }
    }
  }

  val data_ready = RegNext(RegNext(io.from_store_queue.data_ready))

  entries.zipWithIndex.foreach { case (entry, idx) =>
    val sq_data_ready = data_ready(entry.replay_stq_ptr.value)
    val drained_past = io.from_store_queue.drain_ptr > entry.replay_stq_ptr
    when (entry.valid && (entry.replay_case === LoadReplayCauses.storeDataWait.U) && (sq_data_ready || drained_past)) {
      can_replay_regs(idx) := true.B
    }
  }

  val tlb_wakeup_rr = RegNext(RegNext(io.tlb_wakeup))



  entries.zipWithIndex.foreach { case (entry, idx) =>
    when (entry.valid && entry.need_replay && !entry.paddr.valid &&
      (entry.replay_case === LoadReplayCauses.tlbMiss.U) &&
      tlb_wakeup_rr.valid && (entry.vaddr.bits(38, 12) === tlb_wakeup_rr.bits.vpn)) {
      can_replay_regs(idx) := true.B
    }
    when (entry.valid && entry.need_replay &&
      entry.replay_case === LoadReplayCauses.uncacheWait.U &&
      entry.uop.rob_ptr === io.rob_head) {
      can_replay_regs(idx) := true.B
    }
  }


  // 2. 选择可以 replay 的 entry（直接检查 entry 的标志位，无需 Mux）
  val need_replay_vec = entries.zipWithIndex.map { case (e, idx) =>
    e.valid && e.need_replay && can_replay_regs(idx)
  }


  val replay_idx = PriorityEncoder(need_replay_vec)
  val replay_entry = entries(replay_idx)

  io.replay.valid := need_replay_vec.reduce(_ || _)
  io.replay.bits.lq_idx := replay_idx
  io.replay.bits.uop := replay_entry.uop
  io.replay.bits.vaddr := replay_entry.vaddr.bits
  io.replay.bits.paddr := replay_entry.paddr.bits
  io.replay.bits.paddr_valid := replay_entry.paddr.valid

  when (io.replay.fire) {
    entries(replay_idx).need_replay := false.B
    can_replay_regs(replay_idx) := false.B  // 完成 replay 后清除标志
  }

  // ========== Flush 逻辑 ==========
  // 只清空比分支指令年轻的条目（rob_idx > flush_robIdx）
  when (io.redirect.valid) {
    alloc_ptr := io.redirect.bits.ldq_ptr
    entries.zipWithIndex.foreach { case (entry, idx) =>
      when (entry.uop.rob_ptr.needFlush(io.redirect)) {
        entry.valid := false.B
      }
    }
    // printf(p"[LoadQueueRefactored] Flush: clearing instructions younger than robIdx=${io.flush_robIdx}\n")
  }

  when (io.debug_snapshot) {
    printf(
      p"  LQ alloc=${alloc_ptr.flag}${alloc_ptr.value} commit=${commit_ptr.flag}${commit_ptr.value} " +
      p"replay_valid=${io.replay.valid} replay_idx=${io.replay.bits.lq_idx}\n"
    )
    for (i <- 0 until size) {
      val entry = entries(i)
      when (entry.valid) {
        printf(
          p"  LQ[$i] pc=0x${Hexadecimal(entry.uop.pc)} exec=${entry.executed} comm=${entry.committed} " +
          p"needReplay=${entry.need_replay} canReplay=${can_replay_regs(i)} case=${entry.replay_case} " +
          p"mshr=${entry.mshr_id} pvalid=${entry.paddr.valid} paddr=0x${Hexadecimal(entry.paddr.bits)} " +
          p"stq=${entry.replay_stq_ptr.flag}${entry.replay_stq_ptr.value}\n"
        )
      }
    }
  }

  // ========== 性能计数器 ==========
  // val perfAllocCount = RegInit(0.U(32.W))
  // val perfCommitCount = RegInit(0.U(32.W))

  // when (numAllocated > 0.U) {
  //   perfAllocCount := perfAllocCount + numAllocated
  // }

  // val numCommits = PopCount(io.commit.map(_.valid))
  // when (numCommits > 0.U) {
  //   perfCommitCount := perfCommitCount + numCommits
  // }
  // 周期性输出性能统计
  // val perfCycleCounter = RegInit(0.U(32.W))
  // perfCycleCounter := perfCycleCounter + 1.U

  // when (perfCycleCounter === 10000.U) {
  //   printf(p"[LoadQueueRefactored Performance] Allocations: ${perfAllocCount}, Commits: ${perfCommitCount}, " +
  //          p"Occupancy: ${allocPtr.value - commitPtr.value}/${size}\n")
  //   perfCycleCounter := 0.U
  // }
}

object LoadQueue {
  def apply(size: Int)(implicit p: Parameters): LoadQueue = {
    Module(new LoadQueue(size))
  }
}
