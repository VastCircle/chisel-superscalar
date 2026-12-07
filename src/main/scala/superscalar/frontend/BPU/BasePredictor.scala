package superscalar.frontend.BPU

import chisel3._
import chisel3.util._
import superscalar._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.frontend.FtqPtr

/**
 * 分支预测结果（保留用于兼容性）
 * 注意：新的预测器应该使用PredictorResponse
 */
class BranchPrediction(implicit p: Parameters) extends SSBundle()(p) {
  val valid           = Bool()  // 是否有效
  val taken           = Bool()  // 方向预测
  val is_br           = Bool()  // 是否是分支指令
  val is_jal          = Bool()  // 是否是JAL指令
  // Instruction-length metadata learned by IFU predecode. A final parcel
  // participates in prediction only when this metadata says it is RVC.
  val is_rvc           = Bool()
  val rvc_known        = Bool()
  val predicted_pc    = UInt(ssParams.vaddrBitsExtended.W)  // 预测的目标地址
  val stage = UInt(2.W)  // 预测器级数（1, 2, 或3）
  val ghr = UInt(ssParams.bpuGHRWidth.W)  // 预测时使用的GHR值（用于恢复）
}

/**
 * 分支预测更新（保留用于兼容性）
 * 注意：新的预测器应该使用PredictorUpdate
 */
class BranchPredictionUpdate(implicit p: Parameters) extends SSBundle()(p) {
  val pc = UInt(ssParams.vaddrBitsExtended.W)  // 取指块的起始pc
  val target = UInt(ssParams.vaddrBitsExtended.W)  // 目标pc
  val br_mask          = UInt(ssParams.bankWidth.W)
  val cfi_idx          = Valid(UInt(log2Ceil(ssParams.bankWidth).W))
  val cfi_taken        = Bool()
  val cfi_mispredicted = Bool()
  val cfi_is_br        = Bool()  // 条件分支指令
  val cfi_is_jal       = Bool()
  val cfi_is_jalr      = Bool()
  val rvc_mask          = UInt(ssParams.bankWidth.W)
  val rvc_known_mask     = UInt(ssParams.bankWidth.W)
  val meta             = UInt(ssParams.bpuMaxMetaLength.W)  // uBTB的meta数据
  val is_commit_update = Bool()
  val invalidate = Bool()
  val ghr = UInt(ssParams.bpuGHRWidth.W)  // 更新时使用的GHR值
  val stage = UInt(2.W)  // 哪个预测器级产生的预测
}

/**
 * 预测器请求Bundle
 */
class PredictorRequest(implicit p: Parameters) extends SSBundle {
  val pc = UInt(ssParams.vaddrBitsExtended.W)
  val ghr = UInt(ssParams.bpuGHRWidth.W)  // 全局分支历史（可选）
  val fetch_mask = UInt(ssParams.fetchWidth.W)  // 有效指令槽掩码
}

/**
 * 预测器响应Bundle
 * 支持多槽位预测：每个槽位都有独立的预测结果
 */
class PredictorResponse(implicit p: Parameters) extends SSBundle {
  val preds = Vec(ssParams.bankWidth, new BranchPrediction)  // 每个槽位的预测结果
  val ghr = UInt(ssParams.bpuGHRWidth.W)  // 预测时使用的GHR值
  val stage = UInt(2.W)  // 预测器阶段编号（1, 2, 或3）
  val ftq_ptr = new FtqPtr
  val redirect = Bool()
}

/**
 * 被选中的分支槽位预测信息
 * 用于 BPU 到 FTQ 的传递，只包含被选中槽位的信息
 */
class SelectedBranchPrediction(implicit p: Parameters) extends SSBundle {
  val pc = UInt(ssParams.vaddrBitsExtended.W)  // 取指块的起始pc
  val taken = Bool()  // 是否跳转
  val is_br = Bool()  // 是否是分支指令
  val is_jal = Bool()  // 是否是 JAL 指令
  val predicted_pc = UInt(ssParams.vaddrBitsExtended.W)  // 预测的目标地址
  val cfi_idx = Valid(UInt(log2Ceil(ssParams.bankWidth).W))  // 被选中槽位的索引
  val ghr = UInt(ssParams.bpuGHRWidth.W)  // 预测时使用的 GHR 值
  val stage = UInt(2.W)  // 预测器阶段编号
  val ftq_ptr = new FtqPtr
  val redirect = Bool()  // 是否需要重定向
}

/**
 * 预测器更新Bundle
 */
class PredictorUpdate(implicit p: Parameters) extends SSBundle {
  val pc = UInt(ssParams.vaddrBitsExtended.W)
  val target = UInt(ssParams.vaddrBitsExtended.W)
  val br_mask = UInt(ssParams.bankWidth.W)
  val cfi_idx = Valid(UInt(log2Ceil(ssParams.bankWidth).W))
  val cfi_taken = Bool()
  val cfi_mispredicted = Bool()
  val cfi_is_br = Bool()
  val cfi_is_jal = Bool()
  val cfi_is_jalr = Bool()
  val rvc_mask = UInt(ssParams.bankWidth.W)
  val rvc_known_mask = UInt(ssParams.bankWidth.W)
  val ghr = UInt(ssParams.bpuGHRWidth.W)
  val is_commit_update = Bool()
  val invalidate_ubtb = Bool()
  val invalidate_l1_btb = Bool()
  val meta = UInt(ssParams.bpuMaxMetaLength.W)  // 预测时的元数据
}

/**
 * 预测器标准IO接口
 *
 * 所有预测器都应该实现这个接口，确保可插拔性
 */
class BasePredictorIO(implicit p: Parameters) extends SSBundle {
  val doing_reset = Output(Bool())
  // 预测请求
  val req = Input(Valid(new PredictorRequest))

  // 预测响应（延迟由具体预测器决定）
  val resp = Output(new PredictorResponse)

  val meta = Output(UInt(ssParams.bpuMaxMetaLength.W))  // 元数据（用于更新）

  // 更新接口
  val update = Input(Valid(new PredictorUpdate))
  // BPU broadcasts a pulse only when every relevant predictor can accept it.
  val update_ready = Output(Bool())

  // ========= BPU 统一节拍控制 =========
  // BPU 作为总控单元，为每个 BPU stage 广播“本拍是否推进”的 fire 信号
  // 子预测器需要根据这些 fire 信号来推进 / 保持自己的对外流水线状态
  //
  // stage 编号约定：
  // - 0: BPU Stage 1（uBTB）
  // - 1: BPU Stage 2（GShare）
  // - 2: BPU Stage 3（PHT）
  //
  // 注意：预测器内部实现可以有更多细分流水级，这里只要求对 BPU 可见的
  // 对外接口按这些 fire/flush/ready 的节拍来推进 / 停拍即可。

  // 来自 BPU 的广播：本拍各个 stage 是否推进
  val stage_fire = Input(Vec(3, Bool()))

  // redirect/flush：来自 BPU/FTQ 的统一冲刷水印
  val flush = Input(Bool())

  // 汇总回 BPU：对于各个 stage，如果本拍 BPU 想 fire，
  // 预测器是否已经准备好一个对应的预测结果可以被消费。
  val stage_ready = Output(Vec(3, Bool()))



}

/**
 * 基础预测器抽象类
 *
 * 所有预测器都应该继承这个类并实现相应的方法
 *
 * 参照BOOM的BranchPredictorBank设计
 */
abstract class BasePredictor(implicit p: Parameters) extends SSModule {
  // 预测器延迟（周期数）
  val latency: Int

  // 元数据大小（位宽）
  val metaSize: Int

  // 预测器使用的存储资源（用于报告）
  val mems: Seq[(String, Int, Int)]  // (name, depth, width)

  // IO接口
  val io: BasePredictorIO
}

/**
 * Null预测器（用于禁用某个预测器）
 */
class NullPredictor(implicit p: Parameters) extends BasePredictor {
  val latency = 1
  val metaSize = 0
  val mems = Nil

  val io = IO(new BasePredictorIO()(p) {
  })

  io.doing_reset := false.B
  io.resp := 0.U.asTypeOf(new PredictorResponse)
  io.meta := 0.U
  io.update_ready := true.B
  io.stage_ready.foreach(_ := true.B)
}
