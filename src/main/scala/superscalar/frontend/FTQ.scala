package superscalar.frontend

import chisel3._
import chisel3.util._
import superscalar._
import org.chipsalliance.cde.config.Parameters
import utility._
import superscalar.common._
import superscalar.backend.BackendBundles.CommitSignal
import freechips.rocketchip.regmapper.RegField.w
import superscalar.frontend.BPU.{GHRUpdate, PredictorResponse, PredictorRequest, SelectedBranchPrediction}
import superscalar.RedirectBundle.selectOldestRedirect






//  ftq 的子队列
//  1. pc
//  2. predi  bpu预测的数据
//  3. wb  ifu 写回的数据




/**
 * FTQ Entry - 存储 BPU 预测结果和取指信息
 */
class FtqPcEntry(implicit p: Parameters) extends SSBundle {

  val start_pc       = UInt(ssParams.vaddrBitsExtended.W)  // 取指块起始PC
  val cfi_idx        = Valid(UInt(log2Ceil(ssParams.fetchWidth).W))
  val pred_target     = UInt(ssParams.vaddrBitsExtended.W)
  val raw_pred_valid = UInt(ssParams.bankWidth.W)
  val raw_pred_taken = UInt(ssParams.bankWidth.W)

  def to_ifu_bundle = {
    val ifu_bundle = Wire(new IFURequestBundle)
    val idx = start_pc(
      log2Ceil(ssParams.fetchWidth) + log2Ceil(ssParams.coreInstBytes) - 1,
      log2Ceil(ssParams.coreInstBytes)
    )
    val fetch_mask = (((1 << ssParams.fetchWidth) - 1).U << idx)(ssParams.fetchWidth - 1, 0)
    val bank_aligned = ~(~start_pc | (ssParams.fetchBytes - 1).U)
    ifu_bundle.start_pc := this.start_pc
    ifu_bundle.fall_through_pc := bank_aligned + ssParams.fetchBytes.U
    ifu_bundle.fetch_mask := fetch_mask
    ifu_bundle.cfi_idx := this.cfi_idx
    ifu_bundle.pred_target := this.pred_target
    ifu_bundle.raw_pred_valid := raw_pred_valid
    ifu_bundle.raw_pred_taken := raw_pred_taken
    ifu_bundle
  }

  // val fallThroughPC = UInt(ssParams.vaddrBitsExtended.W)  // 顺序执行的下一个PC
  // val fetchMask     = UInt(ssParams.fetchWidth.W)         // 有效指令槽掩码
  // val cfi_idx       = Valid(UInt(log2Ceil(ssParams.fetchWidth).W))

}



/**
 * FTQ 预测信息 Entry - 存储各 stage 的预测结果
 */
class FtqPredEntry(implicit p: Parameters) extends SSBundle {
  val owner = new FtqPtr
  val stage1_pred = Valid(new SelectedBranchPrediction)  // S1 预测结果（被选中的槽位）
  val stage2_pred = Valid(new SelectedBranchPrediction)  // S2 预测结果（被选中的槽位）
  val stage3_pred = Valid(new SelectedBranchPrediction)  // S3 预测结果（被选中的槽位）
  val winner_stage = UInt(2.W)  // 当前 winner 是哪个 stage（1/2/3）
}


class FTQWbEntry(implicit p: Parameters) extends SSBundle {
  val pcs = Vec(ssParams.fetchWidth, UInt(ssParams.vaddrBitsExtended.W))
  val br_mask = Vec(ssParams.fetchWidth, Bool())  // 分支指令掩码

  val jmp_info = Valid(Vec(3, Bool()))  // [isJalr, isCall, isRet]
  val jmp_offset = UInt(log2Ceil(ssParams.fetchWidth).W)  // 跳转指令在 fetchWidth 中的位置
  val jal_target = UInt(ssParams.vaddrBitsExtended.W)  // JAL 目标地址

  val cfi_idx = Valid(UInt(log2Ceil(ssParams.fetchWidth).W))  // 控制流指令位置
  val inst_mask = UInt(ssParams.fetchWidth.W)  // 有效指令掩码
  // Per-parcel instruction-length information produced by IFU predecode.
  // rvcKnownMask distinguishes an absent parcel from a known RVI parcel.
  val rvc_mask = UInt(ssParams.fetchWidth.W)
  val rvc_known_mask = UInt(ssParams.fetchWidth.W)

  // 辅助方法：判断是否有各类跳转
  def has_jal = jmp_info.valid && !jmp_info.bits(0)
  def has_jalr = jmp_info.valid && jmp_info.bits(0)
  def has_call = jmp_info.valid && jmp_info.bits(1)
  def has_ret = jmp_info.valid && jmp_info.bits(2)

  // Rebuild one FTQ entry from the slots that own `owner`. A BOOM-style edge
  // instruction may share an IFU packet with the following FTQ entry, so the
  // packet's physical slot index is not necessarily this entry's offset.
  def fromIfuWriteback(ifu_resp: FtqRespBundle, owner: FtqPtr): Unit = {
    val br_info = ifu_resp.br_info
    val owned_slot = VecInit((0 until ssParams.fetchWidth).map(i =>
      ifu_resp.inst_mask(i) && ifu_resp.ftq_ptr(i) === owner
    ))
    val owned_offset = VecInit((0 until ssParams.fetchWidth).map { offset =>
      VecInit((0 until ssParams.fetchWidth).map(i =>
        owned_slot(i) && ifu_resp.ftq_offset(i) === offset.U
      )).asUInt.orR
    })

    for (offset <- 0 until ssParams.fetchWidth) {
      val at_offset = (0 until ssParams.fetchWidth).map(i =>
        owned_slot(i) && ifu_resp.ftq_offset(i) === offset.U
      )
      this.pcs(offset) := Mux1H(at_offset.zip(ifu_resp.pcs))
      this.br_mask(offset) := Mux1H(at_offset.zip(br_info.map(_.cfi_type === CFI_BR)))
    }

    // 提取跳转指令信息（JAL/JALR）
    val jmp_mask = VecInit(br_info.zipWithIndex.map { case (br, i) =>
      owned_slot(i) && (br.cfi_type === CFI_JAL || br.cfi_type === CFI_JALR)
    })

    this.jmp_info.valid := jmp_mask.asUInt.orR

    // 使用 ParallelPriorityMux 找到第一个跳转指令的信息
    this.jmp_info.bits := Mux1H(jmp_mask.zip(br_info.map(br =>
      VecInit(br.cfi_type === CFI_JALR, br.is_call, br.is_ret)
    )))

    // 找到第一个跳转指令的位置
    this.jmp_offset := Mux1H(jmp_mask.zip(ifu_resp.ftq_offset))

    // JAL 目标地址
    this.jal_target := ifu_resp.jal_target

    // 控制流指令位置保留 FTQ entry 内的 halfword offset。
    val cfi_mask = VecInit((0 until ssParams.fetchWidth).map(i =>
      owned_slot(i) && ifu_resp.pred_taken(i)
    ))
    this.cfi_idx.valid := cfi_mask.asUInt.orR
    this.cfi_idx.bits := Mux1H(cfi_mask.zip(ifu_resp.ftq_offset))

    // 有效指令掩码
    this.inst_mask := owned_offset.asUInt
    this.rvc_mask := VecInit((0 until ssParams.fetchWidth).map { offset =>
      val at_offset = (0 until ssParams.fetchWidth).map { i =>
        owned_slot(i) && ifu_resp.ftq_offset(i) === offset.U
      }
      Mux1H(at_offset.zip(ifu_resp.is_rvc))
    }).asUInt
    this.rvc_known_mask := owned_offset.asUInt
  }

  // 将写回信息转换为预译码信息（用于重定向时）
  def toPd(offset: UInt) = {
    require(offset.getWidth == log2Ceil(ssParams.fetchWidth))
    val pd = Wire(new BranchDecodeSignals)

    val is_br = br_mask(offset)
    val is_jalr = offset === jmp_offset && jmp_info.valid && jmp_info.bits(0)
    val is_jal = offset === jmp_offset && jmp_info.valid && !jmp_info.bits(0)

    pd.cfi_type := Mux(is_jalr, CFI_JALR,
                   Mux(is_jal, CFI_JAL,
                   Mux(is_br, CFI_BR, CFI_X)))

    pd.is_call := offset === jmp_offset && jmp_info.valid && jmp_info.bits(1)
    pd.is_ret := offset === jmp_offset && jmp_info.valid && jmp_info.bits(2)
    pd.target := Mux(offset === jmp_offset && is_jal, jal_target, 0.U)

    pd
  }
}


class FtqPtr(entries: Int) extends CircularQueuePtr[FtqPtr](
      entries
    ) {
  def this()(implicit p: Parameters) = this(p(SSCoreParamsKey).ftqSize)
}

object FtqPtr {
  def apply(f: Bool, v: UInt)(implicit p: Parameters): FtqPtr = {
    val ptr = Wire(new FtqPtr)
    ptr.flag  := f
    ptr.value := v
    ptr
  }
  def inverse(ptr: FtqPtr)(implicit p: Parameters): FtqPtr =
    apply(!ptr.flag, ptr.value)
}

class FtqBpuFlushInfo(implicit p: Parameters) extends SSBundle with HasCircularQueuePtrHelper {
  val s2 = Valid(new FtqPtr)
  val s3 = Valid(new FtqPtr)

  def shouldFlushBy(src: Valid[FtqPtr], idx: FtqPtr): Bool =
    src.valid && !isAfter(src.bits, idx)

  def shouldFlushByStage2(idx: FtqPtr): Bool = shouldFlushBy(s2, idx)
  def shouldFlushByStage3(idx: FtqPtr): Bool = shouldFlushBy(s3, idx)
}


/**
//  * FTQ 分配结果
//  */
// class FTQAllocResp(implicit p:Parameters) extends SSBundle {
//   val valid = Bool()
//   // val ftqIdx = UInt(log2Ceil(ssParams.ftqSize).W)
//   val ftqPtr = new FtqPtr
// }

class FtqToIfuIO(implicit p: Parameters) extends SSBundle {
  // val ftqIdx = UInt(log2Ceil(ssParams.ftqSize).W)
  val ftq_ptr = new FtqPtr
  val redirect = Valid(new RedirectBundle)
  val flush_from_bpu = new FtqBpuFlushInfo
  val req = Decoupled(new IFURequestBundle)

}


class FtqToIcacheIO(implicit p: Parameters) extends SSBundle {

  val req = Decoupled(new IcacheRequestBundle)
  val redirect = Valid(new RedirectBundle)

}

class UpdateBpuBundle(implicit p: Parameters) extends SSBundle {
  val ftq_ptr = new FtqPtr
  // False BTB hits are repaired from the prediction snapshot owned by this
  // FTQ generation. Each table has a separate invalidation bit because the
  // stage-2 BTB needs its saved way metadata while the uBTB is tag searched.
  val invalidate_ubtb = Bool()
  val invalidate_l1_btb = Bool()
  val actual_taken = Bool()
  val actual_target = UInt(ssParams.vaddrBitsExtended.W)
  val cfi_idx = Valid(UInt(log2Ceil(ssParams.fetchWidth).W))
  val cfi_mispredicted = Bool()
  val cfi_is_br = Bool()
  val cfi_is_jal = Bool()
  val cfi_is_jalr = Bool()
  val rvc_mask = UInt(ssParams.bankWidth.W)
  val rvc_known_mask = UInt(ssParams.bankWidth.W)

  // 多级预测器更新支持
  val ghr = UInt(ssParams.bpuGHRWidth.W)  // 更新时使用的GHR值
  val is_commit_update = Bool()  // 是否是提交后的更新
  val br_mask = UInt(ssParams.bankWidth.W)  // 分支指令掩码
  val cfi_taken = Bool()  // 控制流指令是否跳转
  val pc = UInt(ssParams.vaddrBitsExtended.W)  // PC值
  // 来自 BPU 预测阶段的 meta 快照（各子预测器 FooMeta 串接而成）
  val meta = UInt(ssParams.bpuMaxMetaLength.W)
  val stage1_meta = UInt(ssParams.bpuMaxMetaLength.W)
  val stage2_meta = UInt(ssParams.bpuMaxMetaLength.W)
}

class FtqToBpuIO(implicit p: Parameters) extends SSBundle {
  // 有些是直接valid 的 ， 有些是直接传递的
  val ftq_ptr = Output(new FtqPtr)
  val redirect = Valid(new RedirectBundle)
  val update = Decoupled(new UpdateBpuBundle) // Ownership transfers on fire.
  val commit_history = Valid(new GHRUpdate)
  val redirect_history = Valid(UInt(ssParams.bpuGHRWidth.W))
}


class FtqDebugBundle(implicit p: Parameters) extends SSBundle {
  val bpu_ptr = new FtqPtr
  val ifu_ptr = new FtqPtr
  val commit_ptr = new FtqPtr
  val num_valid = UInt(log2Ceil(ssParams.ftqSize + 1).W)
  val num_fetched = UInt(log2Ceil(ssParams.ftqSize + 1).W)
}


class IFURequestBundle(implicit p: Parameters) extends SSBundle {

  val start_pc       = UInt(ssParams.vaddrBitsExtended.W)  // 取指块起始PC
  val fall_through_pc = UInt(ssParams.vaddrBitsExtended.W)  // 顺序执行的下一个PC
  val fetch_mask     = UInt(ssParams.fetchWidth.W)         // 有效指令槽掩码
  val cfi_idx       = Valid(UInt(log2Ceil(ssParams.fetchWidth).W)) //
  val pred_target    = UInt(ssParams.vaddrBitsExtended.W)
  val raw_pred_valid = UInt(ssParams.bankWidth.W)
  val raw_pred_taken = UInt(ssParams.bankWidth.W)

}



class IcacheRequestBundle(implicit p: Parameters) extends SSBundle {

  val start_pc       = UInt(ssParams.vaddrBitsExtended.W)  // 取指块起始PC
  val fall_through_pc = UInt(ssParams.vaddrBitsExtended.W)  // 顺序执行的下一个PC
  val fetch_mask     = UInt(ssParams.fetchWidth.W)         // 有效指令槽掩码
  val cfi_idx       = Valid(UInt(log2Ceil(ssParams.fetchWidth).W))
  val pred_target    = UInt(ssParams.vaddrBitsExtended.W)

}


class BpuToFtqBundle(implicit p: Parameters) extends SSBundle {

  // val startPC       = UInt(ssParams.vaddrBitsExtended.W)  // 取指块起始PC
  // val fallThroughPC = UInt(ssParams.vaddrBitsExtended.W)  // 顺序执行的下一个PC
  // val fetchMask     = UInt(ssParams.fetchWidth.W)         // 有效指令槽掩码

  // val cfi_idx   = Valid(UInt(log2Ceil(ssParams.fetchWidth).W)) //

  // // 多级预测器支持：GHR副本（用于重定向时恢复）
  // val ghr = UInt(ssParams.bpuGHRWidth.W)  // 预测时使用的GHR值

  // // 本次预测对应的 meta 快照（目前主要来自 uBTB / L1BTB 等子预测器）
  val meta = UInt(ssParams.bpuMaxMetaLength.W)
  val stage1_meta = UInt(ssParams.bpuMaxMetaLength.W)
  val stage2_meta = UInt(ssParams.bpuMaxMetaLength.W)


  // 各 stage 的预测结果（每个 stage 独立，只包含被选中的槽位信息）
  val stage1_pred = Valid(new SelectedBranchPrediction)  // S1 预测结果

  val stage2_pred = Valid(new SelectedBranchPrediction)  // S2 预测结果

  // Stage2 覆盖时携带同一个 FTQ entry 的 Stage1 快照，避免在同步 SRAM
  // 的写回当拍再读取旧 entry。
  val stage2_stage1_pred = Valid(new SelectedBranchPrediction)
  val stage2_stage1_meta = UInt(ssParams.bpuMaxMetaLength.W)
  val stage2_raw_valid = UInt(ssParams.bankWidth.W)
  val stage2_raw_taken = UInt(ssParams.bankWidth.W)

  def selected_stage_pred = PriorityMux(Seq((stage2_pred.valid && stage2_pred.bits.redirect) -> stage2_pred,
                                        stage1_pred.valid ->stage1_pred ))

  def selected_stage  = PriorityMux(Seq((stage2_pred.valid && stage2_pred.bits.redirect) -> 2.U,
                                  stage1_pred.valid -> 1.U))


}

/**
 * BPU stage results have different ownership contracts:
 * - S1 allocates a new FTQ entry and therefore consumes queue capacity.
 * - S2 updates an existing FTQ entry identified by its carried FTQ pointer.
 *
 * Keeping them on independent Decoupled channels prevents FTQ-full backpressure
 * from delaying an S2 override until the speculative S1 path reaches IFU.
 */
class BpuToFtqIO(implicit p: Parameters) extends SSBundle {
  val s1 = Decoupled(new BpuToFtqBundle)
  val s2 = Decoupled(new BpuToFtqBundle)
}




/**
 * FTQ - Fetch Target Queue
 *
 * 解耦 BPU 和 IFU：
 * - BPU 将预测结果写入 FTQ
 * - IFU 从 FTQ 读取目标地址进行取指
 * - 后端执行后更新 FTQ 中的条目
 *
 * 设计特点：
 * 1. 循环队列，支持乱序提交
 * 2. 每个条目对应一个取指块（fetch block）
 * 3. 支持重定向时清空队列
 */
class FTQ(implicit p: Parameters) extends SSModule()(p) with HasCircularQueuePtrHelper {
  val io = IO(new Bundle {


    val from_bpu = Flipped(new BpuToFtqIO)

    val to_bpu = new FtqToBpuIO

    val to_ifu = new FtqToIfuIO
    val to_icache = new FtqToIcacheIO

    val from_ifu = Flipped(Decoupled(new FtqRespBundle))
    // ========== 后端接口 ==========
    // 后端提交接口
    val from_backend = Flipped(new BackendToFrontendIO)

  })

  // ftq表项指针
  val bpu_ptr, ifu_ptr, ifu_wb_ptr, commit_ptr = RegInit(FtqPtr(false.B, 0.U))

  val valid = RegInit(VecInit(Seq.fill(ssParams.ftqSize)(false.B)))

  // 计数器
  val valid_entries = dontTouch(distanceBetween(bpu_ptr, commit_ptr))

  dontTouch(commit_ptr)
  dontTouch(ifu_wb_ptr)
  dontTouch(ifu_ptr)

  // ftq 和 bpu 的交互
  // ========== BPU 分配 ==========
  // TODO:还有一个条件是有条目可以提交，释放空间后也是有有效空间的
  val can_alloc = valid_entries < ssParams.ftqSize.U

  dontTouch(can_alloc)

  // FTQ is intentionally implemented as a register array. These entries are
  // small, have multiple logical readers, and are on the frontend timing path;
  // forcing them into a single SRAM port would require extra replication or
  // arbitration without reducing the functional read latency.
  val ftq_pc_mem = Module(new SyncDataModuleTemplate(
    new FtqPcEntry,
    ssParams.ftqSize,
    numRead = 2,  // IFU 读取 + BPU 更新读取
    numWrite = 2, // Stage1 分配 + Stage2 更新
    useSram = false
  ))

  // val ftq_predi_mem = Module(new SyncDataModuleTemplate(
  //   new ftq_predi_entry,
  //   ssParams.ftqSize,
  //   numRead = 2,  // IFU 读取 + BPU 更新读取
  //   numWrite = 1, // BPU 写入
  // ))

  val ftq_wb_mem = Module(new SyncDataModuleTemplate(
    new FTQWbEntry,
    ssParams.ftqSize,
    numRead = 1,  // 写回读取
    numWrite = 2, // Normal packet uses one port; an edge packet uses two.
    useSram = false
  ))

  // FTQ 预测信息存储：存储各 stage 的预测结果
  val ftq_pred_mem = Module(new SyncDataModuleTemplate(
    new FtqPredEntry,
    ssParams.ftqSize,
    numRead = 2,  // 提交/调试读取 + false-hit generation lookup
    numWrite = 2, // Stage1 分配 + Stage2 覆盖
    useSram = false
  ))
  ftq_pred_mem.io.raddr(0) := commit_ptr.value

  // FTQ meta 子队列：每个 entry 存一份来自 BPU 的 meta 快照
  class FtqMetaEntry(implicit p: Parameters) extends SSBundle {
    val owner = new FtqPtr
    val meta = UInt(ssParams.bpuMaxMetaLength.W)
    val stage1_meta = UInt(ssParams.bpuMaxMetaLength.W)
    val stage2_meta = UInt(ssParams.bpuMaxMetaLength.W)
  }

  val ftq_meta_mem = Module(new SyncDataModuleTemplate(
    new FtqMetaEntry,
    ssParams.ftqSize,
    numRead = 1,  // 提交阶段读取
    numWrite = 2, // Stage1 分配 + Stage2 覆盖
    useSram = false
  ))

  val commit_tracker = Module(new FtqCommitTracker)
  commit_tracker.io.head := commit_ptr
  val commitqueue = commit_tracker.io.done
  dontTouch(commitqueue)
  for (i <- 0 until ssParams.commitWidth) {
    val c = io.from_backend.commit(i)
    val event = commit_tracker.io.commits(i)
    event.valid := c.valid
    event.bits.ftq_ptr := c.ftq_ptr
    event.bits.pc := c.pc
    event.bits.is_walk := c.is_walk
    event.bits.is_cfi := c.is_br
    event.bits.resolved := c.resolved
    event.bits.cfi_type := c.cfi_type
    event.bits.taken := c.actual_taken
    event.bits.target := c.actual_target
  }
  require(ssParams.commitWidth <= ssParams.bankWidth,
    "Committed history must represent every ROB commit lane")
  val committed_conditional = VecInit((0 until ssParams.bankWidth).map { lane =>
    if (lane < ssParams.commitWidth) {
      val c = io.from_backend.commit(lane)
      c.valid && !c.is_walk && c.is_br && c.resolved && c.cfi_type === CFI_BR
    } else false.B
  }).asUInt
  val committed_taken = VecInit((0 until ssParams.bankWidth).map { lane =>
    if (lane < ssParams.commitWidth) io.from_backend.commit(lane).actual_taken else false.B
  }).asUInt
  io.to_bpu.commit_history.valid := committed_conditional.orR
  io.to_bpu.commit_history.bits.br_num := PopCount(committed_conditional)
  io.to_bpu.commit_history.bits.branch_mask := committed_conditional
  io.to_bpu.commit_history.bits.taken_bits := committed_taken & committed_conditional
  io.to_bpu.redirect_history := commit_tracker.io.redirect_history

  // val committed = RegInit(VecInit(Seq.fill(ssParams.ftqSize)(false.B)))
  // TODO: 由于sram 内层做了bypass , 所以同一个cycle 的读写能够在下一个cycle 读出有效数据

  // ========== 覆盖预测比较逻辑 ==========

  // ========== BPU 预测结果处理 ==========
  val bpu_s1_bundle = io.from_bpu.s1.bits
  val bpu_s2_bundle = io.from_bpu.s2.bits

  // 根据 stage 字段确定对应的 ftqPtr
  // val currentFtqPtr = Mux(
  //   bpuBundle.stage === 1.U, bpuBundle.stage1Pred.bits.ftqPtr,
  //   Mux(bpuBundle.stage === 2.U, bpuBundle.stage2Pred.bits.ftqPtr, bpuBundle.stage3Pred.bits.ftqPtr)
  // )

  val stage1_entry = WireInit(0.U.asTypeOf(new FtqPredEntry))
  stage1_entry.owner := bpu_s1_bundle.stage1_pred.bits.ftq_ptr
  stage1_entry.stage1_pred := bpu_s1_bundle.stage1_pred
  stage1_entry.winner_stage := 1.U

  val stage2_entry = WireInit(0.U.asTypeOf(new FtqPredEntry))
  stage2_entry.owner := bpu_s2_bundle.stage2_pred.bits.ftq_ptr
  stage2_entry.stage1_pred := bpu_s2_bundle.stage2_stage1_pred
  stage2_entry.stage2_pred := bpu_s2_bundle.stage2_pred
  stage2_entry.winner_stage := Mux(bpu_s2_bundle.stage2_pred.bits.redirect, 2.U, 1.U)



  // 检查是否需要 redirect（如果 winnerStage 变化，或者预测结果与之前不同）
  // val needRedirect = (winnerStage =/= entryPreds.winnerStage) && finalPred.valid

  // 生成 BPU redirect
  val bpu_redirect = WireInit(0.U.asTypeOf(Valid(new RedirectBundle)))

  // bpuRedirect.valid := select_bpu_resp.bits.redirect && io.fromBpu.fire

  // when(needRedirect) {
  //   bpuRedirect.bits.ftqPtr := currentFtqPtr
  //   // 从 finalPred 中提取 target 和 cfi_idx
  //   val redirects = (0 until ssParams.bankWidth).map { i =>
  //     finalPred.bits.preds(i).taken &&
  //     (finalPred.bits.preds(i).is_jal || (finalPred.bits.preds(i).is_br && finalPred.bits.preds(i).taken))
  //   }
  //   val redirect_idx = PriorityEncoder(VecInit(redirects))
  //   val redirect_target = Mux1H(VecInit(redirects), finalPred.bits.preds.map(_.predicted_pc))

  //   bpuRedirect.bits.target := redirect_target
  //   bpuRedirect.bits.cfi_idx := redirect_idx
  //   bpuRedirect.bits.taken := redirects.reduce(_ || _)
  //   bpuRedirect.bits.mispredict := true.B  // BPU 覆盖重定向
  //   bpuRedirect.bits.cfi_type := DontCare  // TODO: 从 finalPred 中提取
  //   bpuRedirect.bits.uop := DontCare
  //   bpuRedirect.bits.robPtr := DontCare
  // }

  val bpu_stage2_update = io.from_bpu.s2.fire && bpu_s2_bundle.stage2_pred.valid
  val bpu_stage2_override = bpu_stage2_update &&
    bpu_s2_bundle.stage2_pred.bits.redirect
  // S2 is the authoritative result for this cycle. Do not allocate the
  // younger S1 result alongside it: it belongs to the path being overridden.
  val bpu_stage1_alloc = io.from_bpu.s1.fire && bpu_s1_bundle.stage1_pred.valid &&
    !bpu_stage2_override

  // Stage1 allocates a new entry. Stage2 updates the older entry in place.
  ftq_pred_mem.io.wen(0) := bpu_stage1_alloc
  ftq_pred_mem.io.waddr(0) := bpu_s1_bundle.stage1_pred.bits.ftq_ptr.value
  ftq_pred_mem.io.wdata(0) := stage1_entry
  ftq_pred_mem.io.wen(1) := bpu_stage2_update
  ftq_pred_mem.io.waddr(1) := bpu_s2_bundle.stage2_pred.bits.ftq_ptr.value
  ftq_pred_mem.io.wdata(1) := stage2_entry

  // Keep stage-specific metadata so commit can train every predictor.
  val stage1_meta_entry = WireInit(0.U.asTypeOf(new FtqMetaEntry))
  stage1_meta_entry.owner := bpu_s1_bundle.stage1_pred.bits.ftq_ptr
  stage1_meta_entry.meta := bpu_s1_bundle.stage1_meta
  stage1_meta_entry.stage1_meta := bpu_s1_bundle.stage1_meta
  stage1_meta_entry.stage2_meta := 0.U
  val stage2_meta_entry = WireInit(0.U.asTypeOf(new FtqMetaEntry))
  stage2_meta_entry.owner := bpu_s2_bundle.stage2_pred.bits.ftq_ptr
  stage2_meta_entry.stage1_meta := bpu_s2_bundle.stage2_stage1_meta
  stage2_meta_entry.stage2_meta := bpu_s2_bundle.stage2_meta
  stage2_meta_entry.meta := bpu_s2_bundle.stage2_stage1_meta | bpu_s2_bundle.stage2_meta

  ftq_meta_mem.io.wen(0) := bpu_stage1_alloc
  ftq_meta_mem.io.waddr(0) := bpu_s1_bundle.stage1_pred.bits.ftq_ptr.value
  ftq_meta_mem.io.wdata(0) := stage1_meta_entry
  ftq_meta_mem.io.wen(1) := bpu_stage2_update
  ftq_meta_mem.io.waddr(1) := bpu_s2_bundle.stage2_pred.bits.ftq_ptr.value
  ftq_meta_mem.io.wdata(1) := stage2_meta_entry

  // One slot is reserved for every synchronous FTQ metadata read in flight.
  // Both training and IFU correction produce their complete packet next cycle.
  val update_queue = Module(new Queue(new UpdateBpuBundle, 4, pipe = true))
  val update_read_pending = Wire(Bool())
  val update_read_ready = update_queue.io.count +& update_read_pending.asUInt < 4.U
  io.from_ifu.ready := update_read_ready

  // ========== 统一处理 redirect ==========
  val backend_redirect = io.from_backend.redirect
  val s0_backend_redirect = backend_redirect.valid
  val ifu_correction = io.from_ifu.fire && io.from_ifu.bits.correction.valid &&
    !backend_redirect.valid && !io.from_backend.fencei
  val correction = io.from_ifu.bits.correction.bits
  val false_hit_correction = ifu_correction && correction.cfi_type === CFI_X && !correction.taken

  // Read the prediction snapshot using the correction's exact FTQ index. It
  // identifies which stage produced the stale CFI; the L1BTB records an
  // exact-key false-hit filter and does not depend on a reusable SRAM way.
  ftq_pred_mem.io.raddr(1) := Mux(false_hit_correction, correction.ftq_ptr.value, 0.U)
  val false_hit_correction_pending = RegNext(false_hit_correction, init = false.B)
  val false_hit_correction_reg = RegEnable(
    correction,
    0.U.asTypeOf(new IFUPredictionCorrection),
    false_hit_correction
  )
  val frontend_redirect = Wire(Valid(new RedirectBundle))
  frontend_redirect := backend_redirect
  when (ifu_correction) {
    // This redirect only repairs frontend state; no ROB flush is generated.
    frontend_redirect.valid := true.B
    frontend_redirect.bits := 0.U.asTypeOf(new RedirectBundle)
    frontend_redirect.bits.ftq_ptr := correction.ftq_ptr
    frontend_redirect.bits.cfi_idx := correction.offset
    frontend_redirect.bits.target := correction.target
    frontend_redirect.bits.taken := correction.taken
    frontend_redirect.bits.cfi_type := correction.cfi_type
    frontend_redirect.bits.mispredict := true.B
    frontend_redirect.bits.flush_itself := false.B
    assert(distanceBetween(correction.ftq_ptr, commit_ptr) < valid_entries,
      "IFU prediction correction no longer owns an allocated FTQ entry")
  }

  // 主要是要更新指针
  val bpu_update_ready = !frontend_redirect.valid && !RegNext(frontend_redirect.valid)
  io.from_bpu.s1.ready := can_alloc && bpu_update_ready
  io.from_bpu.s2.ready := bpu_update_ready
  io.to_bpu.ftq_ptr := Mux(bpu_stage1_alloc, bpu_ptr + 1.U, bpu_ptr)

  // 通过 io.toBpu.redirect 发送回 BPU
  io.to_bpu.redirect := frontend_redirect

  // Every ROB lane records its CFI in the original FTQ generation. Drain the
  // completed head through the existing scalar predictor port, without dropping
  // simultaneous commits or releasing their prediction-time metadata early.
  val commit_update = commit_tracker.io.training.bits
  val commit_update_valid = commit_tracker.io.training.valid && bpu_update_ready && update_read_ready
  commit_tracker.io.train_issue := commit_update_valid
  val commit_update_reg = RegEnable(
    commit_update,
    0.U.asTypeOf(new FtqTrainingRecord),
    commit_update_valid
  )
  val commit_update_pending = RegNext(commit_update_valid, init = false.B)

  if (p(superscalar.perf.PerformanceAnalysisEnabledKey)) {
    import superscalar.perf._
    val observation = WireDefault(0.U.asTypeOf(Valid(new BpuPerformancePrediction)))
    chisel3.util.experimental.BoringUtils.addSink(
      observation, BpuCommitPerformanceMonitor.predictionName, disableDedup = true
    )
    val monitor = Module(new BpuCommitPerformanceMonitor)
    monitor.io.allocate.valid := bpu_stage1_alloc
    monitor.io.allocate.bits := bpu_s1_bundle.stage1_pred.bits.ftq_ptr
    monitor.io.prediction := observation
    for (i <- 0 until ssParams.commitWidth) {
      val c = io.from_backend.commit(i)
      monitor.io.commits(i).valid := c.valid && !c.is_walk && c.is_br && c.resolved
      monitor.io.commits(i).conditional := c.cfi_type === CFI_BR
      monitor.io.commits(i).ftq_ptr := c.ftq_ptr
      monitor.io.commits(i).pc := c.pc
      monitor.io.commits(i).slot := c.cfi_idx
      monitor.io.commits(i).taken := c.actual_taken
      monitor.io.commits(i).is_rvc := c.is_rvc
      monitor.io.commits(i).training_selected := c.valid && !c.is_walk && c.is_br && c.resolved
    }
    PerformanceAnalysis.observe("bpu_commit", BpuCommitPerformanceMonitor.eventNames.zip(monitor.io.events))
    PerformanceAnalysis.observe("bpu_training", Seq(
      "updates_sent" -> commit_update_pending.asUInt,
      "conditional_updates_sent" -> (commit_update_pending && commit_update_reg.cfi_type === CFI_BR).asUInt
    ))
  }

  val bpu_update = Wire(Valid(new UpdateBpuBundle))
  bpu_update.valid := commit_update_pending || false_hit_correction_pending
  bpu_update.bits.ftq_ptr := commit_update_reg.ftq_ptr
  bpu_update.bits.invalidate_ubtb := false.B
  bpu_update.bits.invalidate_l1_btb := false.B
  bpu_update.bits.actual_taken := commit_update_reg.actual_taken
  bpu_update.bits.actual_target := commit_update_reg.actual_target
  bpu_update.bits.cfi_idx.valid := true.B
  bpu_update.bits.cfi_idx.bits := commit_update_reg.cfi_idx
  bpu_update.bits.cfi_mispredicted := false.B
  bpu_update.bits.cfi_is_br := commit_update_reg.cfi_type === CFI_BR
  bpu_update.bits.cfi_is_jal := commit_update_reg.cfi_type === CFI_JAL
  bpu_update.bits.cfi_is_jalr := commit_update_reg.cfi_type === CFI_JALR
  // The synchronous read must be issued with the same FTQ generation as the
  // training record. `commitPtr` is only the queue head and can advance or
  // wrap while a record waits for its writeback; using it here can associate
  // a committed CFI with another entry's RVC metadata.
  bpu_update.bits.rvc_mask := ftq_wb_mem.io.rdata(0).rvc_mask
  bpu_update.bits.rvc_known_mask := ftq_wb_mem.io.rdata(0).rvc_known_mask
  bpu_update.bits.ghr := 0.U
  bpu_update.bits.is_commit_update := bpu_update.valid
  bpu_update.bits.br_mask := Mux(
    commit_update_reg.cfi_type === CFI_BR,
    UIntToOH(commit_update_reg.cfi_idx, ssParams.bankWidth),
    0.U
  )
  bpu_update.bits.cfi_taken := commit_update_reg.actual_taken
  bpu_update.bits.pc := commit_update_reg.pc & (~((ssParams.fetchBytes - 1).U(ssParams.vaddrBitsExtended.W)))
  bpu_update.bits.meta := ftq_meta_mem.io.rdata(0).meta
  bpu_update.bits.stage1_meta := ftq_meta_mem.io.rdata(0).stage1_meta
  bpu_update.bits.stage2_meta := ftq_meta_mem.io.rdata(0).stage2_meta

  val false_hit_prediction = ftq_pred_mem.io.rdata(1)
  val false_hit_generation_matches = false_hit_prediction.owner === false_hit_correction_reg.ftq_ptr
  val false_hit_matches_stage1 = false_hit_generation_matches &&
    false_hit_prediction.stage1_pred.valid &&
    false_hit_prediction.stage1_pred.bits.taken &&
    false_hit_prediction.stage1_pred.bits.cfi_idx.valid &&
    false_hit_prediction.stage1_pred.bits.cfi_idx.bits === false_hit_correction_reg.offset
  val false_hit_matches_stage2 = false_hit_generation_matches &&
    false_hit_prediction.stage2_pred.valid &&
    false_hit_prediction.stage2_pred.bits.taken &&
    false_hit_prediction.stage2_pred.bits.cfi_idx.valid &&
    false_hit_prediction.stage2_pred.bits.cfi_idx.bits === false_hit_correction_reg.offset
  when (false_hit_correction_pending) {
    // The correction cycle prevents a new commit record from entering the
    // one-cycle update register, so the following cycle is reserved for this
    // invalidation even if an older commit update was emitted concurrently.
    assert(!commit_update_pending,
      "False-hit BTB invalidation collided with committed predictor training")
    assert(false_hit_generation_matches,
      "False-hit correction read metadata from a reused FTQ generation")
    assert(false_hit_matches_stage1 || false_hit_matches_stage2,
      "False-hit correction lost its matching prediction-stage owner")
    bpu_update.bits.ftq_ptr := false_hit_correction_reg.ftq_ptr
    bpu_update.bits.invalidate_ubtb := false_hit_matches_stage1
    bpu_update.bits.invalidate_l1_btb := false_hit_matches_stage2
    bpu_update.bits.actual_taken := false.B
    bpu_update.bits.actual_target := 0.U
    bpu_update.bits.cfi_idx.valid := true.B
    bpu_update.bits.cfi_idx.bits := false_hit_correction_reg.offset
    bpu_update.bits.cfi_mispredicted := true.B
    bpu_update.bits.cfi_is_br := false.B
    bpu_update.bits.cfi_is_jal := false.B
    bpu_update.bits.cfi_is_jalr := false.B
    bpu_update.bits.rvc_mask := 0.U
    bpu_update.bits.rvc_known_mask := 0.U
    bpu_update.bits.ghr := 0.U
    bpu_update.bits.is_commit_update := false.B
    bpu_update.bits.br_mask := 0.U
    bpu_update.bits.cfi_taken := false.B
    bpu_update.bits.pc := false_hit_correction_reg.pc &
      (~((ssParams.fetchBytes - 1).U(ssParams.vaddrBitsExtended.W)))
    bpu_update.bits.meta := 0.U
    bpu_update.bits.stage1_meta := 0.U
    bpu_update.bits.stage2_meta := 0.U
  }
  update_read_pending := bpu_update.valid
  update_queue.io.enq.valid := bpu_update.valid
  update_queue.io.enq.bits := bpu_update.bits
  assert(!bpu_update.valid || update_queue.io.enq.ready,
    "FTQ lost reserved space for a predictor update")
  io.to_bpu.update <> update_queue.io.deq

  // 调试信号
  dontTouch(bpu_redirect)
  // dontTouch(redirect)
  // dontTouch 只能作用在 chisel3.Data 上；这里保留该 memory 的 IO 以便调试/波形观察
  dontTouch(ftq_pred_mem.io)


  val backend_redirect_bits = RegEnable(backend_redirect.bits, backend_redirect.valid)

  val backend_redirect_pc_entry = WireInit(0.U.asTypeOf(new FtqPcEntry))

  backend_redirect_pc_entry.start_pc := backend_redirect_bits.target
  backend_redirect_pc_entry.pred_target := backend_redirect_bits.target
  // backend_redirect_pc_entry.fallThroughPC := backend_redirect_bits.target + 4.U
  // backend_redirect_pc_entry.fetchMask := 0.U
  // backend_redirect_pc_entry.cfi_idx := backend_redirect_bits.cfi_idx


  val frombpu_pc_entry = WireInit(0.U.asTypeOf(new FtqPcEntry))

  frombpu_pc_entry.start_pc := bpu_s1_bundle.stage1_pred.bits.pc
  frombpu_pc_entry.cfi_idx := bpu_s1_bundle.stage1_pred.bits.cfi_idx
  frombpu_pc_entry.pred_target := bpu_s1_bundle.stage1_pred.bits.predicted_pc

  val stage2_pc_entry = WireInit(0.U.asTypeOf(new FtqPcEntry))
  stage2_pc_entry.start_pc := bpu_s2_bundle.stage2_pred.bits.pc
  stage2_pc_entry.cfi_idx := bpu_s2_bundle.stage2_pred.bits.cfi_idx
  stage2_pc_entry.pred_target := bpu_s2_bundle.stage2_pred.bits.predicted_pc
  stage2_pc_entry.raw_pred_valid := bpu_s2_bundle.stage2_raw_valid
  stage2_pc_entry.raw_pred_taken := bpu_s2_bundle.stage2_raw_taken

  ftq_pc_mem.io.raddr(1) := backend_redirect_bits.ftq_ptr.value

  val redirect_entry = ftq_pc_mem.io.rdata(1) // 获取原本的表项

  val new_entry = WireInit(redirect_entry)


  // S1 allocates a new entry; S2 updates the same entry in place.
  ftq_pc_mem.io.wen(0) := bpu_stage1_alloc
  ftq_pc_mem.io.waddr(0) := bpu_s1_bundle.stage1_pred.bits.ftq_ptr.value
  ftq_pc_mem.io.wdata(0) := frombpu_pc_entry
  ftq_pc_mem.io.wen(1) := bpu_stage2_update
  ftq_pc_mem.io.waddr(1) := bpu_s2_bundle.stage2_pred.bits.ftq_ptr.value
  ftq_pc_mem.io.wdata(1) := stage2_pc_entry

  commit_tracker.io.allocate.valid := bpu_stage1_alloc
  commit_tracker.io.allocate.bits := bpu_s1_bundle.stage1_pred.bits.ftq_ptr
  commit_tracker.io.allocation_history := bpu_s1_bundle.stage1_pred.bits.ghr
  commit_tracker.io.prediction_history.valid := bpu_stage2_update
  commit_tracker.io.prediction_history.bits.ftq_ptr := bpu_s2_bundle.stage2_pred.bits.ftq_ptr
  commit_tracker.io.prediction_history.bits.history := bpu_s2_bundle.stage2_pred.bits.ghr




  // 当和bpu成功握手
  // when(io.fromBpu.fire) {
  //   // 有效值可以统计有多少个
  //   valid(bpuPtr.value) := true.B
  //   fetched(bpuPtr.value) := false.B
  //   // committed(bpuPtr.value) := false.B
  //   bpuPtr := bpuPtr + 1.U
  // }

  // ifu 需要去读取
  // ftq_data_mem.io.raddr(0) := ifuPtr.value
  // val ifuPtr_rdata = ftq_data_mem.io.rdata(0)

  // 读取ftq表项
  // ftq_data_mem.io.raddr(1) := io.bpuUpdate.bits.ftqIdx
  // val bpuUpdateReadData = ftq_data_mem.io.rdata(1)

  val bpu_last_cycle_fire = RegNext(bpu_stage1_alloc, init = false.B)
  val bpu_last_cycle_data = RegNext(frombpu_pc_entry, init = 0.U.asTypeOf(new FtqPcEntry))
  val bpu_last_cycle_ptr  = RegNext(bpu_s1_bundle.stage1_pred.bits.ftq_ptr)

  val bpu_bypass_fire = bpu_last_cycle_fire && ifu_ptr.value === bpu_last_cycle_ptr.value
  val bpu_stage2_bypass_fire = bpu_stage2_update &&
    bpu_s2_bundle.stage2_pred.bits.ftq_ptr.value === ifu_ptr.value

  // XiangShan-style BPU flush: this is an FTQ-indexed kill, not a global
  // frontend redirect. Requests at or after the corrected entry are dropped
  // by IFU, while the FTQ entry itself is rewritten in place.
  val bpu_stage2_recover_ifu = bpu_stage2_override &&
    !isBefore(ifu_ptr, bpu_s2_bundle.stage2_pred.bits.ftq_ptr)

  val redirect_target = RegNext(io.from_backend.redirect.bits.target)
  val redirect_ftq_ptr = RegNext(io.from_backend.redirect.bits.ftq_ptr)
  val redirect_valid = RegNext(io.from_backend.redirect.valid)


  // ========== IFU 写回处理 ==========
  val from_ifu = io.from_ifu
  val fromifu_bits = from_ifu.bits
  val fromifu_valid = from_ifu.fire && !backend_redirect.valid && !io.from_backend.fencei

  val fromifu_mask = fromifu_bits.inst_mask.asUInt
  val fromifu_first_slot = PriorityEncoder(fromifu_mask)
  val wb_owner0_valid = fromifu_valid && fromifu_mask.orR
  val wb_owner0 = fromifu_bits.ftq_ptr(fromifu_first_slot)
  val wb_owner1_mask = VecInit((0 until ssParams.fetchWidth).map(i =>
    fromifu_bits.inst_mask(i) && fromifu_bits.ftq_ptr(i) =/= wb_owner0
  ))
  val wb_owner1_valid = wb_owner0_valid && wb_owner1_mask.asUInt.orR
  val wb_owner1 = Mux1H(wb_owner1_mask.zip(fromifu_bits.ftq_ptr))

  val ifu_wb_data0 = Wire(new FTQWbEntry)
  val ifu_wb_data1 = Wire(new FTQWbEntry)
  ifu_wb_data0.fromIfuWriteback(fromifu_bits, wb_owner0)
  ifu_wb_data1.fromIfuWriteback(fromifu_bits, wb_owner1)

  ftq_wb_mem.io.wen(0) := wb_owner0_valid
  ftq_wb_mem.io.waddr(0) := wb_owner0.value
  ftq_wb_mem.io.wdata(0) := ifu_wb_data0
  ftq_wb_mem.io.wen(1) := wb_owner1_valid
  ftq_wb_mem.io.waddr(1) := wb_owner1.value
  ftq_wb_mem.io.wdata(1) := ifu_wb_data1

  ftq_wb_mem.io.raddr(0) := Mux(
    commit_update_valid,
    commit_update.ftq_ptr.value,
    commit_ptr.value
  )

  // Meta belongs to the committed branch FTQ entry; the SRAM response is
  // consumed one cycle after this request is issued.
  ftq_meta_mem.io.raddr(0) := Mux(commit_update_valid, commit_update.ftq_ptr.value, commit_ptr.value)

  commit_tracker.io.writebacks(0).valid := wb_owner0_valid
  commit_tracker.io.writebacks(0).bits.ftq_ptr := wb_owner0
  commit_tracker.io.writebacks(0).bits.instruction_mask := ifu_wb_data0.inst_mask
  commit_tracker.io.writebacks(0).bits.branch_mask := ifu_wb_data0.br_mask.asUInt
  commit_tracker.io.writebacks(0).bits.taken_mask := UIntToOH(ifu_wb_data0.cfi_idx.bits, ssParams.bankWidth) &
    Fill(ssParams.bankWidth, ifu_wb_data0.cfi_idx.valid)
  commit_tracker.io.writebacks(1).valid := wb_owner1_valid
  commit_tracker.io.writebacks(1).bits.ftq_ptr := wb_owner1
  commit_tracker.io.writebacks(1).bits.instruction_mask := ifu_wb_data1.inst_mask
  commit_tracker.io.writebacks(1).bits.branch_mask := ifu_wb_data1.br_mask.asUInt
  commit_tracker.io.writebacks(1).bits.taken_mask := UIntToOH(ifu_wb_data1.cfi_idx.bits, ssParams.bankWidth) &
    Fill(ssParams.bankWidth, ifu_wb_data1.cfi_idx.valid)
  commit_tracker.io.trailing_half.valid := fromifu_valid && fromifu_bits.trailing_half.valid
  commit_tracker.io.trailing_half.bits := fromifu_bits.trailing_half.bits
  commit_tracker.io.redirect.valid := frontend_redirect.valid
  commit_tracker.io.redirect.bits.ftq_ptr := frontend_redirect.bits.ftq_ptr
  commit_tracker.io.redirect.bits.offset := frontend_redirect.bits.cfi_idx
  commit_tracker.io.redirect.bits.flush_itself := frontend_redirect.bits.flush_itself
  commit_tracker.io.redirect.bits.cfi_type := frontend_redirect.bits.cfi_type
  commit_tracker.io.redirect.bits.taken := frontend_redirect.bits.taken
  // IFU direct-CFI correction is a local packet repair and deliberately does
  // not flush the ROB. It must therefore not invalidate FTQ generations that
  // the backend may still commit. Backend redirects and BPU S2 overrides are
  // the only events that kill younger ROB/FTQ owners here.
  commit_tracker.io.flush_younger.valid := backend_redirect.valid
  commit_tracker.io.flush_younger.bits := backend_redirect.bits.ftq_ptr
  commit_tracker.io.flush_younger_slots.valid := ifu_correction || bpu_stage2_override
  commit_tracker.io.flush_younger_slots.bits := Mux(ifu_correction,
    correction.ftq_ptr, bpu_s2_bundle.stage2_pred.bits.ftq_ptr)



  // 当 IFU 成功取指后，标记该表项为已取指
  when(fromifu_valid) {

  }

  // ========== FTQ 到 IFU 的取指请求 ==========
  // ifuPtr 指向下一个需要取指的表项（已在上面定义）

  // Calculate the pointer that will be visible after this cycle. The SRAM
  // address must follow the same redirect-aware next state as ifuPtr.
  val next_ifu_ptr = WireInit(ifu_ptr)
  when (s0_backend_redirect) {
    // Even a flush-itself replay retains the older prefix and its metadata.
    // The restarted stream receives a new FTQ generation after that entry.
    next_ifu_ptr := backend_redirect.bits.ftq_ptr + 1.U
  }.elsewhen (ifu_correction) {
    // The corrected jump has already entered IBuffer. Retain that entry and
    // allocate its target at the following full circular pointer.
    next_ifu_ptr := correction.ftq_ptr + 1.U
  }.elsewhen (bpu_stage2_recover_ifu) {
    next_ifu_ptr := bpu_s2_bundle.stage2_pred.bits.ftq_ptr
  }.elsewhen (io.to_ifu.req.fire) {
    next_ifu_ptr := ifu_ptr + 1.U
  }

  // 读取 FTQ 表项数据 - 使用 next_ifuPtr 提前读取下一个条目
  // 注意：SyncDataModuleTemplate 是同步读 SRAM，有 1 周期延迟
  ftq_pc_mem.io.raddr(0) := next_ifu_ptr.value
  val ifu_req_entry = ftq_pc_mem.io.rdata(0)


  // 由于 SRAM 读取有 1 周期延迟，需要将判断条件和 ftqPtr 打拍


  // 如果上个周期bpu 刚传输过来当前cycle需要使用的数据 ， 直接bypass 过来

  val toifu_data = Mux(bpu_stage2_bypass_fire, stage2_pc_entry.to_ifu_bundle,
                   Mux(bpu_bypass_fire,bpu_last_cycle_data.to_ifu_bundle,
                   Mux(redirect_valid && redirect_ftq_ptr.value === ifu_ptr.value, backend_redirect_pc_entry.to_ifu_bundle,
                   ifu_req_entry.to_ifu_bundle)))


  val entry_can_send = Wire(Bool())

  // TODO:如果是按照读取第二个cycle 就有效来说，这样写就够了
  // 但是如果要让数据在第3个cycle 输出的话 ，现在还差了一点
  when (bpu_bypass_fire || bpu_stage2_bypass_fire) { // bpu输入的数据直接bypass
    entry_can_send := true.B
  }.otherwise {
    entry_can_send := ifu_ptr =/= bpu_ptr  // 先试一下， 理论上 ifuPtr 应该落后于 bpuPtr, 在追上 bpu 的时候，就是发送完了
  }

  // 发送请求给 IFU
  // 使用打拍后的信号，确保和 SRAM 读出的数据时序对齐
  io.to_ifu.req.valid := entry_can_send
  io.to_ifu.ftq_ptr := ifu_ptr
  io.to_ifu.req.bits := toifu_data


  // BUG: 后面需要处理重定向
  io.to_icache.req.valid := entry_can_send
  // io.toIcache.bits.ftqPtr := ifuPtr
  io.to_icache.req.bits.fall_through_pc := toifu_data.fall_through_pc
  io.to_icache.req.bits.start_pc := toifu_data.start_pc
  io.to_icache.req.bits.fetch_mask := toifu_data.fetch_mask
  io.to_icache.req.bits.cfi_idx := toifu_data.cfi_idx
  io.to_icache.req.bits.pred_target := toifu_data.pred_target


  dontTouch(io.to_ifu)

  // Redirects leave completion bits behind outside the surviving interval.
  // Retire only an allocated head, and let redirects settle before testing
  // that interval. In particular, an empty queue must not consume stale bits
  // while BPU allocates a new entry at the same physical index.
  val can_retire = commit_ptr =/= bpu_ptr && !frontend_redirect.valid &&
    !bpu_stage2_override && commit_tracker.io.head_complete &&
    !commit_tracker.io.training.valid && !commit_update_pending
  commit_tracker.io.retire.valid := can_retire
  commit_tracker.io.retire.bits := commit_ptr
  when(can_retire) {
    commit_ptr := commit_ptr + 1.U
  }

  val retire_candidate = commit_ptr =/= bpu_ptr
  val retire_redirect_blocked = retire_candidate && (frontend_redirect.valid || bpu_stage2_override)
  val retire_incomplete_blocked = retire_candidate && !retire_redirect_blocked &&
    !commit_tracker.io.head_complete
  // A head may contain both unknown and waiting parcels. Count it as unknown
  // first because IFU writeback precedes the ROB-waiting state.
  val retire_incomplete_unknown = retire_incomplete_blocked && commit_tracker.io.head_has_unknown
  val retire_incomplete_waiting = retire_incomplete_blocked && !commit_tracker.io.head_has_unknown &&
    commit_tracker.io.head_has_waiting
  val retire_training_blocked = retire_candidate && !retire_redirect_blocked &&
    commit_tracker.io.head_complete && commit_tracker.io.training.valid
  val retire_update_blocked = retire_candidate && !retire_redirect_blocked &&
    commit_tracker.io.head_complete && !commit_tracker.io.training.valid && commit_update_pending
  val bpu_s1_blocked_full_only = io.from_bpu.s1.valid && !can_alloc && bpu_update_ready
  val bpu_s1_blocked_redirect_only = io.from_bpu.s1.valid && can_alloc && !bpu_update_ready
  val bpu_s1_blocked_full_and_redirect = io.from_bpu.s1.valid && !can_alloc && !bpu_update_ready
  val full_retire_s1_credit_opportunity = !can_alloc && can_retire && io.from_bpu.s1.valid && bpu_update_ready

  // Passive FTQ accounting. `no_entry` means the IFU cursor caught the BPU
  // cursor; `ifu_req_blocked` means an entry exists but the IFU/ICache side
  // cannot accept it. Keeping these separate identifies the real empty-source
  // boundary without changing pointer or redirect behavior.
  val ftq_no_entry = (ifu_ptr === bpu_ptr) && !bpu_bypass_fire && !bpu_stage2_bypass_fire
  superscalar.perf.PerformanceAnalysis.observe("ftq", Seq(
    "cycles" -> 1.U(1.W),
    "occupancy" -> valid_entries,
    "bpu_s1_fire" -> io.from_bpu.s1.fire.asUInt,
    "bpu_s2_fire" -> io.from_bpu.s2.fire.asUInt,
    "bpu_s1_blocked" -> (io.from_bpu.s1.valid && !io.from_bpu.s1.ready).asUInt,
    "bpu_s1_blocked_full_only" -> bpu_s1_blocked_full_only.asUInt,
    "bpu_s1_blocked_redirect_only" -> bpu_s1_blocked_redirect_only.asUInt,
    "bpu_s1_blocked_full_and_redirect" -> bpu_s1_blocked_full_and_redirect.asUInt,
    "full_retire_s1_credit_opportunity" -> full_retire_s1_credit_opportunity.asUInt,
    "bpu_s2_blocked" -> (io.from_bpu.s2.valid && !io.from_bpu.s2.ready).asUInt,
    "bpu_alloc" -> bpu_stage1_alloc.asUInt,
    "bpu_s2_update" -> bpu_stage2_update.asUInt,
    "bpu_s2_override" -> bpu_stage2_override.asUInt,
    "can_alloc" -> can_alloc.asUInt,
    "full" -> (!can_alloc).asUInt,
    "no_entry" -> ftq_no_entry.asUInt,
    "ifu_req_valid" -> io.to_ifu.req.valid.asUInt,
    "ifu_req_fire" -> io.to_ifu.req.fire.asUInt,
    "ifu_req_blocked" -> (io.to_ifu.req.valid && !io.to_ifu.req.ready).asUInt,
    "bpu_bypass" -> bpu_bypass_fire.asUInt,
    "s2_bypass" -> bpu_stage2_bypass_fire.asUInt,
    "frontend_redirect" -> frontend_redirect.valid.asUInt,
    "backend_redirect" -> backend_redirect.valid.asUInt,
    "ifu_correction" -> ifu_correction.asUInt,
    "redirect_blackout" -> (!bpu_update_ready).asUInt,
    "head_complete" -> commit_tracker.io.head_complete.asUInt,
    "training_pending" -> (commit_tracker.io.training.valid || commit_update_pending).asUInt,
    "retire_candidate" -> retire_candidate.asUInt,
    "retire_block_redirect" -> retire_redirect_blocked.asUInt,
    "retire_block_incomplete" -> retire_incomplete_blocked.asUInt,
    "retire_block_incomplete_unknown" -> retire_incomplete_unknown.asUInt,
    "retire_block_incomplete_waiting" -> retire_incomplete_waiting.asUInt,
    "retire_block_training_valid" -> retire_training_blocked.asUInt,
    "retire_block_update_pending" -> retire_update_blocked.asUInt,
    "retire" -> can_retire.asUInt
  ))

  assert(valid_entries <= ssParams.ftqSize.U, "FTQ pointers exceed allocated capacity")

  // 当 IFU 接受请求后，ifuPtr 前进

  // 重定向时需要调整 ifuPtr, 和bpuPtr

  // 当后端触发重定向的时候,更新bpuPtr指针和ifuPtr 指针到重定向指针

  // 重定向
  // cycle 0 ftq 读取重定向数据 ，更新指针，建立新的表项
  // cycle 1 获取到 原本的entry
  // cycle 2 写入 新的 entry

  ifu_ptr := next_ifu_ptr


  when (s0_backend_redirect) {
    bpu_ptr := backend_redirect.bits.ftq_ptr + 1.U
  }.elsewhen (ifu_correction) {
    bpu_ptr := correction.ftq_ptr + 1.U
  }.elsewhen (bpu_stage2_override) {
    bpu_ptr := bpu_s2_bundle.stage2_pred.bits.ftq_ptr + 1.U
  }.elsewhen(bpu_stage1_alloc) {
    bpu_ptr := bpu_ptr + 1.U
  }


  // redirect 必须在后端给出的当拍就送到 IFU/ICache。
  // 否则会出现：
  // cycle 0 更新 ifuPtr 到 redirect 目标；
  // cycle 1 FTQ 开始发送新目标请求，但延迟一拍的 redirect 也正好到 IFU，
  // 结果这拍请求被 IFU 直接冲掉。
  io.to_ifu.redirect := backend_redirect

  // BPU S2 override is indexed by FTQ entry. It must not become a global
  // ICache redirect: that would stall an older, surviving IFU F1 request.
  // ICache demand-pipe flush remains reserved for backend redirects.
  io.to_icache.redirect := frontend_redirect

  // BPU S2/S3 overrides use an indexed flush path. This keeps them out of
  // the ordinary backend redirect path and avoids flushing unrelated older
  // requests or creating a ready/redirect combinational loop.
  io.to_ifu.flush_from_bpu.s2.valid := bpu_stage2_override
  io.to_ifu.flush_from_bpu.s2.bits := bpu_s2_bundle.stage2_pred.bits.ftq_ptr
  io.to_ifu.flush_from_bpu.s3.valid := false.B
  io.to_ifu.flush_from_bpu.s3.bits := 0.U.asTypeOf(new FtqPtr)


}


/**
 * FTQ 配置扩展
 */
object FTQConfig {
  // 推荐的 FTQ 大小
  def defaultSize: Int = 32

  // 最小 FTQ 大小（需要能容纳流水线深度）
  def minSize(pipelineDepth: Int): Int = pipelineDepth * 2
}
