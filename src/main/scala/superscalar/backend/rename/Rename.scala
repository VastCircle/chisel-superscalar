package superscalar.backend.rename

import chisel3._
import chisel3.util._
import superscalar._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.backend._
import utility.CircularQueuePtr
import utility.DataHoldBypass


class SnapshotPtr(entries: Int) extends CircularQueuePtr[SnapshotPtr](
      entries
    ) {
  def this()(implicit p: Parameters) = this(p(SSCoreParamsKey).renameSnapshotNum)
}

object SnapshotPtr {
  def apply(f: Bool, v: UInt)(implicit p: Parameters): SnapshotPtr = {
    val ptr = Wire(new SnapshotPtr)
    ptr.flag  := f
    ptr.value := v
    ptr
  }
  def inverse(ptr: SnapshotPtr)(implicit p: Parameters): SnapshotPtr =
    apply(!ptr.flag, ptr.value)
}


class RenameIO(implicit p: Parameters) extends SSBundle {

    val from_decode  = Flipped(Vec(ssParams.decodeWidth, Decoupled(new MicroOp)))
    val t0_fires    = Output(Vec(ssParams.decodeWidth, Bool()))


    val commit = Vec(ssParams.commitWidth, Flipped(Valid(new CommitReq)))

    val writeback = Vec(ssParams.writebackWidth, Flipped(ValidIO(new BusyTableWbReq)))

    val from_rob = new Bundle {
      val can_alloc = Input(Bool())
    }


    // rename 传递给dispatch 有前一个cycle的
    // TODO : dispatch 需不需要整体的ready 信号
    val to_dispatch = Vec(ssParams.renameWidth, Decoupled(new MicroOp))
    val from_dispatch = Flipped(Vec(ssParams.renameWidth, new superscalar.backend.rob.RobPtr))

    val flush = Input(Bool()) // 不管怎么会有flush信号的

    val redirect = Flipped(Valid(new RedirectBundle))

    // Export architectural register mappings for Difftest
    val arch_reg_map = Output(Vec(32, UInt(log2Ceil(ssParams.numPregs).W)))

    val snapshot_resp = new SnapshotResp

}


class ToRenameMapTableIO(implicit p: Parameters) extends SSBundle {

    // 要加入valid 是因为有些指令不一定有寄存器
    val read_req = Vec(ssParams.renameWidth, Valid(new MapReq))  // 查询请求
    val read_resp = Vec(ssParams.renameWidth,Flipped(new MapResp)) // 返回请求

    val write_req = Vec(ssParams.renameWidth, Valid(new RemapReq)) // 写入请求

    val commit_req = Vec(ssParams.commitWidth, Valid(new CommitReq)) // 提交请求

    val redirect = Output(Bool())

    // Export architectural register mappings for Difftest
    val arch_reg_map = Output(Vec(32, UInt(log2Ceil(ssParams.numPregs).W)))

}


// cycle 1 读取freelist table , 返回最新的rename数据

// 输入ldst ， 返回 pdst
class ToFreeListIO(implicit p: Parameters) extends SSBundle {
    val req =  Vec(ssParams.renameWidth, Decoupled(new FreeListReq)) // 单独请求
    val resp = Vec(ssParams.renameWidth, Input(new FreeListResp))

    val snapshot_req = Vec(ssParams.renameWidth, Decoupled(new SnapshotReq))

    val snapshot_resp = Input(new SnapshotResp)


    val commit = Vec(ssParams.commitWidth, Valid(new CommitReq))

    val redirect = Valid(new superscalar.RedirectBundle)  // 使用 RedirectBundle
    // 分支指令检测：用于保存快照

}




// rename 阶段分两个阶段，一个阶段访问map_table获取源操作数的物理寄存器，
//一个阶段访问freelist获取目标寄存器,并且更新map_table
// rename 分为两个cycle , 第二个cycle 和dispatch 同一个cycle
// freelist 和 maptable 在第一个cycle 访问
// busyTable 在第二个cycle 访问


class Rename(implicit p: Parameters) extends SSModule {

    val io = IO(new RenameIO)


    val from_decode = io.from_decode


    // t1_fire 是 rename 第二级和后面的 issue queue 的握手
    // rob 一般也是dispatch 的时候发出去
    // t1_ready 就需要保证 ， (rob 是不满的 ，issue queue 是不满的 , lsu 是不满的)  可以通过 dispatch_ready 来判断
    // dispatch 发送给 rob , issue queue lsu 的时机 ，不是 dispatch 和 rename 握手的时候
    // 是 dispatch 和 这些都握手的时候
    // 那 rename 到 dispatch 的 ready 信号 包括哪些
    // ready = !valid || fire  = !valid || ready
    val t0_fires,t1_fires = WireInit(VecInit(Seq.fill(ssParams.renameWidth)(false.B)))
    val t0_readys ,t1_readys = WireInit(VecInit(Seq.fill(ssParams.renameWidth)(false.B)))

    dontTouch(t0_fires)
    dontTouch(t1_fires)
    dontTouch(t0_readys)
    dontTouch(t1_readys)


    // 实例化三个核心子模块
    val map_table = Module(new RenameMapTable)
    val free_list = Module(new FreeList)
    val busy_table = Module(new BusyTable)

    free_list.io.redirect := io.redirect
    map_table.io.redirect := io.redirect


    io.snapshot_resp := map_table.io.snapshot_resp


    assert(map_table.io.snapshot_resp.valid === free_list.io.snapshot_resp.valid)
    assert(map_table.io.snapshot_resp.rob_ptr === free_list.io.snapshot_resp.rob_ptr)
    assert(map_table.io.snapshot_resp.checkpoint_ptr === free_list.io.snapshot_resp.checkpoint_ptr)
    assert(map_table.io.snapshot_resp.exact_match === free_list.io.snapshot_resp.exact_match)
    // ========== Stage 1: 读取映射表和查询忙状态 ==========

    // 1. 准备读取请求，从当前的微指令中提取逻辑寄存器
    // 第一个 cycle 的ready 需要 , 指的是和 from_decode_ready
    // ready = ((!valid) || fire )&& freelist 有表项
    // 第二个cycle 的 ready 指的是 用于一个cycle 和 第二个cycle 的ready
    // 还有dispatch 的 ready 信号
    // ready = (!valid || fire)
    val t0_map_read_reqs = Wire(Vec(ssParams.renameWidth, Valid(new MapReq)))

    t0_map_read_reqs.zip(from_decode).zipWithIndex.foreach{ case ((req, uop),i) =>
      req.valid := t0_fires(i)
      req.bits.lrs1 := uop.bits.lrs1
      req.bits.lrs2 := uop.bits.lrs2
      req.bits.lrs3 := uop.bits.lrs3
      req.bits.ldst := uop.bits.ldst
    }

    map_table.io.read_req := t0_map_read_reqs

    map_table.io.commit_req := io.commit


    // val t0_valid = io.fromDecode.valid
    val t0_valids = io.from_decode.map(uop => uop.valid)  // 单独的valid 信号

    dontTouch(VecInit(t0_valids))

    val t0_reqs   = from_decode.map(uop => uop.bits)

    val t1_valids = RegInit(VecInit(Seq.fill(ssParams.renameWidth)(false.B)))

    dontTouch(t1_valids)



    val t0_stalls = (0 until ssParams.renameWidth).scanLeft(false.B) { case (stall, index) =>
      stall || (t0_valids(index) && !t0_fires(index))
    }

    val t1_reqs = (0 until ssParams.renameWidth).map { i =>
      RegEnable(from_decode(i).bits, t0_fires(i))
    }

    // 如果有一条指令是unique的 ， 后面的指令不能ready
    val t1_stalls = (0 until ssParams.renameWidth).scanLeft(false.B) { case (stall, index) =>
      stall || (t1_valids(index) &&  !t1_fires(index)) || (t1_valids(index) && t1_reqs(index).block_younger)
    }

    // val t1_reqs = RegEnable(fromDecode, t0_valid && t1_ready) // 直接一次性传递过去


    val t0_stall_all = t0_stalls.reduce(_ || _)
    val t1_stall_all = t1_stalls.reduce(_ || _)

    val t0_branch_in_rename = VecInit(t0_reqs.map(uop => uop.allocate_snapshot))  // B_N = 0.U
    val t1_branch_rob_ptr = io.from_dispatch // 分支指令的 ROB 指针（用于 FreeList）

    io.t0_fires := t0_fires

    // dontTouch(VecInit(t0_stalls))
    dontTouch(VecInit(t1_stalls))

    // dontTouch(t0_stall_all)
    dontTouch(t1_stall_all)

    // t0_readys := io.fromDecode.map(uop => uop.ready)  // 单独的ready 信号

    t0_readys.zipWithIndex.foreach { case (ready, index) =>
      ready := (!t0_valids(index) || t0_fires(index)) && !(t0_stall_all)
    }

    // t0_readys.zipWithIndex.foreach { case (ready, index) =>
    //   ready := (!t0_valids(index) || t0_fires(index))
    // }

    t0_fires.zipWithIndex.map {case (fire,i) => fire := !io.redirect.valid && t0_valids(i) && t1_readys(i) && !t0_stalls(i) && io.from_rob.can_alloc}

    io.from_decode.zip(t0_readys).foreach { case (uop, ready) =>
      uop.ready := ready
    }

    // 2. 读取映射表的响应
    // 假设第一个cycle 就得到结果了
    val t0_map_read_resp = map_table.io.read_resp

    // 1. 准备FreeList的分配请求
    // val t0_freeListReqs = Wire(Vec(ssParams.renameWidth, new FreeListReq))

    // freeList.io.req.zip(fromDecode).zipWithIndex.foreach{ case ((req, uop),i) =>
    //   req.valid := t0_fires(i) && (uop.bits.ldst =/= 0.U) && uop.bits.dst_rtype =/= RT_X
    //   req.bits.ldst := uop.bits.ldst
    // }
    free_list.io.commit := io.commit




    val t1_branch_in_rename = VecInit(t1_reqs.map(uop => uop.br_type =/= 0.U))  // B_N = 0.U
    val t1_needs_pdst = VecInit(t1_reqs.map(uop =>
      uop.ldst =/= 0.U && uop.dst_rtype =/= RT_X
    ))
    // val t1_branchRobPtr = VecInit(t1_reqs.map(_.rob_ptr))  // 分支指令的 ROB 指针（用于 FreeList）
    // freeList.io.req := t0_freeListReqs

    // t1_fire 已经是 dispatch 和 issue 的握手了
    val snapshot_ready_for_lane = (0 until ssParams.renameWidth).map { i =>
      (map_table.io.snapshot_req(i).ready && free_list.io.snapshot_req(i).ready) ||
        !ssParams.enableSnapshot.asBool
    }

    for (i <- 0 until ssParams.renameWidth) {
      t1_fires(i) := !io.redirect.valid && t1_valids(i) && io.to_dispatch(i).ready && !t1_stalls(i) &&
        (!t1_needs_pdst(i) || free_list.io.req(i).ready)
    }

    if (p(superscalar.perf.PerformanceAnalysisEnabledKey)) {
      import superscalar.perf._
      val resources = WireDefault(0.U.asTypeOf(Vec(ssParams.renameWidth, new DispatchResourceObservation)))
      chisel3.util.experimental.BoringUtils.addSink(resources, PipelinePerformance.resourceName, disableDedup = true)
      val names = Seq("accepted", "empty", "redirect", "older_lane", "no_preg", "rob",
        "int_iq", "mem_iq", "other_iq", "ldq", "sq", "unique", "other")
      val allNames = names :+ "recovery"
      val reasons = (0 until ssParams.renameWidth).map { i =>
        val r = resources(i)
        val older = if (i == 0) false.B else (0 until i).map(j =>
          t1_valids(j) && (!t1_fires(j) || t1_reqs(j).block_younger)).reduce(_ || _)
        MuxCase(12.U(4.W), Seq(
          t1_fires(i) -> 0.U, !t1_valids(i) -> 1.U, io.redirect.valid -> 2.U,
          r.recovering -> 13.U,
          older -> 3.U, (t1_needs_pdst(i) && !free_list.io.req(i).ready) -> 4.U,
          !r.rob -> 5.U, (!r.iq && r.iq_type(IQ_INT)) -> 6.U,
          (!r.iq && r.iq_type(IQ_MEM)) -> 7.U, !r.iq -> 8.U,
          !r.ldq -> 9.U, !r.sq -> 10.U, !r.unique -> 11.U))
      }
      PerformanceAnalysis.observe("rename_dispatch", Seq(
        "cycles" -> 1.U, "total_slots" -> ssParams.renameWidth.U,
        "offered_slots" -> PopCount(t1_valids),
        "blocked_slots" -> PopCount(t1_valids.zip(t1_fires).map { case (v, f) => v && !f })
      ) ++ allNames.zipWithIndex.map { case (name, index) =>
        s"reason_${name}_slots" -> PopCount(reasons.map(_ === index.U))
      } ++ Seq(
        "raw_no_preg_slots" -> PopCount((0 until ssParams.renameWidth).map(i =>
          t1_valids(i) && t1_needs_pdst(i) && !free_list.io.req(i).ready)),
        "raw_dispatch_blocked_slots" -> PopCount((0 until ssParams.renameWidth).map(i =>
          t1_valids(i) && !io.to_dispatch(i).ready))
      ))
      val accepted = Wire(Valid(UInt(log2Ceil(ssParams.renameWidth + 1).W)))
      accepted.valid := true.B
      accepted.bits := PopCount(t1_fires)
      PerformanceAnalysis.histogram("hist_rename_dispatch_accepted", Seq(accepted), 0 to ssParams.renameWidth)
    }

    val snapshot_skipped_lanes = VecInit((0 until ssParams.renameWidth).map { i =>
      t1_fires(i) && ssParams.enableSnapshot.asBool && t1_branch_in_rename(i) &&
        !snapshot_ready_for_lane(i)
    })
    superscalar.perf.PerformanceAnalysis.observe("rename_snapshot", Seq(
      "skipped_lanes" -> PopCount(snapshot_skipped_lanes),
      "skipped_cycles" -> snapshot_skipped_lanes.asUInt.orR.asUInt,
      "capture_lanes" -> PopCount(map_table.io.snapshot_req.map(_.fire))
    ))

    free_list.io.req.zip(t1_reqs).zipWithIndex.foreach{ case ((req, uop),i) =>
      req.valid := t1_fires(i) && (uop.ldst =/= 0.U) && uop.dst_rtype =/= RT_X
      req.bits.ldst := uop.ldst
    }


    (0 until ssParams.renameWidth).foreach { i =>
      when (io.redirect.valid) {
        t1_valids(i) := false.B
      } .elsewhen(t0_fires(i)) {  // 还是不懂为什么使用t1_ready ， 先尝试一下吧
        t1_valids(i) := true.B
      }.elsewhen(t1_fires(i))  {
        t1_valids(i) := false.B
      }
    }

    val t1_map_read_resp = Wire(Vec(ssParams.renameWidth, new MapResp))


    t1_map_read_resp.zipWithIndex.foreach { case (resp,index) =>
       resp := RegEnable(t0_map_read_resp(index), t0_fires(index))
    }


    val t1_free_list_resp = free_list.io.resp
    // val t1_freeListResp = Wire(Vec(ssParams.renameWidth, new FreeListResp))


    // t1_readys.zipWithIndex.foreach { case (ready, index) =>
    //   ready := (!t1_valids(index) || io.toDispatch(index).ready) && !(t1_stall_all)
    // }

    t1_readys.zipWithIndex.foreach { case (ready, index) =>
      ready := (!t1_valids(index) || t1_fires(index)) && !(t1_stall_all)
    }



    // t1_freeListResp.zipWithIndex.foreach { case (resp,index) =>
    //    resp := RegEnable(t0_freeListResp(index), t0_valids(index) && t1_readys(index))
    // }

    // 检测分支指令：br_type =/= B_N 表示是分支或跳转指令


    for (i <- 0 until ssParams.renameWidth) {
      map_table.io.snapshot_req(i).valid := t1_branch_in_rename(i) && t1_fires(i) &&
        ssParams.enableSnapshot.asBool && snapshot_ready_for_lane(i)
      map_table.io.snapshot_req(i).bits.rob_ptr := t1_branch_rob_ptr(i)
      free_list.io.snapshot_req(i).valid := t1_branch_in_rename(i) && t1_fires(i) &&
        ssParams.enableSnapshot.asBool && snapshot_ready_for_lane(i)
      free_list.io.snapshot_req(i).bits.rob_ptr := t1_branch_rob_ptr(i)
      assert(map_table.io.snapshot_req(i).fire === free_list.io.snapshot_req(i).fire)
    }


    // 3. 准备映射表的写入请求（更新映射关系）

    map_table.io.write_req.zipWithIndex.foreach{ case (req, index) =>

      req.valid :=  t1_fires(index) && t1_reqs(index).dst_rtype =/= RT_X && t1_reqs(index).ldst =/= 0.U
      req.bits.ldst := t1_reqs(index).ldst
      req.bits.pdst := t1_free_list_resp(index).pdst

    }


    // BusyTable 在 第二个cycle 读取
    // 3. 准备BusyTable的读取请求（查询源寄存器是否就绪）
    // val t1_busyAllocReqs = Wire(Vec(ssParams.renameWidth, Valid(new BusyTableRenameReq)))

    busy_table.io.alloc_reqs.zipWithIndex.foreach{ case (req,index) =>
      req.valid := t1_fires(index)
      // 读取busy_table 需要纠正过的prs1 , prs2
      req.bits.prs1 := io.to_dispatch(index).bits.prs1
      req.bits.prs2 := io.to_dispatch(index).bits.prs2
      req.bits.prs3 := io.to_dispatch(index).bits.prs3
      req.bits.pdest := io.to_dispatch(index).bits.pdst
      req.bits.pdest_valid := t1_reqs(index).dst_rtype =/= RT_X && t1_reqs(index).ldst =/= 0.U

    }


    busy_table.io.wb_reqs <> io.writeback

    val t1_free_list_resp_reg = (0 until ssParams.renameWidth).map { index =>
      DataHoldBypass(t1_free_list_resp(index), t1_fires(index))
    }


    io.to_dispatch.zipWithIndex.foreach{ case (out_uop, index) =>


      val uop = Wire(new MicroOp)

      uop := t1_reqs(index)  // 先把原来的微指令传递过去
      out_uop.bits := uop
      out_uop.bits.has_snapshot := map_table.io.snapshot_req(index).fire

      // 更新源操作数的物理寄存器
      // 这里还需要做一次bypass
      // bpyass 的逻辑 就是 ，对于每个源寄存器，需要去检查前面的目的寄存器 ， 然后最老的那个就要直接bypass 过来
      // 不过foldLeft 是一个串行链 , 效率确实可能没有掩码的效果好
      val prs1_bypass = (0 until index).foldLeft(t1_map_read_resp(index).prs1) { (acc,i) =>
        Mux(uop.lrs1 === t1_reqs(i).ldst && t1_reqs(i).dst_rtype =/= RT_X, t1_free_list_resp_reg(i).pdst, acc)
      }

      val prs2_bypass = (0 until index).foldLeft(t1_map_read_resp(index).prs2) { (acc,i) =>
        Mux(uop.lrs2 === t1_reqs(i).ldst && t1_reqs(i).dst_rtype =/= RT_X, t1_free_list_resp_reg(i).pdst, acc)
      }
      val prs3_bypass = (0 until index).foldLeft(t1_map_read_resp(index).prs3) { (acc,i) =>
        Mux(uop.lrs3 === t1_reqs(i).ldst && t1_reqs(i).dst_rtype =/= RT_X, t1_free_list_resp_reg(i).pdst, acc)
      }

      val old_dest_bypass = (0 until index).foldLeft(t1_map_read_resp(index).old_pdst) { (acc,i) =>
        Mux(uop.ldst === t1_reqs(i).ldst && t1_reqs(i).dst_rtype =/= RT_X, t1_free_list_resp_reg(i).pdst, acc)
      }


      out_uop.bits.prs1 :=  Mux(uop.lrs1 === 0.U, 0.U, prs1_bypass)
      out_uop.bits.prs2 :=  Mux(uop.lrs2 === 0.U, 0.U, prs2_bypass)
      out_uop.bits.prs3 :=  Mux(uop.lrs3 === 0.U, 0.U, prs3_bypass)

      // 更新目标寄存器的物理寄存器
      out_uop.bits.pdst := Mux(uop.ldst === 0.U, 0.U, t1_free_list_resp(index).pdst)
      out_uop.bits.old_pdst := old_dest_bypass


      // 更新源操作数的就绪状态
      out_uop.bits.prs1_ready := busy_table.io.ready_resps(index).prs1_ready || uop.lrs1_rtype =/= RT_FIX
      out_uop.bits.prs2_ready := busy_table.io.ready_resps(index).prs2_ready || uop.lrs2_rtype =/= RT_FIX
      out_uop.bits.prs3_ready := busy_table.io.ready_resps(index).prs3_ready

      out_uop.valid := t1_fires(index) // 这是没问题的

      // ========== Debug Printf: Physical Register Allocation ==========
      // when(t1_fires(index)) {
      //   printf("[Rename] PC=0x%x: x%d -> p%d (old_p%d) | src: x%d->p%d x%d->p%d | ready: %d %d\n",
      //     uop.pc,
      //     uop.ldst, t1_freeListResp(index).pdst, t1_mapReadResp(index).old_pdst,
      //     uop.lrs1, prs1_bypass,
      //     uop.lrs2, prs2_bypass,
      //     out_uop.bits.prs1_ready, out_uop.bits.prs2_ready
      //   )
      // }

    }

    // io.toDispatch <> DontCare



    // 注意：allocReqs用于两个目的，这里复用
    // busyTable.io.allocReqs := t1_busyAllocReqs

    // ========== 握手信号处理 ==========

    // ========== Export Architectural Register Map for Difftest ==========
    io.arch_reg_map := map_table.io.arch_reg_map

}




