package superscalar


import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._

import superscalar.frontend._
import superscalar.backend.BackendBundles.CommitSignal
import superscalar.mmu.SfenceReq
import utility._
import superscalar.backend.rob.RobPtr
import superscalar.lsu.LdqPtr
import superscalar.lsu.StqPtr

// 后端重定向信号,重定向不一定是分支信号导致的,目前就先不考虑异常了
class RedirectBundle(implicit p: Parameters) extends SSBundle {

  // val ftqIdx = UInt(log2Ceil(ssParams.ftqSize).W)
  val ftq_ptr = new FtqPtr

  val mispredict = Bool()
  val taken      = Bool()                     // which direction did the branch go?
  val cfi_type   = UInt(CFI_SZ.W)
  val uop        = new MicroOp()

  val cfi_idx = UInt(log2Ceil(ssParams.fetchWidth).W)

  val target = UInt(ssParams.vaddrBitsExtended.W) // 目标地址

  val rob_ptr = new RobPtr // 导致重定向的指令在 ROB 中的指针,用于 ROB 内部更新状态
  val ldq_ptr = new LdqPtr
  val stq_ptr = new StqPtr

  val flush_itself = Bool()

}


object RedirectBundle extends HasCircularQueuePtrHelper {
  def selectOldestRedirect(re: Seq[Valid[RedirectBundle]]): Vec[Bool] = {
    val compare_vec = (0 until re.length).map(i => (0 until i).map(j => isAfter(re(j).bits.rob_ptr, re(i).bits.rob_ptr)))
    val result_onehot = VecInit((0 until re.length).map(i => Cat((0 until re.length).map(j =>
      (if (j < i) !re(j).valid || compare_vec(i)(j)
      else if (j == i) re(i).valid
      else !re(j).valid || !compare_vec(j)(i))
    )).andR))
    result_onehot
  }
}



class CommitBundle(implicit p: Parameters) extends SSBundle {
  val pc = UInt(ssParams.xlen.W)
  val ftq_ptr = new FtqPtr
}

class FenceReq(implicit p: Parameters) extends SSBundle {
  val is_fence = Bool()
  val is_fence_i = Bool()
  val is_sfence = Bool()
  val sfence = new SfenceReq
}


class BackendToFrontendIO(implicit p: Parameters) extends SSBundle {
  val redirect = Valid(new RedirectBundle)
  val commit = Vec(ssParams.commitWidth, new CommitSignal)
  val hold_fetch = Bool()
  val fencei = Bool()
}


class FtqToBackendIO(implicit p: Parameters) extends SSBundle {
  // 这个包含1.单条指令的握手  整组指令的握手
  val ibuf = Vec(ssParams.decodeWidth, Decoupled(new IBufEntry))
  val frontend_idle = Bool()
}





