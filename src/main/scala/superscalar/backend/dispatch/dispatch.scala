package superscalar.backend.dispatch

import chisel3._
import chisel3.util._
import superscalar._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.backend.rob._




class DispatchIO (implicit p: Parameters) extends SSBundle {

    val FromRename = Flipped(Vec(ssParams.renameWidth, Decoupled(new MicroOp)))

    //将这些不同长度的向量组合成一个混合向量。
    // 类似于这种 
    // val toIssue = MixedVec(Seq(
    //  Vec(2, DecoupledIO(new MicroOp)),  // 整数：2 路
    // Vec(1, DecoupledIO(new MicroOp)),  // 浮点：1 路
    // Vec(1, DecoupledIO(new MicroOp))   // 访存：1 路
    //))
    // 
    //
    val toIssue = MixedVec(ssParams.issueParams.map(ip=>Vec(ip.dispatchWidth, Valid(new MicroOp))))

    val fromIssue = MixedVec(ssParams.issueParams.map(ip=>Input(UInt((log2Ceil(ip.numEntries) + 1).W)))) // 返回 issue_queue 的空闲


    val toRob = Vec(ssParams.dispatchWidth, Valid(new MicroOp)) // 发射到ROB的接口

    val fromRob = Input(UInt((log2Ceil(ssParams.robSize) + 1).W)) // 返回 ROB 的空闲条目

    val robptr = Input(new RobPtr)



    
}


class Dispatch(implicit p: Parameters) extends SSModule {
    val io = IO(new DispatchIO)
    
   // dispatch 和 前面的握手 ready 
   // ready = !valid && fire 
// 这个是要求dispatchWidth一致的
//   issueParams.map(ip=>require(ip.dispatchWidth == coreWidth))

  // 发射到 issuequeue
  // 最简单的ready 就是多对1 的ready 
  val free_issue_queues = VecInit(io.fromIssue.map(d=>d))
  val free_rob_queues = io.fromRob

  dontTouch(free_issue_queues)
  dontTouch(free_rob_queues)


  val out_uop = VecInit(io.FromRename.map(_.bits))


  // 遍历每一条指令,判断指令是否能够dispatch
  // 前面没有办法fire 的，后面也不能fire了
  val final_fires = (0 until ssParams.dispatchWidth).scanLeft((false.B,false.B)) {case ((acc,v),i) =>
    val before_data = io.FromRename.take(i)
    val now_data = io.FromRename(i)
    val before_valid_cnt = PopCount(before_data.map(i => i.valid && i.bits.iq_type === now_data.bits.iq_type))
    val before_rob_cnt = PopCount(before_data.map(i => i.valid))
    val free_iq = free_issue_queues(OHToUInt(now_data.bits.iq_type))
    val free_rob = free_rob_queues
    val iq_ready = before_valid_cnt < free_iq 
    val rob_ready = before_rob_cnt < free_rob

    dontTouch(now_data)
    // dontTouch(before_rob_cnt)
    // dontTouch(before_valid_cnt)
    dontTouch(iq_ready)
    dontTouch(rob_ready)
    dontTouch(free_rob)


    // 这样做的原因就是，如果前面的是valid 但是没有握手成功，后面的都不应该成功了
    (iq_ready && rob_ready && now_data.valid && !(v && !acc) ,now_data.valid)

  }.tail

  val final_fires_vec = VecInit(final_fires.map(_._1))


  out_uop.zipWithIndex.map{case (uop,i) => uop.rob_idx  := io.robptr.value + PopCount(final_fires_vec.take(i))}



  dontTouch(final_fires_vec)

  io.FromRename.zipWithIndex.foreach{ case (ren_uop, i) =>
    ren_uop.ready := !ren_uop.valid ||  final_fires_vec(i) 
  }


  (0 until ssParams.issueParams.length).foreach{i =>

    val issueParam = ssParams.issueParams(i)


    io.toIssue(i).zipWithIndex.foreach{ case (issue_uop, j) =>
      issue_uop.valid := final_fires_vec(j) && io.FromRename(j).bits.iq_type(issueParam.iqType)
      issue_uop.bits := out_uop(j) 
    }
  }

  dontTouch(io.toIssue)
 
  



  for (i <- 0 until ssParams.dispatchWidth) {
    val rob_uop = io.toRob(i)
    val ren_uop = io.FromRename(i)

    rob_uop.valid :=  final_fires_vec(i)

    rob_uop.bits  := out_uop(i)

  }



}

