package superscalar.backend.rename


import chisel3._
import superscalar.common.SSBundle
import superscalar.common._
import chisel3.util.log2Ceil
import org.chipsalliance.cde.config.Parameters
import chisel3.util._
import superscalar.RedirectBundle
import superscalar.frontend.FtqPtr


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

}



// 重命名表
class RenameMapTable(implicit p:Parameters) extends SSModule {

    val io = IO(new Bundle {
      val read_req = Flipped(Vec(ssParams.renameWidth, Valid(new MapReq)))  // 查询请求
      val read_resp = Vec(ssParams.renameWidth, new MapResp) // 返回请求
      val write_req = Flipped(Vec(ssParams.renameWidth, Valid(new RemapReq))) // 写入请求
      val commit_req = Flipped(Vec(ssParams.commitWidth, Valid(new CommitReq))) // 提交请求
      val redirect = Flipped(Valid(new RedirectBundle))  // 使用 RedirectBundle
      // 分支指令检测：用于保存快照
      val branch_in_rename = Input(Vec(ssParams.renameWidth, Bool()))  // 当前周期是否有分支指令在 Rename
      val branch_ftqPtr = Input(Vec(ssParams.renameWidth, new FtqPtr))  // 分支指令的 FTQ 指针
      // Export architectural register mappings for Difftest
      val archRegMap = Output(Vec(32, UInt(log2Ceil(ssParams.numPregs).W)))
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
    val snapshotValid = RegInit(VecInit(Seq.fill(ssParams.renameSnapshotNum)(false.B)))
    val snapshotFtqPtr = RegInit(VecInit(Seq.fill(ssParams.renameSnapshotNum)(0.U.asTypeOf(new FtqPtr))))
    val snapshotPtr = RegInit(0.U(log2Ceil(ssParams.renameSnapshotNum).W))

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

    for (ldst <- 0 until ssParams.numLregs) { // 遍历每一个逻辑寄存器

      val updates = (ssParams.renameWidth - 1 to 0 by -1).map { i =>
        (t1_wreqs(i).valid && t1_wreqs(i).bits.ldst === ldst.U, t1_wreqs(i).bits.pdst)
      }
      
      // 使用 PriorityMux 自动选择第一个匹配的（即最后一条指令）
      when(updates.map(_._1).reduce(_ || _)) {
        map_table(ldst) := PriorityMux(updates)
      }

    }


    io.commit_req.foreach { req =>
      when(req.valid) {
        arch_table(req.bits.ldst) := req.bits.pdst
      }
    }


    // ========== 快照机制 ==========
    // 当分支指令进入 Rename 时保存快照
    val hasBranch = io.branch_in_rename.reduce(_ || _)
    when(hasBranch) {
      // 找到第一个分支指令的 ftqPtr（如果有多个分支指令，选择第一个）
      val branchIdx = PriorityEncoder(io.branch_in_rename)
      val branchFtqPtr = io.branch_ftqPtr(branchIdx)
      
      // 保存当前映射表状态到快照
      snapshot(snapshotPtr) := map_table
      snapshotValid(snapshotPtr) := true.B
      snapshotFtqPtr(snapshotPtr) := branchFtqPtr
      // 更新快照指针（循环使用）
      snapshotPtr := (snapshotPtr + 1.U) % ssParams.renameSnapshotNum.U
    }

    // 当出现 redirect 的时候，恢复快照
    when(io.redirect.valid) {
      // 根据 redirect 的 ftqPtr 找到对应的快照
      val redirectFtqPtr = io.redirect.bits.ftqPtr
      
      // 查找匹配的快照（找到 ftqPtr 匹配的快照）
      val snapshotMatch = VecInit((0 until ssParams.renameSnapshotNum).map { i =>
        snapshotValid(i) && (snapshotFtqPtr(i).value === redirectFtqPtr.value)
      })
      val hasMatch = snapshotMatch.asUInt.orR
      val matchedSnapshotIdx = PriorityEncoder(snapshotMatch)
      
      when(hasMatch) {
        // 恢复匹配的快照
        map_table := snapshot(matchedSnapshotIdx)
        // 回退快照指针到匹配的快照位置
        snapshotPtr := matchedSnapshotIdx
      }
    }
    // 这里也会有bypass，这一个cycle 如果目的寄存器都相同，就写入最后的目的寄存器
    // ========== Export Architectural Register Mappings ==========
    // Export the architectural register map for Difftest
    // This provides the mapping from logical registers to physical registers
    io.archRegMap := arch_table


}
