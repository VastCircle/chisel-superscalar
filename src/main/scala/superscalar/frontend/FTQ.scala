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
class ftq_pc_entry(implicit p: Parameters) extends SSBundle {

  val startPC       = UInt(ssParams.vaddrBitsExtended.W)  // 取指块起始PC
  val cfi_idx        = Valid(UInt(log2Ceil(ssParams.fetchWidth).W))
  val predTarget     = UInt(ssParams.vaddrBitsExtended.W)
  val rawPredValid = UInt(ssParams.bankWidth.W)
  val rawPredTaken = UInt(ssParams.bankWidth.W)

  def toIfuBundle = {
    val ifuBundle = Wire(new IFURequestBundle)
    val idx = startPC(
      log2Ceil(ssParams.fetchWidth) + log2Ceil(ssParams.coreInstBytes) - 1,
      log2Ceil(ssParams.coreInstBytes)
    )
    val fetchMask = (((1 << ssParams.fetchWidth) - 1).U << idx)(ssParams.fetchWidth - 1, 0)
    val bankAligned = ~(~startPC | (ssParams.fetchBytes - 1).U)
    ifuBundle.startPC := this.startPC
    ifuBundle.fallThroughPC := bankAligned + ssParams.fetchBytes.U
    ifuBundle.fetchMask := fetchMask
    ifuBundle.cfi_idx := this.cfi_idx
    ifuBundle.predTarget := this.predTarget
    ifuBundle.rawPredValid := rawPredValid
    ifuBundle.rawPredTaken := rawPredTaken
    ifuBundle
  }

  // val fallThroughPC = UInt(ssParams.vaddrBitsExtended.W)  // 顺序执行的下一个PC
  // val fetchMask     = UInt(ssParams.fetchWidth.W)         // 有效指令槽掩码
  // val cfi_idx       = Valid(UInt(log2Ceil(ssParams.fetchWidth).W))

}



/**
 * FTQ 预测信息 Entry - 存储各 stage 的预测结果
 */
class ftq_pred_entry(implicit p: Parameters) extends SSBundle {
  val owner = new FtqPtr
  val stage1Pred = Valid(new SelectedBranchPrediction)  // S1 预测结果（被选中的槽位）
  val stage2Pred = Valid(new SelectedBranchPrediction)  // S2 预测结果（被选中的槽位）
  val stage3Pred = Valid(new SelectedBranchPrediction)  // S3 预测结果（被选中的槽位）
  val winnerStage = UInt(2.W)  // 当前 winner 是哪个 stage（1/2/3）
}


class FTQWbEntry(implicit p: Parameters) extends SSBundle {
  val pcs = Vec(ssParams.fetchWidth, UInt(ssParams.vaddrBitsExtended.W))
  val brMask = Vec(ssParams.fetchWidth, Bool())  // 分支指令掩码
  
  val jmpInfo = Valid(Vec(3, Bool()))  // [isJalr, isCall, isRet]
  val jmpOffset = UInt(log2Ceil(ssParams.fetchWidth).W)  // 跳转指令在 fetchWidth 中的位置
  val jalTarget = UInt(ssParams.vaddrBitsExtended.W)  // JAL 目标地址
  
  val cfi_idx = Valid(UInt(log2Ceil(ssParams.fetchWidth).W))  // 控制流指令位置
  val inst_mask = UInt(ssParams.fetchWidth.W)  // 有效指令掩码
  // Per-parcel instruction-length information produced by IFU predecode.
  // rvcKnownMask distinguishes an absent parcel from a known RVI parcel.
  val rvcMask = UInt(ssParams.fetchWidth.W)
  val rvcKnownMask = UInt(ssParams.fetchWidth.W)
  
  // 辅助方法：判断是否有各类跳转
  def hasJal = jmpInfo.valid && !jmpInfo.bits(0)
  def hasJalr = jmpInfo.valid && jmpInfo.bits(0)
  def hasCall = jmpInfo.valid && jmpInfo.bits(1)
  def hasRet = jmpInfo.valid && jmpInfo.bits(2)
  
  // Rebuild one FTQ entry from the slots that own `owner`. A BOOM-style edge
  // instruction may share an IFU packet with the following FTQ entry, so the
  // packet's physical slot index is not necessarily this entry's offset.
  def fromIfuWriteback(ifuResp: ftqRespBundle, owner: FtqPtr): Unit = {
    val brInfo = ifuResp.brInfo
    val ownedSlot = VecInit((0 until ssParams.fetchWidth).map(i =>
      ifuResp.inst_mask(i) && ifuResp.ftqPtr(i) === owner
    ))
    val ownedOffset = VecInit((0 until ssParams.fetchWidth).map { offset =>
      VecInit((0 until ssParams.fetchWidth).map(i =>
        ownedSlot(i) && ifuResp.ftqOffset(i) === offset.U
      )).asUInt.orR
    })

    for (offset <- 0 until ssParams.fetchWidth) {
      val atOffset = (0 until ssParams.fetchWidth).map(i =>
        ownedSlot(i) && ifuResp.ftqOffset(i) === offset.U
      )
      this.pcs(offset) := Mux1H(atOffset.zip(ifuResp.pcs))
      this.brMask(offset) := Mux1H(atOffset.zip(brInfo.map(_.cfi_type === CFI_BR)))
    }

    // 提取跳转指令信息（JAL/JALR）
    val jmp_mask = VecInit(brInfo.zipWithIndex.map { case (br, i) =>
      ownedSlot(i) && (br.cfi_type === CFI_JAL || br.cfi_type === CFI_JALR)
    })
    
    this.jmpInfo.valid := jmp_mask.asUInt.orR
    
    // 使用 ParallelPriorityMux 找到第一个跳转指令的信息
    this.jmpInfo.bits := Mux1H(jmp_mask.zip(brInfo.map(br =>
      VecInit(br.cfi_type === CFI_JALR, br.is_call, br.is_ret)
    )))
    
    // 找到第一个跳转指令的位置
    this.jmpOffset := Mux1H(jmp_mask.zip(ifuResp.ftqOffset))
    
    // JAL 目标地址
    this.jalTarget := ifuResp.jalTarget
    
    // 控制流指令位置保留 FTQ entry 内的 halfword offset。
    val cfi_mask = VecInit((0 until ssParams.fetchWidth).map(i =>
      ownedSlot(i) && ifuResp.predTaken(i)
    ))
    this.cfi_idx.valid := cfi_mask.asUInt.orR
    this.cfi_idx.bits := Mux1H(cfi_mask.zip(ifuResp.ftqOffset))
    
    // 有效指令掩码
    this.inst_mask := ownedOffset.asUInt
    this.rvcMask := VecInit((0 until ssParams.fetchWidth).map { offset =>
      val atOffset = (0 until ssParams.fetchWidth).map { i =>
        ownedSlot(i) && ifuResp.ftqOffset(i) === offset.U
      }
      Mux1H(atOffset.zip(ifuResp.isRVC))
    }).asUInt
    this.rvcKnownMask := ownedOffset.asUInt
  }
  
  // 将写回信息转换为预译码信息（用于重定向时）
  def toPd(offset: UInt) = {
    require(offset.getWidth == log2Ceil(ssParams.fetchWidth))
    val pd = Wire(new BranchDecodeSignals)
    
    val isBr = brMask(offset)
    val isJalr = offset === jmpOffset && jmpInfo.valid && jmpInfo.bits(0)
    val isJal = offset === jmpOffset && jmpInfo.valid && !jmpInfo.bits(0)
    
    pd.cfi_type := Mux(isJalr, CFI_JALR,
                   Mux(isJal, CFI_JAL,
                   Mux(isBr, CFI_BR, CFI_X)))
    
    pd.is_call := offset === jmpOffset && jmpInfo.valid && jmpInfo.bits(1)
    pd.is_ret := offset === jmpOffset && jmpInfo.valid && jmpInfo.bits(2)
    pd.target := Mux(offset === jmpOffset && isJal, jalTarget, 0.U)
    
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
  val ftqPtr = new FtqPtr
  val redirect = Valid(new RedirectBundle)
  val flushFromBpu = new FtqBpuFlushInfo
  val req = Decoupled(new IFURequestBundle)

}


class ftqToIcacheIO(implicit p: Parameters) extends SSBundle {

  val req = Decoupled(new IcacheRequestBundle)
  val redirect = Valid(new RedirectBundle)

}

class UpdateBpuBundle(implicit p: Parameters) extends SSBundle {
  val ftqPtr = new FtqPtr
  // False BTB hits are repaired from the prediction snapshot owned by this
  // FTQ generation. Each table has a separate invalidation bit because the
  // stage-2 BTB needs its saved way metadata while the uBTB is tag searched.
  val invalidateUBTB = Bool()
  val invalidateL1BTB = Bool()
  val actualTaken = Bool()
  val actualTarget = UInt(ssParams.vaddrBitsExtended.W)
  val cfi_idx = Valid(UInt(log2Ceil(ssParams.fetchWidth).W))
  val cfi_mispredicted = Bool()
  val cfi_is_br = Bool()
  val cfi_is_jal = Bool()
  val cfi_is_jalr = Bool()
  val rvcMask = UInt(ssParams.bankWidth.W)
  val rvcKnownMask = UInt(ssParams.bankWidth.W)
  
  // 多级预测器更新支持
  val ghr = UInt(ssParams.bpuGHRWidth.W)  // 更新时使用的GHR值
  val is_commit_update = Bool()  // 是否是提交后的更新
  val br_mask = UInt(ssParams.bankWidth.W)  // 分支指令掩码
  val cfi_taken = Bool()  // 控制流指令是否跳转
  val pc = UInt(ssParams.vaddrBitsExtended.W)  // PC值
  // 来自 BPU 预测阶段的 meta 快照（各子预测器 FooMeta 串接而成）
  val meta = UInt(ssParams.bpuMaxMetaLength.W)
  val stage1Meta = UInt(ssParams.bpuMaxMetaLength.W)
  val stage2Meta = UInt(ssParams.bpuMaxMetaLength.W)
}

class FtqToBpuIO(implicit p: Parameters) extends SSBundle {
  // 有些是直接valid 的 ， 有些是直接传递的
  val ftqPtr = Output(new FtqPtr)
  val redirect = Valid(new RedirectBundle)
  val update = Valid(new UpdateBpuBundle) // 提交的时候更新的
  val commitHistory = Valid(new GHRUpdate)
  val redirectHistory = Valid(UInt(ssParams.bpuGHRWidth.W))
}


class FtqDebugBundle(implicit p: Parameters) extends SSBundle {
  val bpuPtr = new FtqPtr
  val ifuPtr = new FtqPtr
  val commitPtr = new FtqPtr
  val numValid = UInt(log2Ceil(ssParams.ftqSize + 1).W)
  val numFetched = UInt(log2Ceil(ssParams.ftqSize + 1).W)
}


class IFURequestBundle(implicit p: Parameters) extends SSBundle {

  val startPC       = UInt(ssParams.vaddrBitsExtended.W)  // 取指块起始PC
  val fallThroughPC = UInt(ssParams.vaddrBitsExtended.W)  // 顺序执行的下一个PC
  val fetchMask     = UInt(ssParams.fetchWidth.W)         // 有效指令槽掩码
  val cfi_idx       = Valid(UInt(log2Ceil(ssParams.fetchWidth).W)) // 
  val predTarget    = UInt(ssParams.vaddrBitsExtended.W)
  val rawPredValid = UInt(ssParams.bankWidth.W)
  val rawPredTaken = UInt(ssParams.bankWidth.W)
  
}



class IcacheRequestBundle(implicit p: Parameters) extends SSBundle {

  val startPC       = UInt(ssParams.vaddrBitsExtended.W)  // 取指块起始PC
  val fallThroughPC = UInt(ssParams.vaddrBitsExtended.W)  // 顺序执行的下一个PC
  val fetchMask     = UInt(ssParams.fetchWidth.W)         // 有效指令槽掩码
  val cfi_idx       = Valid(UInt(log2Ceil(ssParams.fetchWidth).W))
  val predTarget    = UInt(ssParams.vaddrBitsExtended.W)

}


class BPUtoFTQBundle(implicit p: Parameters) extends SSBundle {

  // val startPC       = UInt(ssParams.vaddrBitsExtended.W)  // 取指块起始PC
  // val fallThroughPC = UInt(ssParams.vaddrBitsExtended.W)  // 顺序执行的下一个PC
  // val fetchMask     = UInt(ssParams.fetchWidth.W)         // 有效指令槽掩码

  // val cfi_idx   = Valid(UInt(log2Ceil(ssParams.fetchWidth).W)) // 
  
  // // 多级预测器支持：GHR副本（用于重定向时恢复）
  // val ghr = UInt(ssParams.bpuGHRWidth.W)  // 预测时使用的GHR值

  // // 本次预测对应的 meta 快照（目前主要来自 uBTB / L1BTB 等子预测器）
  val meta = UInt(ssParams.bpuMaxMetaLength.W)
  val stage1Meta = UInt(ssParams.bpuMaxMetaLength.W)
  val stage2Meta = UInt(ssParams.bpuMaxMetaLength.W)

  
  // 各 stage 的预测结果（每个 stage 独立，只包含被选中的槽位信息）
  val stage1Pred = Valid(new SelectedBranchPrediction)  // S1 预测结果
  
  val stage2Pred = Valid(new SelectedBranchPrediction)  // S2 预测结果

  // Stage2 覆盖时携带同一个 FTQ entry 的 Stage1 快照，避免在同步 SRAM
  // 的写回当拍再读取旧 entry。
  val stage2Stage1Pred = Valid(new SelectedBranchPrediction)
  val stage2Stage1Meta = UInt(ssParams.bpuMaxMetaLength.W)
  val stage2RawValid = UInt(ssParams.bankWidth.W)
  val stage2RawTaken = UInt(ssParams.bankWidth.W)

  def selectStagePred = PriorityMux(Seq((stage2Pred.valid && stage2Pred.bits.redirect) -> stage2Pred, 
                                        stage1Pred.valid ->stage1Pred ))

  def SelectStage  = PriorityMux(Seq((stage2Pred.valid && stage2Pred.bits.redirect) -> 2.U,
                                  stage1Pred.valid -> 1.U))


}

/**
 * BPU stage results have different ownership contracts:
 * - S1 allocates a new FTQ entry and therefore consumes queue capacity.
 * - S2 updates an existing FTQ entry identified by its carried FTQ pointer.
 *
 * Keeping them on independent Decoupled channels prevents FTQ-full backpressure
 * from delaying an S2 override until the speculative S1 path reaches IFU.
 */
class BPUtoFTQIO(implicit p: Parameters) extends SSBundle {
  val s1 = Decoupled(new BPUtoFTQBundle)
  val s2 = Decoupled(new BPUtoFTQBundle)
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


    val fromBpu = Flipped(new BPUtoFTQIO)

    val toBpu = new FtqToBpuIO
    
    val toIfu = new FtqToIfuIO
    val toIcache = new ftqToIcacheIO

    val fromIfu = Flipped(Valid(new ftqRespBundle))
    // ========== 后端接口 ==========
    // 后端提交接口
    val fromBackend = Flipped(new BackendtoFrontendIO)

  })

  // ftq表项指针
  val bpuPtr, ifuPtr, ifuWbPtr, commitPtr = RegInit(FtqPtr(false.B, 0.U))

  val valid = RegInit(VecInit(Seq.fill(ssParams.ftqSize)(false.B)))
  
  // 计数器
  val validEntries = dontTouch(distanceBetween(bpuPtr, commitPtr))

  dontTouch(commitPtr)
  dontTouch(ifuWbPtr)
  dontTouch(ifuPtr)

  // ftq 和 bpu 的交互
  // ========== BPU 分配 ==========
  // TODO:还有一个条件是有条目可以提交，释放空间后也是有有效空间的
  val canAlloc = validEntries < ssParams.ftqSize.U

  dontTouch(canAlloc)

  // FTQ is intentionally implemented as a register array. These entries are
  // small, have multiple logical readers, and are on the frontend timing path;
  // forcing them into a single SRAM port would require extra replication or
  // arbitration without reducing the functional read latency.
  val ftq_pc_mem = Module(new SyncDataModuleTemplate(
    new ftq_pc_entry, 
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
    new ftq_pred_entry,
    ssParams.ftqSize,
    numRead = 2,  // 提交/调试读取 + false-hit generation lookup
    numWrite = 2, // Stage1 分配 + Stage2 覆盖
    useSram = false
  ))
  ftq_pred_mem.io.raddr(0) := commitPtr.value

  // FTQ meta 子队列：每个 entry 存一份来自 BPU 的 meta 快照
  class ftq_meta_entry(implicit p: Parameters) extends SSBundle {
    val owner = new FtqPtr
    val meta = UInt(ssParams.bpuMaxMetaLength.W)
    val stage1Meta = UInt(ssParams.bpuMaxMetaLength.W)
    val stage2Meta = UInt(ssParams.bpuMaxMetaLength.W)
  }

  val ftq_meta_mem = Module(new SyncDataModuleTemplate(
    new ftq_meta_entry,
    ssParams.ftqSize,
    numRead = 1,  // 提交阶段读取
    numWrite = 2, // Stage1 分配 + Stage2 覆盖
    useSram = false
  ))

  val commitTracker = Module(new FtqCommitTracker)
  commitTracker.io.head := commitPtr
  val commitqueue = commitTracker.io.done
  dontTouch(commitqueue)
  for (i <- 0 until ssParams.commitWidth) {
    val c = io.fromBackend.commit(i)
    val event = commitTracker.io.commits(i)
    event.valid := c.valid
    event.bits.ftqPtr := c.ftqPtr
    event.bits.pc := c.pc
    event.bits.isWalk := c.is_walk
    event.bits.isCfi := c.is_br
    event.bits.resolved := c.resolved
    event.bits.cfiType := c.cfi_type
    event.bits.taken := c.actual_taken
    event.bits.target := c.actual_target
  }
  require(ssParams.commitWidth <= ssParams.bankWidth,
    "Committed history must represent every ROB commit lane")
  val committedConditional = VecInit((0 until ssParams.bankWidth).map { lane =>
    if (lane < ssParams.commitWidth) {
      val c = io.fromBackend.commit(lane)
      c.valid && !c.is_walk && c.is_br && c.resolved && c.cfi_type === CFI_BR
    } else false.B
  }).asUInt
  val committedTaken = VecInit((0 until ssParams.bankWidth).map { lane =>
    if (lane < ssParams.commitWidth) io.fromBackend.commit(lane).actual_taken else false.B
  }).asUInt
  io.toBpu.commitHistory.valid := committedConditional.orR
  io.toBpu.commitHistory.bits.brNum := PopCount(committedConditional)
  io.toBpu.commitHistory.bits.branchMask := committedConditional
  io.toBpu.commitHistory.bits.takenBits := committedTaken & committedConditional
  io.toBpu.redirectHistory := commitTracker.io.redirectHistory

  // val committed = RegInit(VecInit(Seq.fill(ssParams.ftqSize)(false.B)))
  // TODO: 由于sram 内层做了bypass , 所以同一个cycle 的读写能够在下一个cycle 读出有效数据

  // ========== 覆盖预测比较逻辑 ==========
  
  // ========== BPU 预测结果处理 ==========
  val bpuS1Bundle = io.fromBpu.s1.bits
  val bpuS2Bundle = io.fromBpu.s2.bits
  
  // 根据 stage 字段确定对应的 ftqPtr
  // val currentFtqPtr = Mux(
  //   bpuBundle.stage === 1.U, bpuBundle.stage1Pred.bits.ftqPtr,
  //   Mux(bpuBundle.stage === 2.U, bpuBundle.stage2Pred.bits.ftqPtr, bpuBundle.stage3Pred.bits.ftqPtr)
  // )

  val stage1Entry = WireInit(0.U.asTypeOf(new ftq_pred_entry))
  stage1Entry.owner := bpuS1Bundle.stage1Pred.bits.ftqPtr
  stage1Entry.stage1Pred := bpuS1Bundle.stage1Pred
  stage1Entry.winnerStage := 1.U

  val stage2Entry = WireInit(0.U.asTypeOf(new ftq_pred_entry))
  stage2Entry.owner := bpuS2Bundle.stage2Pred.bits.ftqPtr
  stage2Entry.stage1Pred := bpuS2Bundle.stage2Stage1Pred
  stage2Entry.stage2Pred := bpuS2Bundle.stage2Pred
  stage2Entry.winnerStage := Mux(bpuS2Bundle.stage2Pred.bits.redirect, 2.U, 1.U)


  
  // 检查是否需要 redirect（如果 winnerStage 变化，或者预测结果与之前不同）
  // val needRedirect = (winnerStage =/= entryPreds.winnerStage) && finalPred.valid

  // 生成 BPU redirect
  val bpuRedirect = WireInit(0.U.asTypeOf(Valid(new RedirectBundle)))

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
  
  val bpu_stage2_update = io.fromBpu.s2.fire && bpuS2Bundle.stage2Pred.valid
  val bpu_stage2_override = bpu_stage2_update &&
    bpuS2Bundle.stage2Pred.bits.redirect
  // S2 is the authoritative result for this cycle. Do not allocate the
  // younger S1 result alongside it: it belongs to the path being overridden.
  val bpu_stage1_alloc = io.fromBpu.s1.fire && bpuS1Bundle.stage1Pred.valid &&
    !bpu_stage2_override

  // Stage1 allocates a new entry. Stage2 updates the older entry in place.
  ftq_pred_mem.io.wen(0) := bpu_stage1_alloc
  ftq_pred_mem.io.waddr(0) := bpuS1Bundle.stage1Pred.bits.ftqPtr.value
  ftq_pred_mem.io.wdata(0) := stage1Entry
  ftq_pred_mem.io.wen(1) := bpu_stage2_update
  ftq_pred_mem.io.waddr(1) := bpuS2Bundle.stage2Pred.bits.ftqPtr.value
  ftq_pred_mem.io.wdata(1) := stage2Entry

  // Keep stage-specific metadata so commit can train every predictor.
  val stage1MetaEntry = WireInit(0.U.asTypeOf(new ftq_meta_entry))
  stage1MetaEntry.owner := bpuS1Bundle.stage1Pred.bits.ftqPtr
  stage1MetaEntry.meta := bpuS1Bundle.stage1Meta
  stage1MetaEntry.stage1Meta := bpuS1Bundle.stage1Meta
  stage1MetaEntry.stage2Meta := 0.U
  val stage2MetaEntry = WireInit(0.U.asTypeOf(new ftq_meta_entry))
  stage2MetaEntry.owner := bpuS2Bundle.stage2Pred.bits.ftqPtr
  stage2MetaEntry.stage1Meta := bpuS2Bundle.stage2Stage1Meta
  stage2MetaEntry.stage2Meta := bpuS2Bundle.stage2Meta
  stage2MetaEntry.meta := bpuS2Bundle.stage2Stage1Meta | bpuS2Bundle.stage2Meta

  ftq_meta_mem.io.wen(0) := bpu_stage1_alloc
  ftq_meta_mem.io.waddr(0) := bpuS1Bundle.stage1Pred.bits.ftqPtr.value
  ftq_meta_mem.io.wdata(0) := stage1MetaEntry
  ftq_meta_mem.io.wen(1) := bpu_stage2_update
  ftq_meta_mem.io.waddr(1) := bpuS2Bundle.stage2Pred.bits.ftqPtr.value
  ftq_meta_mem.io.wdata(1) := stage2MetaEntry
  
  // ========== 统一处理 redirect ==========
  val backend_redirect = io.fromBackend.redirect
  val s0_backend_redirect = backend_redirect.valid
  val ifuCorrection = io.fromIfu.valid && io.fromIfu.bits.correction.valid &&
    !backend_redirect.valid && !io.fromBackend.fencei
  val correction = io.fromIfu.bits.correction.bits
  val falseHitCorrection = ifuCorrection && correction.cfiType === CFI_X && !correction.taken

  // Read the prediction snapshot using the correction's exact FTQ index. It
  // identifies which stage produced the stale CFI; the L1BTB records an
  // exact-key false-hit filter and does not depend on a reusable SRAM way.
  ftq_pred_mem.io.raddr(1) := Mux(falseHitCorrection, correction.ftqPtr.value, 0.U)
  val falseHitCorrectionPending = RegNext(falseHitCorrection, init = false.B)
  val falseHitCorrectionReg = RegEnable(
    correction,
    0.U.asTypeOf(new IFUPredictionCorrection),
    falseHitCorrection
  )
  val frontendRedirect = Wire(Valid(new RedirectBundle))
  frontendRedirect := backend_redirect
  when (ifuCorrection) {
    // This redirect only repairs frontend state; no ROB flush is generated.
    frontendRedirect.valid := true.B
    frontendRedirect.bits := 0.U.asTypeOf(new RedirectBundle)
    frontendRedirect.bits.ftqPtr := correction.ftqPtr
    frontendRedirect.bits.cfi_idx := correction.offset
    frontendRedirect.bits.target := correction.target
    frontendRedirect.bits.taken := correction.taken
    frontendRedirect.bits.cfi_type := correction.cfiType
    frontendRedirect.bits.mispredict := true.B
    frontendRedirect.bits.flushItself := false.B
    assert(distanceBetween(correction.ftqPtr, commitPtr) < validEntries,
      "IFU prediction correction no longer owns an allocated FTQ entry")
  }
  
  // 主要是要更新指针
  val bpuUpdateReady = !frontendRedirect.valid && !RegNext(frontendRedirect.valid)
  io.fromBpu.s1.ready := canAlloc && bpuUpdateReady
  io.fromBpu.s2.ready := bpuUpdateReady
  io.toBpu.ftqPtr := Mux(bpu_stage1_alloc, bpuPtr + 1.U, bpuPtr)
  
  // 通过 io.toBpu.redirect 发送回 BPU
  io.toBpu.redirect := frontendRedirect

  // Every ROB lane records its CFI in the original FTQ generation. Drain the
  // completed head through the existing scalar predictor port, without dropping
  // simultaneous commits or releasing their prediction-time metadata early.
  val commitUpdate = commitTracker.io.training.bits
  val commitUpdateValid = commitTracker.io.training.valid && bpuUpdateReady
  commitTracker.io.trainIssue := commitUpdateValid
  val commitUpdateReg = RegEnable(
    commitUpdate,
    0.U.asTypeOf(new FtqTrainingRecord),
    commitUpdateValid
  )
  val commitUpdatePending = RegNext(commitUpdateValid, init = false.B)

  if (p(superscalar.perf.PerformanceAnalysisEnabledKey)) {
    import superscalar.perf._
    val observation = WireDefault(0.U.asTypeOf(Valid(new BpuPerformancePrediction)))
    chisel3.util.experimental.BoringUtils.addSink(
      observation, BpuCommitPerformanceMonitor.predictionName, disableDedup = true
    )
    val monitor = Module(new BpuCommitPerformanceMonitor)
    monitor.io.allocate.valid := bpu_stage1_alloc
    monitor.io.allocate.bits := bpuS1Bundle.stage1Pred.bits.ftqPtr
    monitor.io.prediction := observation
    for (i <- 0 until ssParams.commitWidth) {
      val c = io.fromBackend.commit(i)
      monitor.io.commits(i).valid := c.valid && !c.is_walk && c.is_br && c.resolved
      monitor.io.commits(i).conditional := c.cfi_type === CFI_BR
      monitor.io.commits(i).ftqPtr := c.ftqPtr
      monitor.io.commits(i).pc := c.pc
      monitor.io.commits(i).slot := c.cfi_idx
      monitor.io.commits(i).taken := c.actual_taken
      monitor.io.commits(i).isRVC := c.isRVC
      monitor.io.commits(i).trainingSelected := c.valid && !c.is_walk && c.is_br && c.resolved
    }
    PerformanceAnalysis.observe("bpu_commit", BpuCommitPerformanceMonitor.eventNames.zip(monitor.io.events))
    PerformanceAnalysis.observe("bpu_training", Seq(
      "updates_sent" -> commitUpdatePending.asUInt,
      "conditional_updates_sent" -> (commitUpdatePending && commitUpdateReg.cfi_type === CFI_BR).asUInt
    ))
  }

  val bpuUpdate = Wire(Valid(new UpdateBpuBundle))
  bpuUpdate.valid := commitUpdatePending || falseHitCorrectionPending
  bpuUpdate.bits.ftqPtr := commitUpdateReg.ftqPtr
  bpuUpdate.bits.invalidateUBTB := false.B
  bpuUpdate.bits.invalidateL1BTB := false.B
  bpuUpdate.bits.actualTaken := commitUpdateReg.actual_taken
  bpuUpdate.bits.actualTarget := commitUpdateReg.actual_target
  bpuUpdate.bits.cfi_idx.valid := true.B
  bpuUpdate.bits.cfi_idx.bits := commitUpdateReg.cfi_idx
  bpuUpdate.bits.cfi_mispredicted := false.B
  bpuUpdate.bits.cfi_is_br := commitUpdateReg.cfi_type === CFI_BR
  bpuUpdate.bits.cfi_is_jal := commitUpdateReg.cfi_type === CFI_JAL
  bpuUpdate.bits.cfi_is_jalr := commitUpdateReg.cfi_type === CFI_JALR
  // The synchronous read must be issued with the same FTQ generation as the
  // training record. `commitPtr` is only the queue head and can advance or
  // wrap while a record waits for its writeback; using it here can associate
  // a committed CFI with another entry's RVC metadata.
  bpuUpdate.bits.rvcMask := ftq_wb_mem.io.rdata(0).rvcMask
  bpuUpdate.bits.rvcKnownMask := ftq_wb_mem.io.rdata(0).rvcKnownMask
  bpuUpdate.bits.ghr := 0.U
  bpuUpdate.bits.is_commit_update := bpuUpdate.valid
  bpuUpdate.bits.br_mask := Mux(
    commitUpdateReg.cfi_type === CFI_BR,
    UIntToOH(commitUpdateReg.cfi_idx, ssParams.bankWidth),
    0.U
  )
  bpuUpdate.bits.cfi_taken := commitUpdateReg.actual_taken
  bpuUpdate.bits.pc := commitUpdateReg.pc & (~((ssParams.fetchBytes - 1).U(ssParams.vaddrBitsExtended.W)))
  bpuUpdate.bits.meta := ftq_meta_mem.io.rdata(0).meta
  bpuUpdate.bits.stage1Meta := ftq_meta_mem.io.rdata(0).stage1Meta
  bpuUpdate.bits.stage2Meta := ftq_meta_mem.io.rdata(0).stage2Meta

  val falseHitPrediction = ftq_pred_mem.io.rdata(1)
  val falseHitGenerationMatches = falseHitPrediction.owner === falseHitCorrectionReg.ftqPtr
  val falseHitMatchesStage1 = falseHitGenerationMatches &&
    falseHitPrediction.stage1Pred.valid &&
    falseHitPrediction.stage1Pred.bits.taken &&
    falseHitPrediction.stage1Pred.bits.cfi_idx.valid &&
    falseHitPrediction.stage1Pred.bits.cfi_idx.bits === falseHitCorrectionReg.offset
  val falseHitMatchesStage2 = falseHitGenerationMatches &&
    falseHitPrediction.stage2Pred.valid &&
    falseHitPrediction.stage2Pred.bits.taken &&
    falseHitPrediction.stage2Pred.bits.cfi_idx.valid &&
    falseHitPrediction.stage2Pred.bits.cfi_idx.bits === falseHitCorrectionReg.offset
  when (falseHitCorrectionPending) {
    // The correction cycle prevents a new commit record from entering the
    // one-cycle update register, so the following cycle is reserved for this
    // invalidation even if an older commit update was emitted concurrently.
    assert(!commitUpdatePending,
      "False-hit BTB invalidation collided with committed predictor training")
    assert(falseHitGenerationMatches,
      "False-hit correction read metadata from a reused FTQ generation")
    assert(falseHitMatchesStage1 || falseHitMatchesStage2,
      "False-hit correction lost its matching prediction-stage owner")
    bpuUpdate.bits.ftqPtr := falseHitCorrectionReg.ftqPtr
    bpuUpdate.bits.invalidateUBTB := falseHitMatchesStage1
    bpuUpdate.bits.invalidateL1BTB := falseHitMatchesStage2
    bpuUpdate.bits.actualTaken := false.B
    bpuUpdate.bits.actualTarget := 0.U
    bpuUpdate.bits.cfi_idx.valid := true.B
    bpuUpdate.bits.cfi_idx.bits := falseHitCorrectionReg.offset
    bpuUpdate.bits.cfi_mispredicted := true.B
    bpuUpdate.bits.cfi_is_br := false.B
    bpuUpdate.bits.cfi_is_jal := false.B
    bpuUpdate.bits.cfi_is_jalr := false.B
    bpuUpdate.bits.rvcMask := 0.U
    bpuUpdate.bits.rvcKnownMask := 0.U
    bpuUpdate.bits.ghr := 0.U
    bpuUpdate.bits.is_commit_update := false.B
    bpuUpdate.bits.br_mask := 0.U
    bpuUpdate.bits.cfi_taken := false.B
    bpuUpdate.bits.pc := falseHitCorrectionReg.pc &
      (~((ssParams.fetchBytes - 1).U(ssParams.vaddrBitsExtended.W)))
    bpuUpdate.bits.meta := 0.U
    bpuUpdate.bits.stage1Meta := 0.U
    bpuUpdate.bits.stage2Meta := 0.U
  }
  io.toBpu.update := bpuUpdate
  
  // 调试信号
  dontTouch(bpuRedirect)
  // dontTouch(redirect)
  // dontTouch 只能作用在 chisel3.Data 上；这里保留该 memory 的 IO 以便调试/波形观察
  dontTouch(ftq_pred_mem.io)


  val backend_redirect_bits = RegEnable(backend_redirect.bits, backend_redirect.valid)

  val backend_redirect_pc_entry = WireInit(0.U.asTypeOf(new ftq_pc_entry))

  backend_redirect_pc_entry.startPC := backend_redirect_bits.target
  backend_redirect_pc_entry.predTarget := backend_redirect_bits.target
  // backend_redirect_pc_entry.fallThroughPC := backend_redirect_bits.target + 4.U
  // backend_redirect_pc_entry.fetchMask := 0.U
  // backend_redirect_pc_entry.cfi_idx := backend_redirect_bits.cfi_idx


  val frombpu_pc_entry = WireInit(0.U.asTypeOf(new ftq_pc_entry))

  frombpu_pc_entry.startPC := bpuS1Bundle.stage1Pred.bits.pc
  frombpu_pc_entry.cfi_idx := bpuS1Bundle.stage1Pred.bits.cfi_idx
  frombpu_pc_entry.predTarget := bpuS1Bundle.stage1Pred.bits.predicted_pc

  val stage2_pc_entry = WireInit(0.U.asTypeOf(new ftq_pc_entry))
  stage2_pc_entry.startPC := bpuS2Bundle.stage2Pred.bits.pc
  stage2_pc_entry.cfi_idx := bpuS2Bundle.stage2Pred.bits.cfi_idx
  stage2_pc_entry.predTarget := bpuS2Bundle.stage2Pred.bits.predicted_pc
  stage2_pc_entry.rawPredValid := bpuS2Bundle.stage2RawValid
  stage2_pc_entry.rawPredTaken := bpuS2Bundle.stage2RawTaken

  ftq_pc_mem.io.raddr(1) := backend_redirect_bits.ftqPtr.value

  val redirect_entry = ftq_pc_mem.io.rdata(1) // 获取原本的表项

  val new_entry = WireInit(redirect_entry)


  // S1 allocates a new entry; S2 updates the same entry in place.
  ftq_pc_mem.io.wen(0) := bpu_stage1_alloc
  ftq_pc_mem.io.waddr(0) := bpuS1Bundle.stage1Pred.bits.ftqPtr.value
  ftq_pc_mem.io.wdata(0) := frombpu_pc_entry
  ftq_pc_mem.io.wen(1) := bpu_stage2_update
  ftq_pc_mem.io.waddr(1) := bpuS2Bundle.stage2Pred.bits.ftqPtr.value
  ftq_pc_mem.io.wdata(1) := stage2_pc_entry

  commitTracker.io.allocate.valid := bpu_stage1_alloc
  commitTracker.io.allocate.bits := bpuS1Bundle.stage1Pred.bits.ftqPtr
  commitTracker.io.allocationHistory := bpuS1Bundle.stage1Pred.bits.ghr
  commitTracker.io.predictionHistory.valid := bpu_stage2_update
  commitTracker.io.predictionHistory.bits.ftqPtr := bpuS2Bundle.stage2Pred.bits.ftqPtr
  commitTracker.io.predictionHistory.bits.history := bpuS2Bundle.stage2Pred.bits.ghr
  

  
  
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
  val bpu_last_cycle_data = RegNext(frombpu_pc_entry, init = 0.U.asTypeOf(new ftq_pc_entry))
  val bpu_last_cycle_ptr  = RegNext(bpuS1Bundle.stage1Pred.bits.ftqPtr)

  val bpu_bypass_fire = bpu_last_cycle_fire && ifuPtr.value === bpu_last_cycle_ptr.value
  val bpu_stage2_bypass_fire = bpu_stage2_update &&
    bpuS2Bundle.stage2Pred.bits.ftqPtr.value === ifuPtr.value

  // XiangShan-style BPU flush: this is an FTQ-indexed kill, not a global
  // frontend redirect. Requests at or after the corrected entry are dropped
  // by IFU, while the FTQ entry itself is rewritten in place.
  val bpu_stage2_recover_ifu = bpu_stage2_override &&
    !isBefore(ifuPtr, bpuS2Bundle.stage2Pred.bits.ftqPtr)

  val redirect_target = RegNext(io.fromBackend.redirect.bits.target)
  val redirect_ftq_ptr = RegNext(io.fromBackend.redirect.bits.ftqPtr)
  val redirect_valid = RegNext(io.fromBackend.redirect.valid)


  // ========== IFU 写回处理 ==========
  val fromIfu = io.fromIfu
  val fromifu_bits = fromIfu.bits
  val fromifu_valid = fromIfu.valid && !backend_redirect.valid && !io.fromBackend.fencei

  val fromifu_mask = fromifu_bits.inst_mask.asUInt
  val fromifu_first_slot = PriorityEncoder(fromifu_mask)
  val wb_owner0_valid = fromifu_valid && fromifu_mask.orR
  val wb_owner0 = fromifu_bits.ftqPtr(fromifu_first_slot)
  val wb_owner1_mask = VecInit((0 until ssParams.fetchWidth).map(i =>
    fromifu_bits.inst_mask(i) && fromifu_bits.ftqPtr(i) =/= wb_owner0
  ))
  val wb_owner1_valid = wb_owner0_valid && wb_owner1_mask.asUInt.orR
  val wb_owner1 = Mux1H(wb_owner1_mask.zip(fromifu_bits.ftqPtr))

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
    commitUpdateValid,
    commitUpdate.ftqPtr.value,
    commitPtr.value
  )

  // Meta belongs to the committed branch FTQ entry; the SRAM response is
  // consumed one cycle after this request is issued.
  ftq_meta_mem.io.raddr(0) := Mux(commitUpdateValid, commitUpdate.ftqPtr.value, commitPtr.value)

  commitTracker.io.writebacks(0).valid := wb_owner0_valid
  commitTracker.io.writebacks(0).bits.ftqPtr := wb_owner0
  commitTracker.io.writebacks(0).bits.instructionMask := ifu_wb_data0.inst_mask
  commitTracker.io.writebacks(0).bits.branchMask := ifu_wb_data0.brMask.asUInt
  commitTracker.io.writebacks(0).bits.takenMask := UIntToOH(ifu_wb_data0.cfi_idx.bits, ssParams.bankWidth) &
    Fill(ssParams.bankWidth, ifu_wb_data0.cfi_idx.valid)
  commitTracker.io.writebacks(1).valid := wb_owner1_valid
  commitTracker.io.writebacks(1).bits.ftqPtr := wb_owner1
  commitTracker.io.writebacks(1).bits.instructionMask := ifu_wb_data1.inst_mask
  commitTracker.io.writebacks(1).bits.branchMask := ifu_wb_data1.brMask.asUInt
  commitTracker.io.writebacks(1).bits.takenMask := UIntToOH(ifu_wb_data1.cfi_idx.bits, ssParams.bankWidth) &
    Fill(ssParams.bankWidth, ifu_wb_data1.cfi_idx.valid)
  commitTracker.io.trailingHalf.valid := fromifu_valid && fromifu_bits.trailingHalf.valid
  commitTracker.io.trailingHalf.bits := fromifu_bits.trailingHalf.bits
  commitTracker.io.redirect.valid := frontendRedirect.valid
  commitTracker.io.redirect.bits.ftqPtr := frontendRedirect.bits.ftqPtr
  commitTracker.io.redirect.bits.offset := frontendRedirect.bits.cfi_idx
  commitTracker.io.redirect.bits.flushItself := frontendRedirect.bits.flushItself
  commitTracker.io.redirect.bits.cfiType := frontendRedirect.bits.cfi_type
  commitTracker.io.redirect.bits.taken := frontendRedirect.bits.taken
  // IFU direct-CFI correction is a local packet repair and deliberately does
  // not flush the ROB. It must therefore not invalidate FTQ generations that
  // the backend may still commit. Backend redirects and BPU S2 overrides are
  // the only events that kill younger ROB/FTQ owners here.
  commitTracker.io.flushYounger.valid := backend_redirect.valid
  commitTracker.io.flushYounger.bits := backend_redirect.bits.ftqPtr
  commitTracker.io.flushYoungerSlots.valid := ifuCorrection || bpu_stage2_override
  commitTracker.io.flushYoungerSlots.bits := Mux(ifuCorrection,
    correction.ftqPtr, bpuS2Bundle.stage2Pred.bits.ftqPtr)



  // 当 IFU 成功取指后，标记该表项为已取指
  when(fromifu_valid) {

  }

  // ========== FTQ 到 IFU 的取指请求 ==========
  // ifuPtr 指向下一个需要取指的表项（已在上面定义）
  
  // Calculate the pointer that will be visible after this cycle. The SRAM
  // address must follow the same redirect-aware next state as ifuPtr.
  val next_ifuPtr = WireInit(ifuPtr)
  when (s0_backend_redirect) {
    // Even a flush-itself replay retains the older prefix and its metadata.
    // The restarted stream receives a new FTQ generation after that entry.
    next_ifuPtr := backend_redirect.bits.ftqPtr + 1.U
  }.elsewhen (ifuCorrection) {
    // The corrected jump has already entered IBuffer. Retain that entry and
    // allocate its target at the following full circular pointer.
    next_ifuPtr := correction.ftqPtr + 1.U
  }.elsewhen (bpu_stage2_recover_ifu) {
    next_ifuPtr := bpuS2Bundle.stage2Pred.bits.ftqPtr
  }.elsewhen (io.toIfu.req.fire) {
    next_ifuPtr := ifuPtr + 1.U
  }
  
  // 读取 FTQ 表项数据 - 使用 next_ifuPtr 提前读取下一个条目
  // 注意：SyncDataModuleTemplate 是同步读 SRAM，有 1 周期延迟
  ftq_pc_mem.io.raddr(0) := next_ifuPtr.value
  val ifu_req_entry = ftq_pc_mem.io.rdata(0)


  // 由于 SRAM 读取有 1 周期延迟，需要将判断条件和 ftqPtr 打拍


  // 如果上个周期bpu 刚传输过来当前cycle需要使用的数据 ， 直接bypass 过来

  val toifu_data = Mux(bpu_stage2_bypass_fire, stage2_pc_entry.toIfuBundle,
                   Mux(bpu_bypass_fire,bpu_last_cycle_data.toIfuBundle,
                   Mux(redirect_valid && redirect_ftq_ptr.value === ifuPtr.value, backend_redirect_pc_entry.toIfuBundle,
                   ifu_req_entry.toIfuBundle)))
  
  
  val entry_can_send = Wire(Bool())
  
  // TODO:如果是按照读取第二个cycle 就有效来说，这样写就够了
  // 但是如果要让数据在第3个cycle 输出的话 ，现在还差了一点
  when (bpu_bypass_fire || bpu_stage2_bypass_fire) { // bpu输入的数据直接bypass
    entry_can_send := true.B
  }.otherwise {
    entry_can_send := ifuPtr =/= bpuPtr  // 先试一下， 理论上 ifuPtr 应该落后于 bpuPtr, 在追上 bpu 的时候，就是发送完了
  }

  // 发送请求给 IFU
  // 使用打拍后的信号，确保和 SRAM 读出的数据时序对齐
  io.toIfu.req.valid := entry_can_send
  io.toIfu.ftqPtr := ifuPtr
  io.toIfu.req.bits := toifu_data


  // BUG: 后面需要处理重定向
  io.toIcache.req.valid := entry_can_send
  // io.toIcache.bits.ftqPtr := ifuPtr
  io.toIcache.req.bits.fallThroughPC := toifu_data.fallThroughPC
  io.toIcache.req.bits.startPC := toifu_data.startPC
  io.toIcache.req.bits.fetchMask := toifu_data.fetchMask
  io.toIcache.req.bits.cfi_idx := toifu_data.cfi_idx
  io.toIcache.req.bits.predTarget := toifu_data.predTarget


  dontTouch(io.toIfu)

  // Redirects leave completion bits behind outside the surviving interval.
  // Retire only an allocated head, and let redirects settle before testing
  // that interval. In particular, an empty queue must not consume stale bits
  // while BPU allocates a new entry at the same physical index.
  val canRetire = commitPtr =/= bpuPtr && !frontendRedirect.valid &&
    !bpu_stage2_override && commitTracker.io.headComplete &&
    !commitTracker.io.training.valid && !commitUpdatePending
  commitTracker.io.retire.valid := canRetire
  commitTracker.io.retire.bits := commitPtr
  when(canRetire) {
    commitPtr := commitPtr + 1.U
  }

  val retireCandidate = commitPtr =/= bpuPtr
  val retireRedirectBlocked = retireCandidate && (frontendRedirect.valid || bpu_stage2_override)
  val retireIncompleteBlocked = retireCandidate && !retireRedirectBlocked &&
    !commitTracker.io.headComplete
  // A head may contain both unknown and waiting parcels. Count it as unknown
  // first because IFU writeback precedes the ROB-waiting state.
  val retireIncompleteUnknown = retireIncompleteBlocked && commitTracker.io.headHasUnknown
  val retireIncompleteWaiting = retireIncompleteBlocked && !commitTracker.io.headHasUnknown &&
    commitTracker.io.headHasWaiting
  val retireTrainingBlocked = retireCandidate && !retireRedirectBlocked &&
    commitTracker.io.headComplete && commitTracker.io.training.valid
  val retireUpdateBlocked = retireCandidate && !retireRedirectBlocked &&
    commitTracker.io.headComplete && !commitTracker.io.training.valid && commitUpdatePending
  val bpuS1BlockedFullOnly = io.fromBpu.s1.valid && !canAlloc && bpuUpdateReady
  val bpuS1BlockedRedirectOnly = io.fromBpu.s1.valid && canAlloc && !bpuUpdateReady
  val bpuS1BlockedFullAndRedirect = io.fromBpu.s1.valid && !canAlloc && !bpuUpdateReady
  val fullRetireS1CreditOpportunity = !canAlloc && canRetire && io.fromBpu.s1.valid && bpuUpdateReady

  // Passive FTQ accounting. `no_entry` means the IFU cursor caught the BPU
  // cursor; `ifu_req_blocked` means an entry exists but the IFU/ICache side
  // cannot accept it. Keeping these separate identifies the real empty-source
  // boundary without changing pointer or redirect behavior.
  val ftqNoEntry = (ifuPtr === bpuPtr) && !bpu_bypass_fire && !bpu_stage2_bypass_fire
  superscalar.perf.PerformanceAnalysis.observe("ftq", Seq(
    "cycles" -> 1.U(1.W),
    "occupancy" -> validEntries,
    "bpu_s1_fire" -> io.fromBpu.s1.fire.asUInt,
    "bpu_s2_fire" -> io.fromBpu.s2.fire.asUInt,
    "bpu_s1_blocked" -> (io.fromBpu.s1.valid && !io.fromBpu.s1.ready).asUInt,
    "bpu_s1_blocked_full_only" -> bpuS1BlockedFullOnly.asUInt,
    "bpu_s1_blocked_redirect_only" -> bpuS1BlockedRedirectOnly.asUInt,
    "bpu_s1_blocked_full_and_redirect" -> bpuS1BlockedFullAndRedirect.asUInt,
    "full_retire_s1_credit_opportunity" -> fullRetireS1CreditOpportunity.asUInt,
    "bpu_s2_blocked" -> (io.fromBpu.s2.valid && !io.fromBpu.s2.ready).asUInt,
    "bpu_alloc" -> bpu_stage1_alloc.asUInt,
    "bpu_s2_update" -> bpu_stage2_update.asUInt,
    "bpu_s2_override" -> bpu_stage2_override.asUInt,
    "can_alloc" -> canAlloc.asUInt,
    "full" -> (!canAlloc).asUInt,
    "no_entry" -> ftqNoEntry.asUInt,
    "ifu_req_valid" -> io.toIfu.req.valid.asUInt,
    "ifu_req_fire" -> io.toIfu.req.fire.asUInt,
    "ifu_req_blocked" -> (io.toIfu.req.valid && !io.toIfu.req.ready).asUInt,
    "bpu_bypass" -> bpu_bypass_fire.asUInt,
    "s2_bypass" -> bpu_stage2_bypass_fire.asUInt,
    "frontend_redirect" -> frontendRedirect.valid.asUInt,
    "backend_redirect" -> backend_redirect.valid.asUInt,
    "ifu_correction" -> ifuCorrection.asUInt,
    "redirect_blackout" -> (!bpuUpdateReady).asUInt,
    "head_complete" -> commitTracker.io.headComplete.asUInt,
    "training_pending" -> (commitTracker.io.training.valid || commitUpdatePending).asUInt,
    "retire_candidate" -> retireCandidate.asUInt,
    "retire_block_redirect" -> retireRedirectBlocked.asUInt,
    "retire_block_incomplete" -> retireIncompleteBlocked.asUInt,
    "retire_block_incomplete_unknown" -> retireIncompleteUnknown.asUInt,
    "retire_block_incomplete_waiting" -> retireIncompleteWaiting.asUInt,
    "retire_block_training_valid" -> retireTrainingBlocked.asUInt,
    "retire_block_update_pending" -> retireUpdateBlocked.asUInt,
    "retire" -> canRetire.asUInt
  ))

  assert(validEntries <= ssParams.ftqSize.U, "FTQ pointers exceed allocated capacity")

  // 当 IFU 接受请求后，ifuPtr 前进

  // 重定向时需要调整 ifuPtr, 和bpuPtr

  // 当后端触发重定向的时候,更新bpuPtr指针和ifuPtr 指针到重定向指针

  // 重定向 
  // cycle 0 ftq 读取重定向数据 ，更新指针，建立新的表项
  // cycle 1 获取到 原本的entry 
  // cycle 2 写入 新的 entry

  ifuPtr := next_ifuPtr


  when (s0_backend_redirect) {
    bpuPtr := backend_redirect.bits.ftqPtr + 1.U
  }.elsewhen (ifuCorrection) {
    bpuPtr := correction.ftqPtr + 1.U
  }.elsewhen (bpu_stage2_override) {
    bpuPtr := bpuS2Bundle.stage2Pred.bits.ftqPtr + 1.U
  }.elsewhen(bpu_stage1_alloc) {
    bpuPtr := bpuPtr + 1.U
  }


  // redirect 必须在后端给出的当拍就送到 IFU/ICache。
  // 否则会出现：
  // cycle 0 更新 ifuPtr 到 redirect 目标；
  // cycle 1 FTQ 开始发送新目标请求，但延迟一拍的 redirect 也正好到 IFU，
  // 结果这拍请求被 IFU 直接冲掉。
  io.toIfu.redirect := backend_redirect

  // BPU S2 override is indexed by FTQ entry. It must not become a global
  // ICache redirect: that would stall an older, surviving IFU F1 request.
  // ICache demand-pipe flush remains reserved for backend redirects.
  io.toIcache.redirect := frontendRedirect

  // BPU S2/S3 overrides use an indexed flush path. This keeps them out of
  // the ordinary backend redirect path and avoids flushing unrelated older
  // requests or creating a ready/redirect combinational loop.
  io.toIfu.flushFromBpu.s2.valid := bpu_stage2_override
  io.toIfu.flushFromBpu.s2.bits := bpuS2Bundle.stage2Pred.bits.ftqPtr
  io.toIfu.flushFromBpu.s3.valid := false.B
  io.toIfu.flushFromBpu.s3.bits := 0.U.asTypeOf(new FtqPtr)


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
