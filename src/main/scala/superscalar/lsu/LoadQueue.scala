package superscalar.lsu

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.backend.BackendParams
import utility._


class lqPtr(entries: Int) extends CircularQueuePtr[lqPtr](
      entries
    ) {
  def this()(implicit p: Parameters) = this(p(SSCoreParamsKey).loadQueueSize)
}

object lqPtr {
  def apply(f: Bool, v: UInt)(implicit p: Parameters): lqPtr = {
    val ptr = Wire(new lqPtr)
    ptr.flag  := f
    ptr.value := v
    ptr
  }
  def inverse(ptr: lqPtr)(implicit p: Parameters): lqPtr =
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
  val loadUncacheBuffer = Module(new LoadQueueUncacheBuffer)

  loadUncacheBuffer.io.req <> io.uncacheReq
  loadUncacheBuffer.io.writeBack <> io.uncacheWriteBack
  loadUncacheBuffer.io.uncacheReq <> io.uncache.req
  loadUncacheBuffer.io.uncacheResp <> io.uncache.resp
  loadUncacheBuffer.io.robHead := io.robHead
  loadUncacheBuffer.io.sqDrainPtr := io.fromStoreQueue.drain_ptr
  loadUncacheBuffer.io.redirect := io.redirect

  
  // 分配指针和提交指针
  val allocPtr = RegInit(lqPtr(false.B, 0.U))
  val commitPtr = RegInit(lqPtr(false.B, 0.U))
  
  // ========== dispatch 阶段分配表项 ==========
  // 计算可用空间
  val numFree = (size.U -  distanceBetween(allocPtr,commitPtr)).asTypeOf(UInt((log2Ceil(size) + 1).W))
  
  // 统计有效的分配请求数量
  val allocReqs = io.allocate.map(_.valid)
  val numRequested = PopCount(allocReqs)
  
  // 输出分配响应
  io.allocateResp.ldq_num := numFree
  io.allocateResp.ldq_idx := allocPtr
  
  // dispatch 阶段分配表项
  for (i <- 0 until ssParams.dispatchWidth) {
    
    when (io.allocate(i).valid) {
      val alloc_next = (allocPtr + PopCount(allocReqs.take(i))) 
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
  allocPtr := allocPtr + PopCount(allocReqs)
  
  // 使用握手信号：LoadUnit 的 update 请求总是可以被接受
  for (i <- 0 until backendParams.numLsuExu) {
    val cachedUpdate = io.update(i)
    cachedUpdate.ready := true.B

    when (cachedUpdate.fire) {
      val idx = cachedUpdate.bits.lqIdx
      val entry = entries(idx)
      
      when (entry.valid) {
        entry.executed := cachedUpdate.bits.success
        entry.vaddr.bits := cachedUpdate.bits.vaddr
        entry.vaddr.valid := true.B
        entry.paddr := cachedUpdate.bits.paddr
        entry.data := cachedUpdate.bits.data
        entry.need_replay := cachedUpdate.bits.need_replay
        entry.mshr_id := cachedUpdate.bits.mshr_id
        entry.replay_case := cachedUpdate.bits.replay_case
        entry.replay_stq_ptr := cachedUpdate.bits.stq_ptr

        when (cachedUpdate.bits.need_replay &&
          ((cachedUpdate.bits.replay_case === LoadReplayCauses.dataArrayConflict.U) ||
           (cachedUpdate.bits.replay_case === LoadReplayCauses.mshrBackpressure.U) ||
           (cachedUpdate.bits.replay_case === LoadReplayCauses.storeLoadConflict.U))) {
          can_replay_regs(idx) := true.B
        }
        
        // 如果执行成功，清除 RAW 检查标记和 MSHR replay 标志
        when (cachedUpdate.bits.success && !cachedUpdate.bits.need_replay) {
          entry.raw_check_valid := false.B
        }
      }
    }
  }

  loadUncacheBuffer.io.lqUpdate.ready := true.B
  when (loadUncacheBuffer.io.lqUpdate.fire) {
    val idx = loadUncacheBuffer.io.lqUpdate.bits.lqIdx
    val entry = entries(idx)

    when (entry.valid) {
      entry.executed := loadUncacheBuffer.io.lqUpdate.bits.success
      entry.vaddr.bits := loadUncacheBuffer.io.lqUpdate.bits.vaddr
      entry.vaddr.valid := true.B
      entry.paddr := loadUncacheBuffer.io.lqUpdate.bits.paddr
      entry.data := loadUncacheBuffer.io.lqUpdate.bits.data
      entry.need_replay := loadUncacheBuffer.io.lqUpdate.bits.need_replay
      entry.mshr_id := loadUncacheBuffer.io.lqUpdate.bits.mshr_id
      entry.replay_case := loadUncacheBuffer.io.lqUpdate.bits.replay_case
      entry.replay_stq_ptr := loadUncacheBuffer.io.lqUpdate.bits.stq_ptr

      when (loadUncacheBuffer.io.lqUpdate.bits.need_replay &&
        ((loadUncacheBuffer.io.lqUpdate.bits.replay_case === LoadReplayCauses.dataArrayConflict.U) ||
         (loadUncacheBuffer.io.lqUpdate.bits.replay_case === LoadReplayCauses.mshrBackpressure.U))) {
        can_replay_regs(idx) := true.B
      }

      when (loadUncacheBuffer.io.lqUpdate.bits.success && !loadUncacheBuffer.io.lqUpdate.bits.need_replay) {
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
          val selectedValid = valid0 || valid1
          val selectedUop = Wire(new MicroOp)
          when (!valid0) {
            selectedUop := uop1
          } .elsewhen (!valid1) {
            selectedUop := uop0
          } .elsewhen (!(uop1.ldq_ptr < uop0.ldq_ptr)) {
            // Keep the first candidate on an equal pointer, matching the
            // old foldLeft tie-break behavior.
            selectedUop := uop0
          } .otherwise {
            selectedUop := uop1
          }
          (selectedValid, selectedUop)
        case Seq((valid0, uop0)) =>
          (valid0, uop0)
      }.toSeq
      selectOldest(next.map(_._1), next.map(_._2))
    }
  }

  for (i <- 0 until backendParams.numLsuExu) {
    val rawCheckValid = io.raw_check(i).check.valid
    val rawCheckSqIdx = io.raw_check(i).check.bits.sqIdx
    val rawCheckPaddr = io.raw_check(i).check.bits.paddr
    val rawCheckMask = io.raw_check(i).check.bits.mask
    
    val completed = entries.map { entry =>
      (entry.valid && entry.executed && entry.paddr.valid &&
        !entry.uop.rob_ptr.needFlush(io.redirect), entry.uop, entry.paddr.bits)
    }
    val inFlight = io.rawInFlight.map { load =>
      (load.valid && !load.bits.uop.rob_ptr.needFlush(io.redirect), load.bits.uop, load.bits.paddr)
    }
    // Select full metadata, not just an LQ index: an S3 candidate has not
    // necessarily updated its LQ entry yet. Duplicate LQ/S3 hits are harmless.
    val candidates = completed ++ inFlight
    val violationVec = candidates.map { case (valid, uop, paddr) =>
      valid && (uop.stq_ptr > rawCheckSqIdx) &&
        LoadStoreConflict.byteOverlap(rawCheckPaddr, rawCheckMask, paddr, uop.mem_size)
    }
    val (hasViolation, oldest) = selectOldest(violationVec, candidates.map(_._2))

    io.raw_check(i).check.resp.violation := rawCheckValid && hasViolation
    io.raw_check(i).check.resp.ldIdx := oldest.ldq_ptr
    io.raw_check(i).check.resp.robPtr := oldest.rob_ptr
    io.raw_check(i).check.resp.ftqPtr := oldest.ftqPtr
    io.raw_check(i).check.resp.stIdx := oldest.stq_ptr
    io.raw_check(i).check.resp.pc := oldest.pc

  }
  
  // ========== 多端口提交逻辑 ==========
  for (i <- 0 until ssParams.commitWidth) {
    when (io.commit(i).valid) {
      val idx = io.commit(i).bits.lqIdx
      val entry = entries(idx)

      assert(entry.valid, "LoadQueue entry is not valid")
      
      entry.committed := true.B
      entry.valid := false.B
    }
  }


  commitPtr := commitPtr + PopCount(io.commit.map(_.valid))

  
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

  val data_ready = RegNext(RegNext(io.fromStoreQueue.data_ready))

  entries.zipWithIndex.foreach { case (entry, idx) =>
    val sqDataReady = data_ready(entry.replay_stq_ptr.value)
    val drainedPast = io.fromStoreQueue.drain_ptr > entry.replay_stq_ptr
    when (entry.valid && (entry.replay_case === LoadReplayCauses.storeDataWait.U) && (sqDataReady || drainedPast)) {
      can_replay_regs(idx) := true.B
    }
  }

  val tlbWakeup_rr = RegNext(RegNext(io.tlbWakeup))



  entries.zipWithIndex.foreach { case (entry, idx) =>
    when (entry.valid && entry.need_replay && !entry.paddr.valid &&
      (entry.replay_case === LoadReplayCauses.tlbMiss.U) &&
      tlbWakeup_rr.valid && (entry.vaddr.bits(38, 12) === tlbWakeup_rr.bits.vpn)) {
      can_replay_regs(idx) := true.B
    }
    when (entry.valid && entry.need_replay &&
      entry.replay_case === LoadReplayCauses.uncacheWait.U &&
      entry.uop.rob_ptr === io.robHead) {
      can_replay_regs(idx) := true.B
    }
  }


  // 2. 选择可以 replay 的 entry（直接检查 entry 的标志位，无需 Mux）
  val need_replay_vec = entries.zipWithIndex.map { case (e, idx) =>
    e.valid && e.need_replay && can_replay_regs(idx)
  }


  val replayIdx = PriorityEncoder(need_replay_vec)
  val replayEntry = entries(replayIdx)
  
  io.replay.valid := need_replay_vec.reduce(_ || _)
  io.replay.bits.lqIdx := replayIdx
  io.replay.bits.uop := replayEntry.uop
  io.replay.bits.vaddr := replayEntry.vaddr.bits
  io.replay.bits.paddr := replayEntry.paddr.bits
  io.replay.bits.paddr_valid := replayEntry.paddr.valid
  
  when (io.replay.fire) {
    entries(replayIdx).need_replay := false.B
    can_replay_regs(replayIdx) := false.B  // 完成 replay 后清除标志
  }
  
  // ========== Flush 逻辑 ==========
  // 只清空比分支指令年轻的条目（rob_idx > flush_robIdx）
  when (io.redirect.valid) {
    allocPtr := io.redirect.bits.ldqPtr 
    entries.zipWithIndex.foreach { case (entry, idx) =>
      when (entry.uop.rob_ptr.needFlush(io.redirect)) {
        entry.valid := false.B
      }
    }
    // printf(p"[LoadQueueRefactored] Flush: clearing instructions younger than robIdx=${io.flush_robIdx}\n")
  }

  when (io.debugSnapshot) {
    printf(
      p"  LQ alloc=${allocPtr.flag}${allocPtr.value} commit=${commitPtr.flag}${commitPtr.value} " +
      p"replay_valid=${io.replay.valid} replay_idx=${io.replay.bits.lqIdx}\n"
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
