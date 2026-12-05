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

    val io = IO(Flipped(new toFreeListIO))
    

    val freeListSize = ssParams.numPregs - ssParams.numLregs

    // 前numLreg 个已经分配出去了，freelist存储剩余的物理寄存器
    val freeList = RegInit(VecInit(Seq.tabulate(freeListSize)( i => (i + ssParams.numLregs).U(log2Ceil(ssParams.numPregs).W) )))
    
    // 头指针：用于分配物理寄存器（读取）
    val headPtr = RegInit(FreeListPtr(false.B, 0.U)) 
    // 头指针的独热码
    val headPtrOH = RegInit(1.U(freeListSize.W))
    // 架构头指针：用于异常恢复
    val archHeadPtr = RegInit(FreeListPtr(false.B, 0.U))
    
    val headPtrOHShift = CircularShift(headPtrOH)
    // may shift [0, RenameWidth] steps
    // 生成renameWidth+1个独热码，对应不同的分配数量
    // +1是因为可能一个都不分配(0)到全部分配(renameWidth)
    val headPtrOHVec = VecInit.tabulate(ssParams.renameWidth + 1)(headPtrOHShift.left)

    // 尾指针：用于回收物理寄存器（写入）
    val tailPtr = RegInit(FreeListPtr(true.B, 0.U)) // 上一周期的尾指针,要让它比head快一轮,要不然就是空的
    
    // ========== 快照机制 ==========
    // 分支预测快照：保存 headPtr 和 headPtrOH 的状态
    val snapshotHeadPtr = RegInit(VecInit(Seq.fill(ssParams.renameSnapshotNum)(
      FreeListPtr(false.B, 0.U)
    )))



    val snapshotRobPtr = RegInit(VecInit(Seq.fill(ssParams.renameSnapshotNum)(
      0.U.asTypeOf(new RobPtr)
    )))

    val enqPtr,deqPtr = RegInit(SnapshotPtr(false.B,0.U))

    
    // Redirect support
    // redirect_reg 用于延迟一个周期，以便在下一个周期使用恢复的指针
    val redirect_reg = RegNext(io.redirect.valid, false.B)
    val redirectedHeadPtr = Wire(new FreeListPtr)
    val redirectedHeadPtrOH = Wire(UInt(freeListSize.W))

    //
    // 1. 回收已提交指令的旧物理寄存器 (free committed instructions' old_pdest)
    //

    // 回收旧的物理寄存器
    // 提交的时候回收
    // val commit_valids = io.commit.map(_.valid)
    val free_valids = io.commit.map(c => c.valid && c.bits.rfWen && c.bits.ldst =/= 0.U && !c.bits.is_walk)

    val numFreed = PopCount(free_valids)
    val archHeadPtrAfterCommit = archHeadPtr + numFreed

    for (i <- 0 until ssParams.commitWidth) {
      val offset = if (i == 0) 0.U else PopCount(free_valids.take(i))
      val enqPtr = tailPtr + offset

      // 将释放的物理寄存器写入freelist
      when (free_valids(i)) {
        freeList(enqPtr.value) := io.commit(i).bits.old_pdst
      }
    }

    // 更新尾指针
    tailPtr := tailPtr + numFreed

    // 更新架构头指针
    archHeadPtr := archHeadPtrAfterCommit




    // 没有bypass 的情况，因为在valid的时候就没有考虑commit 新加入的物理寄存器
    //
    // 2. 为rename阶段的指令分配新的物理寄存器
    //
    // 空闲寄存器的数量
    val freeRegCnt = Wire(UInt()) // 空闲寄存器数量
    // 只有当空闲寄存器数量 >= RenameWidth时才能分配
    // 使用RegNext以获得更好的时序
    // io.canAllocate := RegNext(freeRegCnt >= ssParams.renameWidth.U, init = false.B)

 // 请求物理寄存器
    val phyRegCandidates = VecInit(headPtrOHVec.map(sel => Mux1H(sel, freeList)))
    val allocateReq = io.req.map(_.valid)


    val phyRegCandidateIdxWidth = log2Ceil(ssParams.renameWidth + 1)

    // take(i) 就是返回前 i-1 个, PopCount 那就是前i - 1个有多少个valid
    for(i <- 0 until ssParams.renameWidth) {
      // 根据前面有多少个分配请求，选择对应的候选寄存器
      val candidateIdx = WireDefault(0.U(phyRegCandidateIdxWidth.W))
      candidateIdx := PopCount(allocateReq.take(i))
      io.resp(i).pdst := phyRegCandidates(candidateIdx)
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

    val numAllocate = PopCount(allocateReq) // 这一个cycle 申请的数量

    val req_fires = io.req.map(_.fire)

    val alloc_fires = VecInit.fill(ssParams.renameWidth)(false.B)

    alloc_fires.zipWithIndex.foreach{case (a,i) => 
      a := Mux(io.commit(i).bits.is_walk,
           io.commit(i).valid && io.commit(i).bits.rfWen && io.commit(i).bits.ldst =/= 0.U,req_fires(i))}
    
    dontTouch(alloc_fires)



    // val headPtrAllocate = Mux(redirect_reg, redirectedHeadPtr, headPtr + PopCount(req_fires))
    // val headPtrOHAllocate = Mux(redirect_reg, redirectedHeadPtrOH, headPtrOHVec(PopCount(req_fires)))
    val headPtrAllocate = headPtr + PopCount(alloc_fires)
    val headPtrOHAllocate = headPtrOHVec(PopCount(alloc_fires))

    // Request lane i only when the earlier valid lanes leave a free register.
    // Keep ready independent of this lane's valid so Rename can safely gate
    // the Decoupled transfer without introducing a combinational self-loop.
    val req_readys = io.req.zipWithIndex.map { case (_, i) =>
      PopCount(io.req.take(i).map(_.valid)) < freeRegCnt
    }

    // io.req.map(_.ready := req_readys(_))
    io.req.zipWithIndex.map{ case(req, index)=> req.ready := req_readys(index)}

    // ========== 快照机制 ==========
    // 当分支指令进入 Rename 时保存快照

    val snapshot_fires = io.snapshot_req.map{req => req.fire}

    val valid_entries =ssParams.renameSnapshotNum.U -  distanceBetween(enqPtr, deqPtr)

    val req_valids_num = (0 until ssParams.renameWidth).map{i => PopCount(io.snapshot_req.take(i).map{req => req.valid})}

    dontTouch(valid_entries)

    io.snapshot_req.zipWithIndex.foreach{case (req,i) => req.ready := valid_entries > req_valids_num(i)}

    for (i <- 0 until ssParams.renameWidth) {
      val idx = enqPtr + PopCount(snapshot_fires.take(i))
      when(snapshot_fires(i)) {
        snapshotHeadPtr(idx.value) := headPtr + PopCount(allocateReq.take(i+1))  
        snapshotRobPtr(idx.value) := io.snapshot_req(i).bits.robPtr
      }
    }


    enqPtr := enqPtr + PopCount(snapshot_fires)

    // The ROB owner bit marks only branches that allocated a checkpoint.
    val retiredSnapshotCount = PopCount(io.commit.map { req =>
      req.valid && req.bits.has_snapshot && !req.bits.is_walk
    })


    if (ssParams.EnableSnapShot) {
      deqPtr := deqPtr + retiredSnapshotCount
    }

    val redirectRobPtr = io.redirect.bits.robPtr
    val snapshotMatch = VecInit((0 until ssParams.renameSnapshotNum).map { i =>
      val idx = deqPtr + i.U
      val snapshotRobPtrBeforeRedirect = redirectRobPtr > snapshotRobPtr(idx.value) &&
        redirectRobPtr.value =/= snapshotRobPtr(idx.value).value
      val redirectKeepsSnapshot = snapshotRobPtrBeforeRedirect ||
        (!io.redirect.bits.flushItself && redirectRobPtr === snapshotRobPtr(idx.value))
      redirectKeepsSnapshot && idx < enqPtr
    })
    val hasSnapshot = snapshotMatch.asUInt.orR
    val newestMatchOffset = PriorityEncoder(VecInit(snapshotMatch.reverse).asUInt)
    val matchedSnapshotIdx = Wire(UInt(log2Ceil(ssParams.renameSnapshotNum).W))
    matchedSnapshotIdx := (ssParams.renameSnapshotNum - 1).U - newestMatchOffset
    val matchedSnapshotRingPtr = deqPtr + matchedSnapshotIdx
    val matchedSnapshotRobPtr = snapshotRobPtr(matchedSnapshotRingPtr.value)
    val exactSnapshot = hasSnapshot && !io.redirect.bits.flushItself &&
      matchedSnapshotRobPtr === redirectRobPtr

    io.snapshot_resp.valid := io.redirect.valid && hasSnapshot
    io.snapshot_resp.rob_ptr := redirectRobPtr
    io.snapshot_resp.checkpoint_ptr := Mux(
      hasSnapshot,
      matchedSnapshotRobPtr,
      0.U.asTypeOf(new RobPtr)
    )
    io.snapshot_resp.exact_match := io.redirect.valid && exactSnapshot

    // 当出现 redirect 的时候，恢复快照
    when(io.redirect.valid) {
      when(hasSnapshot) {
        redirectedHeadPtr := snapshotHeadPtr(matchedSnapshotRingPtr.value)
        redirectedHeadPtrOH := snapshotHeadPtr(matchedSnapshotRingPtr.value).toOH
        headPtr := redirectedHeadPtr
        headPtrOH := redirectedHeadPtrOH
        enqPtr := matchedSnapshotRingPtr + 1.U
      }.otherwise {
        // 如果没有匹配的快照，恢复到架构头指针（fallback）
        redirectedHeadPtr := archHeadPtrAfterCommit
        redirectedHeadPtrOH := archHeadPtrAfterCommit.toOH
        headPtr := redirectedHeadPtr
        headPtrOH := redirectedHeadPtrOH
        enqPtr := deqPtr
      }
    }.otherwise {
      // 没有 redirect 时，使用架构头指针（不应该发生，但作为 fallback）
      redirectedHeadPtr := archHeadPtrAfterCommit
      redirectedHeadPtrOH := archHeadPtrAfterCommit.toOH
      headPtr := headPtrAllocate
      headPtrOH := headPtrOHAllocate

    }

    superscalar.perf.PerformanceAnalysis.observe("rename_snapshot_freelist", Seq(
      "used_slots" -> distanceBetween(enqPtr, deqPtr),
      "full_cycles" -> (valid_entries === 0.U).asUInt,
      "captures" -> PopCount(snapshot_fires),
      "retired" -> retiredSnapshotCount,
      "redirect_uses_snapshot" -> (io.redirect.valid && hasSnapshot).asUInt,
      "redirect_exact_snapshot" -> (io.redirect.valid && exactSnapshot).asUInt,
      "redirect_no_snapshot" -> (io.redirect.valid && !hasSnapshot).asUInt
    ))


    // val headPtrNext = Mux(isAllocate, headPtrAllocate, headPtr)

    
    // 计算空闲寄存器数量
    // 回滚的时候，释放rob 那边新分配的物理寄存器
    // freeRegCnt := Mux(isWalkAlloc && !lastCycleRedirect, distanceBetween(tailPtr, headPtr) - PopCount(io.walkReq),
    //               Mux(isNormalAlloc,                     distanceBetween(tailPtr, headPtr) - PopCount(io.allocateReq),
    //                                                      distanceBetween(tailPtr, headPtr)))




    // 减去握手的数量
    // freeRegCnt := distanceBetween(tailPtr, headPtr) - PopCount(req_fires)
    freeRegCnt := distanceBetween(tailPtr, headPtr) 


    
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
