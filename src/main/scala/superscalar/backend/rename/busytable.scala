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
    val allocReqs = Vec(ssParams.renameWidth, Flipped(ValidIO(new BusyTableRenameReq)))
    
    // 设置物理寄存器为ready状态（写回阶段）
    val wbReqs = Vec(ssParams.writebackWidth, Flipped(ValidIO(new BusyTableWbReq)))

    // 返回寄存器的状态
    val ready_resps = Vec(ssParams.renameWidth, new ReadyResp())


  })

    val table = RegInit(0.U(ssParams.numPregs.W))

    // allocMask 负责置位
    val allocMask = io.allocReqs.map { req => Mux(req.valid && req.bits.pdest_valid, UIntToOH(req.bits.pdest), 0.U(log2Ceil(ssParams.numPregs).W)) }.reduce(_ | _)

    // wbMask 负责清零
    val wbMask = ~(io.wbReqs.map {req => Mux(req.valid, UIntToOH(req.bits.pdest), 0.U(log2Ceil(ssParams.numPregs).W))}.reduce(_ | _))

    dontTouch(allocMask)
    dontTouch(wbMask)

    table := (table | allocMask) & wbMask

  // BusyTable寄存器
  // 每个物理寄存器一个bit：0表示ready，1表示busy

  // 读端口逻辑
  io.ready_resps.zip(io.allocReqs).foreach { case (res, req) =>
    // 检查是否有同周期的写回请求（需要bypass）
    // wb只要有目标寄存器和源头寄存器相同的话，就直接是1了
    val readBypass1 = VecInit(io.wbReqs.map(x => x.valid && x.bits.pdest === req.bits.prs1))  
    val readBypass2 = VecInit(io.wbReqs.map(x => x.valid && x.bits.pdest === req.bits.prs2))  
    val readBypass3 = VecInit(io.wbReqs.map(x => x.valid && x.bits.pdest === req.bits.prs3))  

    dontTouch(readBypass3)
    dontTouch(readBypass2)
    dontTouch(readBypass3)

    // TODO : 在重命名的情况这种应该不可能
    val allocBypass1 = VecInit(io.allocReqs.map(x => x.valid && x.bits.pdest_valid && x.bits.pdest === req.bits.prs1))
    val allocBypass2 = VecInit(io.allocReqs.map(x => x.valid && x.bits.pdest_valid && x.bits.pdest === req.bits.prs2))
    val allocBypass3 = VecInit(io.allocReqs.map(x => x.valid && x.bits.pdest_valid && x.bits.pdest === req.bits.prs3))

    dontTouch(allocBypass1)
    dontTouch(allocBypass2)
    dontTouch(allocBypass3)

    // 返回ready状态：table中为0且没有同周期分配
    // 为1的话代表是忙碌的
    res.prs1_ready := !(table(req.bits.prs1) || allocBypass1.asUInt.orR) || readBypass1.asUInt.orR
    res.prs2_ready := !(table(req.bits.prs2) || allocBypass2.asUInt.orR) || readBypass2.asUInt.orR
    res.prs3_ready := !(table(req.bits.prs3) || allocBypass3.asUInt.orR) || readBypass3.asUInt.orR

  }


}
