package superscalar.backend.dispatch

import chisel3._
import chisel3.util._
import superscalar._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._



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
    val toIssue = MixedVec(ssParams.issueParams.map(ip=>Vec(ip.dispatchWidth, DecoupledIO(new MicroOp))))

    val toRob = Vec(ssParams.dispatchWidth, Decoupled(new MicroOp)) // 发射到ROB的接口


    
}


class Dispatch(implicit p: Parameters) extends SSModule {
    val io = IO(new DispatchIO)
    
// 这个是要求dispatchWidth一致的
//   issueParams.map(ip=>require(ip.dispatchWidth == coreWidth))

  // 发射到 issuequeue

  // 最简单的ready 就是多对1 的ready 
  val issue_readys = io.toIssue.map(d=>VecInit(d.map(_.ready)).asUInt).reduce(_&_).asBools

  val rob_readys = VecInit(io.toRob.map(_.ready))



  io.FromRename.zip(issue_readys).foreach{ case (ren_uop, ren_ready) =>

    ren_uop.ready := ren_ready
  }

  // 假设每一个发射队列都有dispatch宽度的
  // 遍历每一个发射队列
  for (i <- 0 until ssParams.issueParams.size) {

    val issueParam = ssParams.issueParams(i) // 可以获得发射队列的属性
    val dis = io.toIssue(i) // 单独的发射队列

    // 这里是没有进行打拍的 
    // 这里就是独立的发射队列,然后去匹配重命名单元发过来的微操作
    dis.zip(io.FromRename).foreach { case (out,in) => 
        out.valid := in.bits.iq_type(issueParam.iqType) && in.valid
        out.bits  := in.bits
    }
  }


  for (i <- 0 until ssParams.dispatchWidth) {
    val rob_uop = io.toRob(i)
    val ren_uop = io.FromRename(i)

    rob_uop.valid := ren_uop.valid
    rob_uop.bits  := ren_uop.bits

  }



}

