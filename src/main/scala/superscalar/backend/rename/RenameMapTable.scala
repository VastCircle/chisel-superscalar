package superscalar.backend.rename


import chisel3._
import superscalar.common.SSBundle
import superscalar.common._
import chisel3.util.log2Ceil
import org.chipsalliance.cde.config.Parameters
import chisel3.util._
import superscalar.RedirectBundle
import superscalar.frontend.FtqPtr
import superscalar.backend.rob.RobPtr
import superscalar.backend.rename.SnapshotPtr
import freechips.rocketchip.util.SeqToAugmentedSeq
import freechips.rocketchip.regmapper.RRTest0Map.ar

class MapReq()(implicit p:Parameters) extends SSBundle
{
  val lrs1 = UInt(log2Ceil(ssParams.numLregs).W)
  val lrs2 = UInt(log2Ceil(ssParams.numLregs).W)
  val lrs3 = UInt(log2Ceil(ssParams.numLregs).W)
  val ldst = UInt(log2Ceil(ssParams.numLregs).W)
}

class MapResp()(implicit p:Parameters) extends SSBundle
{
  val prs1 = UInt(log2Ceil(ssParams.numPregs).W)
  val prs2 = UInt(log2Ceil(ssParams.numPregs).W)
  val prs3 = UInt(log2Ceil(ssParams.numPregs).W)
  val old_pdst = UInt(log2Ceil(ssParams.numPregs).W) // 被替换的旧物理寄存器编号
}

class RemapReq()(implicit p:Parameters) extends SSBundle
{
  val ldst = UInt(log2Ceil(ssParams.numLregs).W)
  val pdst = UInt(log2Ceil(ssParams.numPregs).W)
  // val valid = Bool()

}

class CommitReq()(implicit p:Parameters) extends SSBundle
{
  val ldst = UInt(log2Ceil(ssParams.numLregs).W)
  val pdst = UInt(log2Ceil(ssParams.numPregs).W)
  val old_pdst = UInt(log2Ceil(ssParams.numPregs).W)
  val valid = Bool()
  val rf_wen = Bool()
  val is_branch = Bool()
  val is_walk = Bool()
  val has_snapshot = Bool()

}


class SnapshotReq()(implicit p:Parameters) extends SSBundle
{
  val rob_ptr = new RobPtr
}

class SnapshotResp()(implicit p:Parameters) extends SSBundle
{
  val valid = Bool()
  val rob_ptr = new RobPtr
  val checkpoint_ptr = new RobPtr
  val exact_match = Bool()
}




// 重命名表
class RenameMapTable(implicit p:Parameters) extends SSModule {

    val io = IO(new Bundle {
      val read_req = Flipped(Vec(ssParams.renameWidth, Valid(new MapReq)))  // 查询请求
      val read_resp = Vec(ssParams.renameWidth, new MapResp) // 返回请求
      val write_req = Flipped(Vec(ssParams.renameWidth, Valid(new RemapReq))) // 写入请求
      val commit_req = Flipped(Vec(ssParams.commitWidth, Valid(new CommitReq))) // 提交请求
      val snapshot_req = Flipped(Vec(ssParams.renameWidth, Decoupled(new SnapshotReq)))
      val snapshot_resp = new SnapshotResp
      val redirect = Flipped(Valid(new RedirectBundle))  // 使用 RedirectBundle
      // 分支指令检测：用于保存快照
      // Export architectural register mappings for Difftest
      val arch_reg_map = Output(Vec(32, UInt(log2Ceil(ssParams.numPregs).W)))
    })

    // 香山的map_table 用的也是寄存器
    // 初始化重命名成物理寄存器
    // 当分支预测错误,需要去更新map_table

    val map_table = RegInit(VecInit.tabulate(ssParams.numLregs)(_.U(log2Ceil(ssParams.numPregs).W)))

    // 在提交时会更新这张表
    val arch_table = RegInit(VecInit.tabulate(ssParams.numLregs)(_.U(log2Ceil(ssParams.numPregs).W)))


    // 分支预测快照：保存整个映射表的状态
    val snapshot = RegInit(VecInit(Seq.fill(ssParams.renameSnapshotNum)(
      VecInit.tabulate(ssParams.numLregs)(_.U(log2Ceil(ssParams.numPregs).W))
    )))

    val snapshot_rob_ptr = RegInit(VecInit(Seq.fill(ssParams.renameSnapshotNum)(0.U.asTypeOf(new RobPtr))))

    val enq_ptr,deq_ptr = RegInit(SnapshotPtr(false.B,0.U))

    // 发起请求的时候

    // rename 第一阶段
    val t0_rreqs = io.read_req

    // 返回的物理寄存器
    val t0_rename_req_lrs1s = t0_rreqs.map{req => req.bits.lrs1}
    val t0_rename_req_lrs2s = t0_rreqs.map{req => req.bits.lrs2}
    val t0_rename_req_lrs3s = t0_rreqs.map{req => req.bits.lrs3}
    val t0_rename_req_ldsts = t0_rreqs.map{req => req.bits.ldst}
    val t0_rename_resp_prs1s = t0_rreqs.map{req => map_table(req.bits.lrs1)}
    val t0_rename_resp_prs2s = t0_rreqs.map{req => map_table(req.bits.lrs2)}
    val t0_rename_resp_prs3s = t0_rreqs.map{req => map_table(req.bits.lrs3)}
    val t0_rename_resp_old_pdsts = t0_rreqs.map{req => map_table(req.bits.ldst)}

    // rename 第二阶段
    val t1_wreqs = io.write_req

    val t1_wreq_ldsts = t1_wreqs.map{req => req.bits.ldst}
    val t1_wreq_pdsts = t1_wreqs.map{req => req.bits.pdst}
    val t1_wreq_valids = t1_wreqs.map{req => req.valid}


    // 第二个cycle的旁路，对于t0阶段的指令，如果发现t1阶段有修改了rename_table , 有效源寄存器的重命名需要修改
    // 其实就是要取到最后的那一个和源寄存器相同的目的架构寄存器的物理寄存器
    // 写入的bypass
    val t0_resp_prs1s = (0 until ssParams.renameWidth).map {
        i => (0 until ssParams.renameWidth).foldLeft(t0_rename_resp_prs1s(i)) {
            (acc, j) => Mux(t1_wreq_valids(j) && t1_wreq_ldsts(j) === t0_rename_req_lrs1s(i), t1_wreq_pdsts(j), acc)
        }
    }



    val t0_resp_prs2s = (0 until ssParams.renameWidth).map {
        i => (0 until ssParams.renameWidth).foldLeft(t0_rename_resp_prs2s(i)) {
            (acc, j) => Mux(t1_wreq_valids(j) && t1_wreq_ldsts(j) === t0_rename_req_lrs2s(i), t1_wreq_pdsts(j), acc)
        }
    }

    val t0_resp_prs3s = (0 until ssParams.renameWidth).map {
        i => (0 until ssParams.renameWidth).foldLeft(t0_rename_resp_prs3s(i)) {
            (acc, j) => Mux(t1_wreq_valids(j) && t1_wreq_ldsts(j) === t0_rename_req_lrs3s(i), t1_wreq_pdsts(j), acc)
        }
    }

    val t0_resp_dest = (0 until ssParams.renameWidth).map {
        i => (0 until ssParams.renameWidth).foldLeft(t0_rename_resp_old_pdsts(i)) {
            (acc, j) => Mux(t1_wreq_valids(j) && t1_wreq_ldsts(j) === t0_rename_req_ldsts(i), t1_wreq_pdsts(j), acc)
        }
    }

    dontTouch(VecInit(t0_resp_prs1s))
    dontTouch(VecInit(t0_resp_prs2s))


    // 返回结果
    io.read_resp.zipWithIndex.foreach{ case (resp,i) =>
        resp.prs1 := t0_resp_prs1s(i)
        resp.prs2 := t0_resp_prs2s(i)
        resp.prs3 := t0_resp_prs3s(i)
        resp.old_pdst := t0_resp_dest(i)
    }

    // 更新rename_maptable
    // WAW 会有问题，就是如果目的寄存器一致的话，选择最后的目的物理寄存器写入
    // 通过优先选择器选择

    val wreq = Wire(Vec(ssParams.renameWidth, Valid(new RemapReq)))
    wreq.zipWithIndex.foreach{case (req,i) =>
      req.valid := Mux(io.commit_req(i).bits.is_walk,io.commit_req(i).bits.rf_wen && io.commit_req(i).valid && io.commit_req(i).bits.ldst =/= 0.U,t1_wreq_valids(i) && t1_wreq_ldsts(i) =/= 0.U)
      req.bits.ldst := Mux(io.commit_req(i).bits.is_walk,io.commit_req(i).bits.ldst,t1_wreq_ldsts(i))
      req.bits.pdst := Mux(io.commit_req(i).bits.is_walk,io.commit_req(i).bits.pdst,t1_wreq_pdsts(i))
    }

    dontTouch(wreq)
    for (ldst <- 0 until ssParams.numLregs) { // 遍历每一个逻辑寄存器

      val updates = (ssParams.renameWidth - 1 to 0 by -1).map { i =>
        (wreq(i).valid && wreq(i).bits.ldst === ldst.U, wreq(i).bits.pdst)
      }

      // 使用 PriorityMux 自动选择第一个匹配的（即最后一条指令）
      when(updates.map(_._1).reduce(_ || _)) {
        map_table(ldst) := PriorityMux(updates)
      }
    }


    // maptable_nexts(i) 代表写入前i条指令后的表项的变化 (包含指令i)
    // boom 是去遍历maptable 的每一个表项, 然后依次得到对于表项i , 在写入前j条指令后会变成什么样
    // 循环的优先级不太一样，效果应该是一致的
    val maptable_nexts = (0 until ssParams.renameWidth).scanLeft(map_table) { case (acc, i) =>
      VecInit(acc.zipWithIndex.map{ case (entry, index) =>
        Mux(t1_wreq_valids(i) && t1_wreq_ldsts(i) === index.U, t1_wreq_pdsts(i), entry)
      })
    }.tail


    val arch_table_after_commit = WireDefault(arch_table)

    io.commit_req.foreach { req =>
      when(req.valid && req.bits.rf_wen && !req.bits.is_walk && req.bits.ldst =/= 0.U) {
        arch_table(req.bits.ldst) := req.bits.pdst
        arch_table_after_commit(req.bits.ldst) := req.bits.pdst
      }
    }

    // ========== 快照机制 ==========
    // 当分支指令进入 Rename 时保存快照
    val snapshot_fires = io.snapshot_req.map{req => req.fire}

    dontTouch(io.snapshot_req)

    val valid_entries = ssParams.renameSnapshotNum.U - distanceBetween(enq_ptr, deq_ptr)

    val req_valids_num = (0 until ssParams.renameWidth).map{i => PopCount(io.snapshot_req.take(i).map{req => req.valid})}

    io.snapshot_req.zipWithIndex.foreach{case (req,i) => req.ready := valid_entries > req_valids_num(i)}

    for (i <- 0 until ssParams.renameWidth) {
      val idx = enq_ptr + PopCount(snapshot_fires.take(i))
      when(snapshot_fires(i)) {
        snapshot(idx.value) := maptable_nexts(i)
        snapshot_rob_ptr(idx.value) := io.snapshot_req(i).bits.rob_ptr
      }
    }

    enq_ptr := enq_ptr + PopCount(snapshot_fires)

    // The ROB carries an owner bit only for branches that actually allocated
    // a checkpoint. Skipped branches at a full ring never retire a slot.
    val retired_snapshot_count = PopCount(io.commit_req.map { req =>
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

    // Redirect restores the newest live checkpoint no later than the
    // redirect boundary. If none exists, rebuild from committed state.
    when(io.redirect.valid) {
      when(has_snapshot) {
        map_table := snapshot(matched_snapshot_ring_ptr.value)
        enq_ptr := matched_snapshot_ring_ptr + 1.U
      }.otherwise {
        map_table := arch_table_after_commit
        enq_ptr := deq_ptr
      }
    }

    superscalar.perf.PerformanceAnalysis.observe("rename_snapshot_map", Seq(
      "used_slots" -> distanceBetween(enq_ptr, deq_ptr),
      "captures" -> PopCount(snapshot_fires),
      "retired" -> retired_snapshot_count,
      "redirect_uses_snapshot" -> (io.redirect.valid && has_snapshot).asUInt,
      "redirect_exact_snapshot" -> (io.redirect.valid && exact_snapshot).asUInt,
      "redirect_no_snapshot" -> (io.redirect.valid && !has_snapshot).asUInt
    ))

    // 这里也会有bypass，这一个cycle 如果目的寄存器都相同，就写入最后的目的寄存器
    // ========== Export Architectural Register Mappings ==========
    // Export the architectural register map for Difftest
    // This provides the mapping from logical registers to physical registers
    io.arch_reg_map := arch_table

    val same = map_table.tail.zipWithIndex.map {case (entry, index) => map_table.take(index+1).map{entry2 => entry === entry2}.reduce(_ || _)}.reduce(_ || _)
    assert(!same, "maptable has same entry")




}
