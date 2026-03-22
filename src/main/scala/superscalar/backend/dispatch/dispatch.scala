package superscalar.backend.dispatch

import chisel3._
import chisel3.util._
import superscalar._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.backend.rob._
import superscalar.lsu.lqPtr
import superscalar.lsu.stqPtr


class FromLSUIO(implicit p: Parameters) extends SSBundle {
  val ldq_num = Input(UInt((log2Ceil(ssParams.loadQueueSize) + 1).W))
  val ldq_idx = Input(new lqPtr)
  val stq_num = Input(UInt((log2Ceil(ssParams.storeQueueSize) + 1).W))
  val stq_idx = Input(new stqPtr)
} 




class DispatchIO (implicit p: Parameters) extends SSBundle {

    val FromRename = Flipped(Vec(ssParams.renameWidth, Decoupled(new MicroOp)))

    val toRename = Vec(ssParams.renameWidth,new superscalar.backend.rob.RobPtr)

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

    val fromRob = new Bundle {
      val freeEntry = Input(UInt((log2Ceil(ssParams.robSize) + 1).W)) // 返回 ROB 的空闲条目
      val can_alloc = Input(Bool())
    }

    val robptr = Input(new RobPtr)

    val fromLsu = new FromLSUIO

    val toLsu = Vec(ssParams.dispatchWidth, Valid(new MicroOp)) // 发射到ROB的接口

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
  val free_rob_queues = io.fromRob.freeEntry

  val can_alloc = io.fromRob.can_alloc

  val free_ldq = io.fromLsu.ldq_num
  val free_stq = io.fromLsu.stq_num

  dontTouch(free_issue_queues)
  dontTouch(free_rob_queues)


  val out_uop = VecInit(io.FromRename.map(_.bits))


  // 遍历每一条指令,判断指令是否能够dispatch
  // 前面没有办法fire 的，后面也不能fire了
  // val final_fires = (0 until ssParams.dispatchWidth).scanLeft((false.B,false.B)) {case ((acc,v),i) =>
  //   val before_data = io.FromRename.take(i)
  //   val now_data = io.FromRename(i)
  //   val before_valid_cnt = PopCount(before_data.map(i => i.valid && i.bits.iq_type === now_data.bits.iq_type))
  //   val before_rob_cnt = PopCount(before_data.map(i => i.valid))
  //   val before_ldq_cnt = PopCount(before_data.map(i => i.valid && i.bits.uses_ldq))
  //   val before_stq_cnt = PopCount(before_data.map(i => i.valid && i.bits.uses_stq))
    
  //   val issue_queue_match = (0 until ssParams.issueParams.length).map { i =>
  //     now_data.bits.iq_type(ssParams.issueParams(i).iqType)
  //   }
  //   val free_iq = Mux1H(issue_queue_match, free_issue_queues)
  //   val free_rob = free_rob_queues
  //   val iq_ready = before_valid_cnt < free_iq 
  //   val rob_ready = before_rob_cnt < free_rob
  //   val ldq_ready = before_ldq_cnt < free_ldq || !now_data.bits.uses_ldq
  //   val stq_ready = before_stq_cnt < free_stq || !now_data.bits.uses_stq

  //   dontTouch(now_data)
  //   // dontTouch(before_rob_cnt)
  //   // dontTouch(before_valid_cnt)
  //   dontTouch(iq_ready)
  //   dontTouch(rob_ready)
  //   dontTouch(free_rob)


  //   // 这样做的原因就是，如果前面的是valid 但是没有握手成功，后面的都不应该成功了
  //   // (stq_ready && ldq_ready  && iq_ready && rob_ready && now_data.valid && !(v && !acc) ,now_data.valid)
  //   (stq_ready && ldq_ready  && iq_ready && rob_ready && now_data.valid && !(v && !acc) ,now_data.valid)

  // }.tail

  val final_readys = (0 until ssParams.dispatchWidth).scanLeft(false.B) {case (acc,i) =>
    val before_data = io.FromRename.take(i)
    val now_data = io.FromRename(i)
    val before_valid_cnt = PopCount(before_data.map(i => i.valid && i.bits.iq_type === now_data.bits.iq_type))
    val before_rob_cnt = PopCount(before_data.map(i => i.valid))
    val before_ldq_cnt = PopCount(before_data.map(i => i.valid && i.bits.uses_ldq))
    val before_stq_cnt = PopCount(before_data.map(i => i.valid && i.bits.uses_stq))
    
    val issue_queue_match = (0 until ssParams.issueParams.length).map { i =>
      now_data.bits.iq_type(ssParams.issueParams(i).iqType)
    }
    val free_iq = Mux1H(issue_queue_match, free_issue_queues)
    val free_rob = free_rob_queues
    val iq_ready = before_valid_cnt < free_iq 
    val rob_ready = before_rob_cnt < free_rob
    val ldq_ready = before_ldq_cnt < free_ldq || !now_data.bits.uses_ldq
    val stq_ready = before_stq_cnt < free_stq || !now_data.bits.uses_stq

    dontTouch(now_data)
    // dontTouch(before_rob_cnt)
    // dontTouch(before_valid_cnt)
    dontTouch(iq_ready)
    dontTouch(rob_ready)
    dontTouch(free_rob)


    // 这样做的原因就是，如果前面的是valid 但是没有握手成功，后面的都不应该成功了
    // 这里没有必要处理stall,因为rename 那边的fire 已经处理了
    // (stq_ready && ldq_ready  && iq_ready && rob_ready && now_data.valid && !(v && !acc) ,now_data.valid)
    stq_ready && ldq_ready  && iq_ready && rob_ready

  }.tail





  val final_fires_vec = VecInit(io.FromRename.map(_.valid))

  val use_ldq_vec = VecInit(io.FromRename.map(_.bits.uses_ldq))
  val use_stq_vec = VecInit(io.FromRename.map(_.bits.uses_stq))


  out_uop.zipWithIndex.map{case (uop,i) => 
    uop.rob_ptr  := io.robptr + PopCount(final_fires_vec.take(i))
    io.toRename(i) := uop.rob_ptr // TODO:先这样打个补丁
    uop.ldq_ptr    := io.fromLsu.ldq_idx + PopCount(final_fires_vec.zip(use_ldq_vec).map{case(a,b)=>a&b}.take(i)) 
    uop.stq_ptr    := io.fromLsu.stq_idx + PopCount(final_fires_vec.zip(use_stq_vec).map{case(a,b)=>a&b}.take(i)) 
  }


  dontTouch(final_fires_vec)

  io.FromRename.zipWithIndex.foreach{ case (ren_uop, i) =>
    ren_uop.ready := final_readys(i) && can_alloc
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
    val lsu_uop = io.toLsu(i)
    lsu_uop.valid :=  final_fires_vec(i) && (out_uop(i).uses_ldq || out_uop(i).uses_stq)
    lsu_uop.bits  := out_uop(i)
  }
 

  for (i <- 0 until ssParams.dispatchWidth) {
    val rob_uop = io.toRob(i)

    rob_uop.valid :=  final_fires_vec(i)

    rob_uop.bits  := out_uop(i)

  }



}


