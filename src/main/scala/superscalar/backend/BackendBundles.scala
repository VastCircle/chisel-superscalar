package superscalar.backend

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.frontend._
import superscalar.RedirectBundle
import superscalar.backend.rob.RobPtr
import superscalar._
import superscalar.mmu.SfenceReq
import superscalar.lsu.LdqPtr
import superscalar.lsu.StqPtr
/**
 * Backend Bundles
 * 参照香山的设计，定义后端各个阶段的数据结构
 */
object BackendBundles {

  /**
   * 动态指令 (DynInst)
   * 类似香山的 DynInst，包含指令在后端流水线中需要的所有信息
   */
  class DynInst(implicit p: Parameters) extends SSBundle {
    private val backendParams = BackendParams()

    // ========== 基本信息 ==========
    val valid = Bool()
    val pc = UInt(ssParams.vaddrBitsExtended.W)
    val inst = UInt(32.W)

    // ========== ROB 和 FTQ 信息 ==========
    // val robIdx = UInt(backendParams.robIdxWidth.W)
    val  rob_ptr = new RobPtr


    val ftq_ptr = UInt(log2Ceil(ssParams.ftqSize).W)
    val ftq_offset = UInt(log2Ceil(ssParams.decodeWidth).W)

    // ========== 功能单元信息 ==========
    val fu_type = FUType()
    val fu_op_type = UInt(7.W)

    // ========== 源操作数 ==========
    val psrc = Vec(3, UInt(backendParams.pregIdxWidth.W))  // 物理寄存器索引
    val lsrc = Vec(3, UInt(backendParams.lregIdxWidth.W))  // 逻辑寄存器索引
    val src_type = Vec(3, UInt(2.W))  // 源操作数类型
    val src_ready = Vec(3, Bool())    // 源操作数就绪标志

    // ========== 目的操作数 ==========
    val pdest = UInt(backendParams.pregIdxWidth.W)  // 物理目的寄存器
    val ldest = UInt(backendParams.lregIdxWidth.W)  // 逻辑目的寄存器
    val old_pdest = UInt(backendParams.pregIdxWidth.W)  // 旧的物理寄存器（用于释放）
    val rf_wen = Bool()  // 寄存器写使能

    // ========== 立即数 ==========
    val imm = UInt(ssParams.xlen.W)

    // ========== 分支预测信息 ==========
    val pred_taken = Bool()
    val pred_target = UInt(ssParams.vaddrBitsExtended.W)

    // ========== 异常信息 ==========
    val exception_vec = UInt(16.W)

    // ========== LSU 相关 ==========
    val is_load = Bool()
    val is_store = Bool()
    val mem_width = UInt(3.W)

    // ========== 调试信息 ==========
    val debug_info = new Bundle {
      val issued = Bool()      // 是否已发射
      val executed = Bool()    // 是否已执行
      val committed = Bool()   // 是否已提交
    }
  }

  /**
   * 发射队列条目 (IssueQueueEntry)
   * 在发射队列中等待的指令
   */
  class IssueQueueEntry(implicit p: Parameters) extends SSBundle {
    private val backendParams = BackendParams()

    val valid = Bool()
    val uop = new DynInst()
    val src_ready = Vec(3, Bool())
  }

  /**
   * 执行结果 (ExuOutput)
   * 执行单元的输出
   */
  class ExuOutBundle(implicit p: Parameters) extends SSBundle {
    private val backendParams = BackendParams()

    // val valid = Bool()

    val uop = new MicroOp()                                    // 微操作（包含 pdst 等信息）

    val pdest = UInt(backendParams.pregIdxWidth.W)
    val data = UInt(ssParams.xlen.W)
    val rf_wen = Bool()

    val rob_ptr = new RobPtr // 导致重定向的指令在 ROB 中的指针,用于 ROB 内部更新状态
    // 分支/跳转信息
    val redirect = Valid(new RedirectBundle())

    // 异常信息
    val exception = Bool()
    val exception_vec = UInt(16.W)

    val debug_pc = UInt(ssParams.vaddrBitsExtended.W)

    // LSU 信息
    val mem_addr = UInt(ssParams.vaddrBitsExtended.W)

    val is_mmio = Bool()
    val sfence = Valid(new SfenceReq)


  }

  /**
   * 唤醒信号 (WakeupSignal)
   * 用于唤醒发射队列中等待的指令
   */
  class WakeupSignal(implicit p: Parameters) extends SSBundle {
    private val backendParams = BackendParams()

    val valid = Bool()
    val pdest = UInt(backendParams.pregIdxWidth.W)
  }

  /** Fixed-latency producer notification. Deliberately carries no result data. */
  class FastWakeupMeta(implicit p: Parameters) extends SSBundle {
    val pdest = UInt(log2Ceil(ssParams.numPregs).W)
    val producer_id = UInt(log2Ceil(ssParams.writebackWidth max 2).W)
    val rob_ptr = new RobPtr
  }

  /**
   * ROB 条目 (RobEntry)
   * ROB 中的指令条目
   */
  class RobEntry(implicit p: Parameters) extends SSBundle {
    private val backendParams = BackendParams()

    val valid = Bool()
    val pc = UInt(ssParams.vaddrBitsExtended.W)
    val inst = UInt(32.W)

    val pdest = UInt(backendParams.pregIdxWidth.W)
    val ldest = UInt(backendParams.lregIdxWidth.W)
    val old_pdest = UInt(backendParams.pregIdxWidth.W)
    val rf_wen = Bool()

    val executed = Bool()
    val exception = Bool()
    val exception_vec = UInt(16.W)

    val ftq_ptr = UInt(log2Ceil(ssParams.ftqSize).W)
    val ftq_offset = UInt(log2Ceil(ssParams.decodeWidth).W)
  }

  /**
   * 提交信号 (CommitSignal)
   * ROB 提交时的信号
   */
  class CommitSignal(implicit p: Parameters) extends SSBundle {
    private val backendParams = BackendParams()

    val valid = Bool()
    val rob_ptr = new RobPtr

    val pc = UInt(ssParams.vaddrBitsExtended.W)
    val inst = UInt(32.W)

    val pdest = UInt(backendParams.pregIdxWidth.W)
    val ldest = UInt(backendParams.lregIdxWidth.W)
    val old_pdest = UInt(backendParams.pregIdxWidth.W)
    val rf_wen = Bool()

    val exception = Bool()
    val exception_vec = UInt(16.W)

    val ftq_ptr = new superscalar.frontend.FtqPtr
    val uses_ldq = Bool()
    val uses_stq = Bool()
    val lq_idx = UInt(log2Ceil(backendParams.loadQueueSize).W)
    val stq_idx = UInt(log2Ceil(backendParams.storeQueueSize).W)

    // Difftest fields
    val is_rvc = Bool()              // Is compressed instruction (16-bit)
    val is_mmio = Bool()             // Is MMIO operation (skip difftest comparison)

    val is_br = Bool()
    val has_snapshot = Bool()
    val cfi_type = UInt(CFI_SZ.W)
    val actual_taken = Bool()
    val actual_target = UInt(ssParams.vaddrBitsExtended.W)
    val cfi_idx = UInt(log2Ceil(ssParams.fetchWidth).W)
    val resolved = Bool()

    val is_walk = Bool()
  }
}


class DecodeToRenameIO(implicit p: Parameters) extends SSBundle {

    val req = Decoupled(Vec(ssParams.decodeWidth, Valid(new MicroOp)))

}
