package superscalar.backend.rename

import chisel3._
import chisel3.util._
import superscalar.common._
import utility.HasCircularQueuePtrHelper
import chisel3.util.log2Ceil
import utility.{CircularShift, ParallelPriorityEncoder}
import utility.CircularQueuePtr
import org.chipsalliance.cde.config.Parameters
import superscalar.RedirectBundle
import superscalar.backend.rob.RobPtr

//
class FreeListReq()(implicit p: Parameters) extends SSBundle {
    val ldst = UInt(log2Ceil(ssParams.numLregs).W)
}

class FreeListResp()(implicit p: Parameters) extends SSBundle {
    val pdst = UInt(log2Ceil(ssParams.numPregs).W)
}

class FreeListPtr(entries: Int) extends CircularQueuePtr[FreeListPtr](
      entries
    ) {
  def this()(implicit p: Parameters) = this(p(SSCoreParamsKey).numPregs - p(SSCoreParamsKey).numLregs)
}

object FreeListPtr {
  def apply(f: Bool, v: UInt)(implicit p: Parameters): FreeListPtr = {
    val ptr = Wire(new FreeListPtr)
    ptr.flag  := f
    ptr.value := v
    ptr
  }
  def inverse(ptr: FreeListPtr)(implicit p: Parameters): FreeListPtr =
    apply(!ptr.flag, ptr.value)
}


// freelist 是一个向量, 存储空闲的物理寄存器编号
// 头指针用于分配，尾指针用于回收
// freelist 应该是有ready 信号的 ， 需要保证能够申请
// 还是设置单独指令的握手信号,比统一握手要快一点
// 确保valid 确保valid 信号如果成功握手了，下一个cycle 就会拉低,这样不会重复分配
// freeList没有准备好的情况,就是有valid 信号 ， 但是发现物理寄存器不够

class FreeList(implicit p: Parameters) extends SSModule with HasCircularQueuePtrHelper  {

    val io = IO(Flipped(new ToFreeListIO))


    val freeListSize = ssParams.numPregs - ssParams.numLregs

    // 前numLreg 个已经分配出去了，freelist存储剩余的物理寄存器
    val free_list = RegInit(VecInit(Seq.tabulate(freeListSize)( i => (i + ssParams.numLregs).U(log2Ceil(ssParams.numPregs).W) )))

    // 头指针：用于分配物理寄存器（读取）
    val head_ptr = RegInit(FreeListPtr(false.B, 0.U))
    // 头指针的独热码
    val head_ptr_oh = RegInit(1.U(freeListSize.W))
    // 架构头指针：用于异常恢复
    val arch_head_ptr = RegInit(FreeListPtr(false.B, 0.U))

    val headPtrOHShift = CircularShift(head_ptr_oh)
    // may shift [0, RenameWidth] steps
    // 生成renameWidth+1个独热码，对应不同的分配数量
    // +1是因为可能一个都不分配(0)到全部分配(renameWidth)
    val head_ptr_oh_vec = VecInit.tabulate(ssParams.renameWidth + 1)(headPtrOHShift.left)

    // 尾指针：用于回收物理寄存器（写入）
    val tail_ptr = RegInit(FreeListPtr(true.B, 0.U)) // 上一周期的尾指针,要让它比head快一轮,要不然就是空的

    // ========== 快照机制 ==========
    // 分支预测快照：保存 headPtr 和 headPtrOH 的状态
    val snapshot_head_ptr = RegInit(VecInit(Seq.fill(ssParams.renameSnapshotNum)(
      FreeListPtr(false.B, 0.U)
    )))



    val snapshot_rob_ptr = RegInit(VecInit(Seq.fill(ssParams.renameSnapshotNum)(
      0.U.asTypeOf(new RobPtr)
    )))

    val enq_ptr,deq_ptr = RegInit(SnapshotPtr(false.B,0.U))


    // Redirect support
    // redirect_reg 用于延迟一个周期，以便在下一个周期使用恢复的指针
    val redirect_reg = RegNext(io.redirect.valid, false.B)
    val redirected_head_ptr = Wire(new FreeListPtr)
    val redirected_head_ptr_oh = Wire(UInt(freeListSize.W))

    //
    // 1. 回收已提交指令的旧物理寄存器 (free committed instructions' old_pdest)
    //

    // 回收旧的物理寄存器
    // 提交的时候回收
    // val commit_valids = io.commit.map(_.valid)
    val free_valids = io.commit.map(c => c.valid && c.bits.rf_wen && c.bits.ldst =/= 0.U && !c.bits.is_walk)

    val num_freed = PopCount(free_valids)
    val arch_head_ptr_after_commit = arch_head_ptr + num_freed

    for (i <- 0 until ssParams.commitWidth) {
      val offset = if (i == 0) 0.U else PopCount(free_valids.take(i))
      val enq_ptr = tail_ptr + offset

      // 将释放的物理寄存器写入freelist
      when (free_valids(i)) {
        free_list(enq_ptr.value) := io.commit(i).bits.old_pdst
      }
    }

    // 更新尾指针
    tail_ptr := tail_ptr + num_freed

    // 更新架构头指针
    arch_head_ptr := arch_head_ptr_after_commit




    // 没有bypass 的情况，因为在valid的时候就没有考虑commit 新加入的物理寄存器
    //
    // 2. 为rename阶段的指令分配新的物理寄存器
    //
    // 空闲寄存器的数量
    val free_reg_cnt = Wire(UInt()) // 空闲寄存器数量
    // 只有当空闲寄存器数量 >= RenameWidth时才能分配
    // 使用RegNext以获得更好的时序
    // io.canAllocate := RegNext(freeRegCnt >= ssParams.renameWidth.U, init = false.B)

 // 请求物理寄存器
    val phy_reg_candidates = VecInit(head_ptr_oh_vec.map(sel => Mux1H(sel, free_list)))
    val allocate_req = io.req.map(_.valid)


    val phyRegCandidateIdxWidth = log2Ceil(ssParams.renameWidth + 1)

    // take(i) 就是返回前 i-1 个, PopCount 那就是前i - 1个有多少个valid
    for(i <- 0 until ssParams.renameWidth) {
      // 根据前面有多少个分配请求，选择对应的候选寄存器
      val candidate_idx = WireDefault(0.U(phyRegCandidateIdxWidth.W))
      candidate_idx := PopCount(allocate_req.take(i))
      io.resp(i).pdst := phy_reg_candidates(candidate_idx)
    }

    //
    // 3. 更新架构头指针（commit时）
    //
    // val doCommit = io.commitValid.reduce(_ || _)
    // val numArchAllocate = PopCount(io.commitValid)
    // val archHeadPtrNew = archHeadPtr + numArchAllocate
    // val archHeadPtrNext = Mux(doCommit, archHeadPtrNew, archHeadPtr)
    // archHeadPtr := archHeadPtrNext

    //
    // 4. 更新推测头指针（allocate时）
    //
    // val isWalkAlloc = io.walk && io.doAllocate
    // val isNormalAlloc = io.canAllocate && io.doAllocate
    // val isAllocate = isWalkAlloc || isNormalAlloc
    // val numAllocate = Mux(io.walk, PopCount(io.walkReq), PopCount(io.allocateReq))


    // TODO: 需不需要来一个大的ready ,现在这样没有办法体现是否是由于空闲寄存器不够导致的

    val num_allocate = PopCount(allocate_req) // 这一个cycle 申请的数量

    val req_fires = io.req.map(_.fire)

    val alloc_fires = VecInit.fill(ssParams.renameWidth)(false.B)

    alloc_fires.zipWithIndex.foreach{case (a,i) =>
      a := Mux(io.commit(i).bits.is_walk,
           io.commit(i).valid && io.commit(i).bits.rf_wen && io.commit(i).bits.ldst =/= 0.U,req_fires(i))}

    dontTouch(alloc_fires)



    // val headPtrAllocate = Mux(redirect_reg, redirectedHeadPtr, headPtr + PopCount(req_fires))
    // val headPtrOHAllocate = Mux(redirect_reg, redirectedHeadPtrOH, headPtrOHVec(PopCount(req_fires)))
    val head_ptr_allocate = head_ptr + PopCount(alloc_fires)
    val head_ptr_oh_allocate = head_ptr_oh_vec(PopCount(alloc_fires))

    // Request lane i only when the earlier valid lanes leave a free register.
    // Keep ready independent of this lane's valid so Rename can safely gate
    // the Decoupled transfer without introducing a combinational self-loop.
    val req_readys = io.req.zipWithIndex.map { case (_, i) =>
      PopCount(io.req.take(i).map(_.valid)) < free_reg_cnt
    }

    // io.req.map(_.ready := req_readys(_))
    io.req.zipWithIndex.map{ case(req, index)=> req.ready := req_readys(index)}

    // ========== 快照机制 ==========
    // 当分支指令进入 Rename 时保存快照

    val snapshot_fires = io.snapshot_req.map{req => req.fire}

    val valid_entries =ssParams.renameSnapshotNum.U -  distanceBetween(enq_ptr, deq_ptr)

    val req_valids_num = (0 until ssParams.renameWidth).map{i => PopCount(io.snapshot_req.take(i).map{req => req.valid})}

    dontTouch(valid_entries)

    io.snapshot_req.zipWithIndex.foreach{case (req,i) => req.ready := valid_entries > req_valids_num(i)}

    for (i <- 0 until ssParams.renameWidth) {
      val idx = enq_ptr + PopCount(snapshot_fires.take(i))
      when(snapshot_fires(i)) {
        snapshot_head_ptr(idx.value) := head_ptr + PopCount(allocate_req.take(i+1))
        snapshot_rob_ptr(idx.value) := io.snapshot_req(i).bits.rob_ptr
      }
    }


    enq_ptr := enq_ptr + PopCount(snapshot_fires)

    // The ROB owner bit marks only branches that allocated a checkpoint.
    val retired_snapshot_count = PopCount(io.commit.map { req =>
      req.valid && req.bits.has_snapshot && !req.bits.is_walk
    })


    if (ssParams.enableSnapshot) {
      deq_ptr := deq_ptr + retired_snapshot_count
    }

    val redirect_rob_ptr = io.redirect.bits.rob_ptr
    val snapshot_match = VecInit((0 until ssParams.renameSnapshotNum).map { i =>
      val idx = deq_ptr + i.U
      val snapshot_rob_ptr_before_redirect = redirect_rob_ptr > snapshot_rob_ptr(idx.value) &&
        redirect_rob_ptr.value =/= snapshot_rob_ptr(idx.value).value
      val redirect_keeps_snapshot = snapshot_rob_ptr_before_redirect ||
        (!io.redirect.bits.flush_itself && redirect_rob_ptr === snapshot_rob_ptr(idx.value))
      redirect_keeps_snapshot && idx < enq_ptr
    })
    val has_snapshot = snapshot_match.asUInt.orR
    val newest_match_offset = PriorityEncoder(VecInit(snapshot_match.reverse).asUInt)
    val matched_snapshot_idx = Wire(UInt(log2Ceil(ssParams.renameSnapshotNum).W))
    matched_snapshot_idx := (ssParams.renameSnapshotNum - 1).U - newest_match_offset
    val matched_snapshot_ring_ptr = deq_ptr + matched_snapshot_idx
    val matched_snapshot_rob_ptr = snapshot_rob_ptr(matched_snapshot_ring_ptr.value)
    val exact_snapshot = has_snapshot && !io.redirect.bits.flush_itself &&
      matched_snapshot_rob_ptr === redirect_rob_ptr

    io.snapshot_resp.valid := io.redirect.valid && has_snapshot
    io.snapshot_resp.rob_ptr := redirect_rob_ptr
    io.snapshot_resp.checkpoint_ptr := Mux(
      has_snapshot,
      matched_snapshot_rob_ptr,
      0.U.asTypeOf(new RobPtr)
    )
    io.snapshot_resp.exact_match := io.redirect.valid && exact_snapshot

    // 当出现 redirect 的时候，恢复快照
    when(io.redirect.valid) {
      when(has_snapshot) {
        redirected_head_ptr := snapshot_head_ptr(matched_snapshot_ring_ptr.value)
        redirected_head_ptr_oh := snapshot_head_ptr(matched_snapshot_ring_ptr.value).toOH
        head_ptr := redirected_head_ptr
        head_ptr_oh := redirected_head_ptr_oh
        enq_ptr := matched_snapshot_ring_ptr + 1.U
      }.otherwise {
        // 如果没有匹配的快照，恢复到架构头指针（fallback）
        redirected_head_ptr := arch_head_ptr_after_commit
        redirected_head_ptr_oh := arch_head_ptr_after_commit.toOH
        head_ptr := redirected_head_ptr
        head_ptr_oh := redirected_head_ptr_oh
        enq_ptr := deq_ptr
      }
    }.otherwise {
      // 没有 redirect 时，使用架构头指针（不应该发生，但作为 fallback）
      redirected_head_ptr := arch_head_ptr_after_commit
      redirected_head_ptr_oh := arch_head_ptr_after_commit.toOH
      head_ptr := head_ptr_allocate
      head_ptr_oh := head_ptr_oh_allocate

    }

    superscalar.perf.PerformanceAnalysis.observe("rename_snapshot_freelist", Seq(
      "used_slots" -> distanceBetween(enq_ptr, deq_ptr),
      "full_cycles" -> (valid_entries === 0.U).asUInt,
      "captures" -> PopCount(snapshot_fires),
      "retired" -> retired_snapshot_count,
      "redirect_uses_snapshot" -> (io.redirect.valid && has_snapshot).asUInt,
      "redirect_exact_snapshot" -> (io.redirect.valid && exact_snapshot).asUInt,
      "redirect_no_snapshot" -> (io.redirect.valid && !has_snapshot).asUInt
    ))


    // val headPtrNext = Mux(isAllocate, headPtrAllocate, headPtr)


    // 计算空闲寄存器数量
    // 回滚的时候，释放rob 那边新分配的物理寄存器
    // freeRegCnt := Mux(isWalkAlloc && !lastCycleRedirect, distanceBetween(tailPtr, headPtr) - PopCount(io.walkReq),
    //               Mux(isNormalAlloc,                     distanceBetween(tailPtr, headPtr) - PopCount(io.allocateReq),
    //                                                      distanceBetween(tailPtr, headPtr)))




    // 减去握手的数量
    // freeRegCnt := distanceBetween(tailPtr, headPtr) - PopCount(req_fires)
    free_reg_cnt := distanceBetween(tail_ptr, head_ptr)



    // for(i <- 0 until freeListSize) {

    //   val flags = (0 until freeListSize).map {j =>
    //     val idx  = headPtr + j.U
    //     freeList(idx.value) === i.U && idx < tailPtr
    //   }


    //   assert(PopCount(flags) <= 1.U, s"FreeList should have at most one entry for each physical register $i" )

    // }

    // assert(tailPtr > headPtr, "Tail pointer should be less than head pointer")



    // 优先级: (1) exception and flushPipe; (2) walking; (3) mis-prediction; (4) normal dequeue
    // val realDoAllocate = !io.redirect && isAllocate
    // headPtr := Mux(realDoAllocate, headPtrAllocate, headPtr)
    // headPtrOH := Mux(realDoAllocate, headPtrOHAllocate, headPtrOH)

    // 调试：freelist应该总是满的（从架构角度）
    // assert(!isFull(tailPtr, archHeadPtr), "FreeList should always be full from architectural perspective")
}
