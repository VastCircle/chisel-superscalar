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
  io.allocateResp.ldq_idx := allocPtr.value
  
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
    }
  }
  
  // 更新分配指针
  allocPtr := allocPtr + PopCount(allocReqs)
  
  // 使用握手信号：LoadUnit 的 update 请求总是可以被接受
  for (i <- 0 until backendParams.numLsuExu) {
    // LoadQueue 总是准备好接收更新（无背压）
    io.update(i).ready := true.B
    
    when (io.update(i).fire) {
      val idx = io.update(i).bits.lqIdx
      val entry = entries(idx)
      
      when (entry.valid) {
        entry.executed := io.update(i).bits.success
        entry.paddr := io.update(i).bits.paddr
        entry.data := io.update(i).bits.data
        entry.need_replay := io.update(i).bits.need_replay
        entry.mshr_id := io.update(i).bits.mshr_id
        
        // 如果执行成功，清除 RAW 检查标记和 MSHR replay 标志
        when (io.update(i).bits.success && !io.update(i).bits.need_replay) {
          entry.raw_check_valid := false.B
        }
      }
    }
  }
  
  // ========== 多端口 RAW 违例检测逻辑 ==========
  for (i <- 0 until backendParams.numLsuExu) {
    val rawCheckValid = io.raw_check(i).check.valid
    val rawCheckSqIdx = io.raw_check(i).check.bits.sqIdx
    val rawCheckPaddr = io.raw_check(i).check.bits.paddr
    
    // 查找所有满足条件的 Load
    val violations = entries.zipWithIndex.map { case (entry, idx) =>
      val isValid = entry.valid && entry.executed
      val isYounger = entry.uop.sqIdx > rawCheckSqIdx
      val addrMatch = (entry.paddr.bits(PAddrBits-1, 6) === rawCheckPaddr(PAddrBits-1, 6))
      
      isValid && isYounger && addrMatch
    }
    
    val hasViolation = violations.reduce(_ || _)
    val violationIdx = PriorityEncoder(violations)
    
    io.raw_check(i).check.resp.violation := rawCheckValid && hasViolation
    io.raw_check(i).check.resp.lqIdx := violationIdx
    
    // 调试输出
    when (rawCheckValid && hasViolation) {
      printf(p"[LoadQueueRefactored] RAW Violation[$i]: sqIdx=${rawCheckSqIdx}, lqIdx=${violationIdx}, " +
             p"paddr=0x${Hexadecimal(rawCheckPaddr)}\n")
    }
  }
  
  // ========== 多端口提交逻辑 ==========
  for (i <- 0 until ssParams.commitWidth) {
    when (io.commit(i).valid) {
      val idx = io.commit(i).bits.lqIdx
      val entry = entries(idx)
      
      when (entry.valid) {
        entry.committed := true.B
        entry.valid := false.B
        
        // 更新提交指针（只在提交头部时更新）
        when (idx === commitPtr.value) {
          commitPtr := commitPtr + 1.U
        }

      }
    }
  }
  
  // ========== 重发逻辑 ==========
  // 方案 B：直接在 entry 中设置 mshr_can_replay 标志，避免全局 mshrs_refill_ready 数组
  // 优势：replay 选择时不需要 Mux，只需要简单的 AND；清空逻辑更简单
  
  // 1. 当 MSHR 完成 refill 时，设置所有使用该 MSHR 的 entry 的 mshr_can_replay 标志
  io.mshr_ready.zipWithIndex.foreach { case (ready, mshrIdx) =>
    when (ready) {
      // 找到所有使用该 MSHR 且需要 replay 的 entry，设置它们的 mshr_can_replay
      entries.zipWithIndex.foreach { case (entry, idx) =>
        when (entry.valid && entry.need_replay && (entry.mshr_id === mshrIdx.U)) {
          can_replay_regs(idx) := true.B
        }
      }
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
  io.replay.bits.addr := replayEntry.paddr.bits // TODO : 现在一直是paddr
  io.replay.bits.is_paddr := replayEntry.paddr.valid
  
  when (io.replay.fire) {
    entries(replayIdx).need_replay := false.B
    can_replay_regs(replayIdx) := false.B  // 完成 replay 后清除标志
  }
  
  // ========== Flush 逻辑 ==========
  // 只清空比分支指令年轻的条目（rob_idx > flush_robIdx）
  when (io.redirect.valid) {
    entries.zipWithIndex.foreach { case (entry, idx) =>
      when (!entry.committed) {
        // 判断当前条目的 rob_idx 是否比分支指令年轻
        val entryRobIdx = entry.uop.rob_ptr
        val isYounger = entryRobIdx > io.redirect.bits.robPtr
        when(isYounger) {
          entry.valid := false.B
          entry.allocated := false.B
          entry.executed := false.B
          entry.need_replay := false.B
          can_replay_regs(idx) := false.B
          entry.raw_check_valid := false.B
        }
      }
    }
    // printf(p"[LoadQueueRefactored] Flush: clearing instructions younger than robIdx=${io.flush_robIdx}\n")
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
