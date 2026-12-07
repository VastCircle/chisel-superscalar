package superscalar.backend.rename

import chisel3._
import chisel3.util._
import superscalar._
import org.chipsalliance.cde.config.Parameters
import utility._
import superscalar.common._
import freechips.rocketchip.util.SeqToAugmentedSeq
import os.read
import freechips.rocketchip.tilelink.TLFIFOFixer.all


class ReadyResp extends Bundle
{
  val prs1_ready = Bool()
  val prs2_ready = Bool()
  val prs3_ready = Bool()
}

class BusyTableRenameReq(implicit p:Parameters) extends SSBundle
{
    // 源寄存器用来查询寄存器是否空闲
    val prs1  = UInt(log2Ceil(ssParams.numPregs).W)
    val prs2  = UInt(log2Ceil(ssParams.numPregs).W)
    val prs3  = UInt(log2Ceil(ssParams.numPregs).W)

    // 目标寄存器用来置位目的寄存器
    val pdest = UInt(log2Ceil(ssParams.numPregs).W)
    val pdest_valid = Bool()
}

class BusyTableWbReq (implicit p:Parameters) extends SSBundle {
    val pdest = UInt(log2Ceil(ssParams.numPregs).W)
}



// BusyTable模块
// 功能：跟踪物理寄存器的busy/ready状态
// - allocPregs: rename阶段分配新寄存器时设置为busy
// - wbPregs: 写回阶段设置为ready
// busy table 就没有什么重定向的逻辑
class BusyTable()(implicit p: Parameters) extends SSModule {

  val io = IO(new Bundle() {
    // 设置物理寄存器为busy状态（rename阶段分配）
    val alloc_reqs = Vec(ssParams.renameWidth, Flipped(ValidIO(new BusyTableRenameReq)))

    // 设置物理寄存器为ready状态（写回阶段）
    val wb_reqs = Vec(ssParams.writebackWidth, Flipped(ValidIO(new BusyTableWbReq)))

    // 返回寄存器的状态
    val ready_resps = Vec(ssParams.renameWidth, new ReadyResp())


  })

    val table = RegInit(0.U(ssParams.numPregs.W))

    // allocMask 负责置位
    val alloc_mask = io.alloc_reqs.map { req => Mux(req.valid && req.bits.pdest_valid, UIntToOH(req.bits.pdest), 0.U(log2Ceil(ssParams.numPregs).W)) }.reduce(_ | _)

    // wbMask 负责清零
    val wb_mask = ~(io.wb_reqs.map {req => Mux(req.valid, UIntToOH(req.bits.pdest), 0.U(log2Ceil(ssParams.numPregs).W))}.reduce(_ | _))

    dontTouch(alloc_mask)
    dontTouch(wb_mask)

    table := (table | alloc_mask) & wb_mask

  // BusyTable寄存器
  // 每个物理寄存器一个bit：0表示ready，1表示busy

  // 读端口逻辑
  io.ready_resps.zip(io.alloc_reqs).foreach { case (res, req) =>
    // 检查是否有同周期的写回请求（需要bypass）
    // wb只要有目标寄存器和源头寄存器相同的话，就直接是1了
    val read_bypass1 = VecInit(io.wb_reqs.map(x => x.valid && x.bits.pdest === req.bits.prs1))
    val read_bypass2 = VecInit(io.wb_reqs.map(x => x.valid && x.bits.pdest === req.bits.prs2))
    val read_bypass3 = VecInit(io.wb_reqs.map(x => x.valid && x.bits.pdest === req.bits.prs3))

    dontTouch(read_bypass3)
    dontTouch(read_bypass2)
    dontTouch(read_bypass3)

    // TODO : 在重命名的情况这种应该不可能
    val alloc_bypass1 = VecInit(io.alloc_reqs.map(x => x.valid && x.bits.pdest_valid && x.bits.pdest === req.bits.prs1))
    val alloc_bypass2 = VecInit(io.alloc_reqs.map(x => x.valid && x.bits.pdest_valid && x.bits.pdest === req.bits.prs2))
    val alloc_bypass3 = VecInit(io.alloc_reqs.map(x => x.valid && x.bits.pdest_valid && x.bits.pdest === req.bits.prs3))

    dontTouch(alloc_bypass1)
    dontTouch(alloc_bypass2)
    dontTouch(alloc_bypass3)

    // 返回ready状态：table中为0且没有同周期分配
    // 为1的话代表是忙碌的
    res.prs1_ready := !(table(req.bits.prs1) || alloc_bypass1.asUInt.orR) || read_bypass1.asUInt.orR
    res.prs2_ready := !(table(req.bits.prs2) || alloc_bypass2.asUInt.orR) || read_bypass2.asUInt.orR
    res.prs3_ready := !(table(req.bits.prs3) || alloc_bypass3.asUInt.orR) || read_bypass3.asUInt.orR

  }


}
