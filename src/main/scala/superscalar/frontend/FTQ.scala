package superscalar.frontend

import chisel3._
import chisel3.util._
import superscalar._
import org.chipsalliance.cde.config.Parameters
import utility._
import superscalar.common._
import superscalar.backend.BackendBundles.CommitSignal
import freechips.rocketchip.regmapper.RegField.w
import superscalar.frontend.BPU.{PredictorResponse, PredictorRequest, SelectedBranchPrediction}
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
  
  // 辅助方法：判断是否有各类跳转
  def hasJal = jmpInfo.valid && !jmpInfo.bits(0)
  def hasJalr = jmpInfo.valid && jmpInfo.bits(0)
  def hasCall = jmpInfo.valid && jmpInfo.bits(1)
  def hasRet = jmpInfo.valid && jmpInfo.bits(2)
  
  // 从 IFU 写回数据中提取信息
  def fromIfuWriteback(ifuResp: ftqRespBundle): Unit = {
    val brInfo = ifuResp.brInfo
    
    // 保存 PC 值
    this.pcs := ifuResp.pcs
    
    // 提取分支指令掩码：只有条件分支指令才设置为 true
    this.brMask := VecInit(brInfo.map(br => br.cfi_type === CFI_BR))
    
    // 提取跳转指令信息（JAL/JALR）
    val jmp_mask = VecInit(brInfo.zipWithIndex.map { case (br, i) =>
      ifuResp.inst_mask(i) && (br.cfi_type === CFI_JAL || br.cfi_type === CFI_JALR)
    })
    
    this.jmpInfo.valid := jmp_mask.asUInt.orR
    
    // 使用 ParallelPriorityMux 找到第一个跳转指令的信息
    this.jmpInfo.bits := ParallelPriorityMux(
      jmp_mask,
      brInfo.map(br => VecInit(br.cfi_type === CFI_JALR, br.is_call, br.is_ret))
    )
    
    // 找到第一个跳转指令的位置
    this.jmpOffset := ParallelPriorityEncoder(jmp_mask)
    
    // JAL 目标地址
    this.jalTarget := ifuResp.jalTarget
    
    // 控制流指令位置
    this.cfi_idx := ifuResp.cfi_idx
    
    // 有效指令掩码
    this.inst_mask := ifuResp.inst_mask.asTypeOf(this.inst_mask)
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
  val req = Decoupled(new IFURequestBundle)

}


class ftqToIcacheIO(implicit p: Parameters) extends SSBundle {

  val req = Decoupled(new IcacheRequestBundle)
  val redirect = Valid(new RedirectBundle)

}

class UpdateBpuBundle(implicit p: Parameters) extends SSBundle {
  val ftqPtr = new FtqPtr
  val actualTaken = Bool()
  val actualTarget = UInt(ssParams.vaddrBitsExtended.W)
  val cfi_idx = Valid(UInt(log2Ceil(ssParams.fetchWidth).W))
  val cfi_mispredicted = Bool()
  val cfi_is_br = Bool()
  val cfi_is_jal = Bool()
  val cfi_is_jalr = Bool()
  
  // 多级预测器更新支持
  val ghr = UInt(ssParams.bpuGHRWidth.W)  // 更新时使用的GHR值
  val is_commit_update = Bool()  // 是否是提交后的更新
  val br_mask = UInt(ssParams.bankWidth.W)  // 分支指令掩码
  val cfi_taken = Bool()  // 控制流指令是否跳转
  val pc = UInt(ssParams.vaddrBitsExtended.W)  // PC值
  // 来自 BPU 预测阶段的 meta 快照（各子预测器 FooMeta 串接而成）
  val meta = UInt(ssParams.bpuMaxMetaLength.W)
}

class FtqToBpuIO(implicit p: Parameters) extends SSBundle {
  // 有些是直接valid 的 ， 有些是直接传递的
  val ftqPtr = Output(new FtqPtr)
  val redirect = Valid(new RedirectBundle)
  val update = Valid(new UpdateBpuBundle) // 提交的时候更新的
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
  
}



class IcacheRequestBundle(implicit p: Parameters) extends SSBundle {

  val startPC       = UInt(ssParams.vaddrBitsExtended.W)  // 取指块起始PC
  val fallThroughPC = UInt(ssParams.vaddrBitsExtended.W)  // 顺序执行的下一个PC
  val fetchMask     = UInt(ssParams.fetchWidth.W)         // 有效指令槽掩码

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

  
  // 各 stage 的预测结果（每个 stage 独立，只包含被选中的槽位信息）
  val stage1Pred = Valid(new SelectedBranchPrediction)  // S1 预测结果
  
  val stage2Pred = Valid(new SelectedBranchPrediction)  // S2 预测结果

  def selectStagePred = PriorityMux(Seq((stage2Pred.valid && stage2Pred.bits.redirect) -> stage2Pred, 
                                        stage1Pred.valid ->stage1Pred ))

  def SelectStage  = PriorityMux(Seq((stage2Pred.valid && stage2Pred.bits.redirect) -> 2.U,
                                  stage1Pred.valid -> 1.U))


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


    val fromBpu = Flipped(Decoupled(new BPUtoFTQBundle))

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
  val fetched = RegInit(VecInit(Seq.fill(ssParams.ftqSize)(true.B)))
  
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

  // 没有ren 信号，ren 一直使能
  // 理论上ftq 一定要是双端口的 ，因为bpu 写入 ， 和 ftq 读出都是非常频繁的
  val ftq_pc_mem = Module(new SyncDataModuleTemplate(
    new ftq_pc_entry, 
    ssParams.ftqSize, 
    numRead = 2,  // IFU 读取 + BPU 更新读取
    numWrite = 1, // BPU 写入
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
    numWrite = 1, // 写回写入
  ))
  
  // FTQ 预测信息存储：存储各 stage 的预测结果
  val ftq_pred_mem = Module(new SyncDataModuleTemplate(
    new ftq_pred_entry,
    ssParams.ftqSize,
    numRead = 1,  // 读取预测结果用于比较
    numWrite = 1  // 写入预测结果
  ))

  // FTQ meta 子队列：每个 entry 存一份来自 BPU 的 meta 快照
  class ftq_meta_entry(implicit p: Parameters) extends SSBundle {
    val meta = UInt(ssParams.bpuMaxMetaLength.W)
  }

  val ftq_meta_mem = Module(new SyncDataModuleTemplate(
    new ftq_meta_entry,
    ssParams.ftqSize,
    numRead = 1,  // 提交阶段读取
    numWrite = 1  // BPU 写入
  ))

  // 取指块内部的每一条指令需要有提交状态
  val commitqueue = RegInit(VecInit(Seq.fill(ssParams.ftqSize)(
       VecInit(Seq.fill(ssParams.bankWidth)(false.B)))))

  // val committed = RegInit(VecInit(Seq.fill(ssParams.ftqSize)(false.B)))
  // TODO: 由于sram 内层做了bypass , 所以同一个cycle 的读写能够在下一个cycle 读出有效数据

  // ========== 覆盖预测比较逻辑 ==========
  
  // ========== BPU 预测结果处理 ==========
  val bpuBundle = io.fromBpu.bits
  
  // 根据 stage 字段确定对应的 ftqPtr
  // val currentFtqPtr = Mux(
  //   bpuBundle.stage === 1.U, bpuBundle.stage1Pred.bits.ftqPtr,
  //   Mux(bpuBundle.stage === 2.U, bpuBundle.stage2Pred.bits.ftqPtr, bpuBundle.stage3Pred.bits.ftqPtr)
  // )

  val currentFtqPtr = bpuBundle.stage1Pred.bits.ftqPtr

  
  // 读取对应 entry 的预测结果
  ftq_pred_mem.io.raddr(0) := currentFtqPtr.value
  val entryPreds = ftq_pred_mem.io.rdata(0)
  
  // 更新对应 stage 的预测结果
  val updatedEntry = Wire(new ftq_pred_entry)
  updatedEntry := entryPreds
  // when(bpuBundle.stage === 1.U) {
  //   updatedEntry.stage1Pred := bpuBundle.stage1Pred
  // }.elsewhen(bpuBundle.stage === 2.U) {
  //   updatedEntry.stage2Pred := bpuBundle.stage2Pred
  // }.otherwise {
  //   updatedEntry.stage3Pred := bpuBundle.stage3Pred
  // }


  updatedEntry.stage1Pred := bpuBundle.stage1Pred


  
  // 检查是否需要 redirect（如果 winnerStage 变化，或者预测结果与之前不同）
  // val needRedirect = (winnerStage =/= entryPreds.winnerStage) && finalPred.valid

  val select_bpu_resp = io.fromBpu.bits.selectStagePred
  val select_bpu_stage = io.fromBpu.bits.SelectStage


  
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
  
  // 写回更新后的预测结果
  ftq_pred_mem.io.wen(0) := io.fromBpu.fire
  ftq_pred_mem.io.waddr(0) := currentFtqPtr.value
  updatedEntry.winnerStage := DontCare
  ftq_pred_mem.io.wdata(0) := updatedEntry

  // 同时写入对应 entry 的 meta 快照
  ftq_meta_mem.io.wen(0) := io.fromBpu.fire
  ftq_meta_mem.io.waddr(0) := currentFtqPtr.value
  ftq_meta_mem.io.wdata(0).meta := bpuBundle.meta
  
  // ========== 统一处理 redirect ==========
  val backend_redirect = io.fromBackend.redirect
  
  // 主要是要更新指针
  io.fromBpu.ready := canAlloc && !backend_redirect.valid  && !RegNext(backend_redirect.valid) 
  io.toBpu.ftqPtr := bpuPtr
  
  // 通过 io.toBpu.redirect 发送回 BPU
  io.toBpu.redirect := backend_redirect

  val commitUpdate = Wire(new CommitSignal)
  commitUpdate := 0.U.asTypeOf(new CommitSignal)
  for (i <- (0 until ssParams.commitWidth).reverse) {
    when (io.fromBackend.commit(i).valid && !io.fromBackend.commit(i).is_walk &&
      io.fromBackend.commit(i).is_br && io.fromBackend.commit(i).resolved) {
      commitUpdate := io.fromBackend.commit(i)
    }
  }

  val bpuUpdate = Wire(Valid(new UpdateBpuBundle))
  bpuUpdate.valid := commitUpdate.valid && commitUpdate.is_br && commitUpdate.resolved
  bpuUpdate.bits.ftqPtr := commitUpdate.ftqPtr
  bpuUpdate.bits.actualTaken := commitUpdate.actual_taken
  bpuUpdate.bits.actualTarget := commitUpdate.actual_target
  bpuUpdate.bits.cfi_idx.valid := true.B
  bpuUpdate.bits.cfi_idx.bits := commitUpdate.cfi_idx
  bpuUpdate.bits.cfi_mispredicted := false.B
  bpuUpdate.bits.cfi_is_br := commitUpdate.cfi_type === CFI_BR
  bpuUpdate.bits.cfi_is_jal := commitUpdate.cfi_type === CFI_JAL
  bpuUpdate.bits.cfi_is_jalr := commitUpdate.cfi_type === CFI_JALR
  bpuUpdate.bits.ghr := 0.U
  bpuUpdate.bits.is_commit_update := bpuUpdate.valid
  bpuUpdate.bits.br_mask := Mux(
    commitUpdate.cfi_type === CFI_BR,
    UIntToOH(commitUpdate.cfi_idx, ssParams.bankWidth),
    0.U
  )
  bpuUpdate.bits.cfi_taken := commitUpdate.actual_taken
  bpuUpdate.bits.pc := commitUpdate.pc & (~((ssParams.fetchBytes - 1).U(ssParams.vaddrBitsExtended.W)))
  bpuUpdate.bits.meta := 0.U
  io.toBpu.update := bpuUpdate
  
  // 调试信号
  dontTouch(bpuRedirect)
  // dontTouch(redirect)
  // dontTouch 只能作用在 chisel3.Data 上；这里保留该 memory 的 IO 以便调试/波形观察
  dontTouch(ftq_pred_mem.io)


  val backend_redirect_bits = RegEnable(backend_redirect.bits, backend_redirect.valid)

  val backend_redirect_pc_entry = WireInit(0.U.asTypeOf(new ftq_pc_entry))

  backend_redirect_pc_entry.startPC := backend_redirect_bits.target
  // backend_redirect_pc_entry.fallThroughPC := backend_redirect_bits.target + 4.U
  // backend_redirect_pc_entry.fetchMask := 0.U
  // backend_redirect_pc_entry.cfi_idx := backend_redirect_bits.cfi_idx


  val frombpu_pc_entry = WireInit(0.U.asTypeOf(new ftq_pc_entry))

  frombpu_pc_entry.startPC := select_bpu_resp.bits.pc
  frombpu_pc_entry.cfi_idx := select_bpu_resp.bits.cfi_idx



  ftq_pc_mem.io.raddr(1) := backend_redirect_bits.ftqPtr.value

  val redirect_entry = ftq_pc_mem.io.rdata(1) // 获取原本的表项

  val new_entry = WireInit(redirect_entry)


  // 当和bpu 成功握手 , 写入相关的表项
  ftq_pc_mem.io.wen(0) := io.fromBpu.fire 
  ftq_pc_mem.io.waddr(0) := bpuPtr.value
  ftq_pc_mem.io.wdata(0) :=  frombpu_pc_entry

  when (io.fromBpu.fire) {
    commitqueue(bpuPtr.value) := 0.U.asTypeOf(commitqueue(bpuPtr.value))
  }
  

  
  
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
  
  val bpu_last_cycle_fire = RegNext(io.fromBpu.fire, init = false.B)
  val bpu_last_cycle_data = RegNext(frombpu_pc_entry, init = 0.U.asTypeOf(new ftq_pc_entry))
  val bpu_last_cycle_ptr  = RegNext(bpuPtr)

  val bpu_bypass_fire = bpu_last_cycle_fire && ifuPtr.value === bpu_last_cycle_ptr.value

  val redirect_target = RegNext(io.fromBackend.redirect.bits.target)
  val redirect_ftq_ptr = RegNext(io.fromBackend.redirect.bits.ftqPtr)
  val redirect_valid = RegNext(io.fromBackend.redirect.valid)


  // ========== IFU 写回处理 ==========
  val fromIfu = io.fromIfu
  val fromifu_bits = fromIfu.bits
  val fromifu_valid = fromIfu.valid

  // 创建写回数据并填充
  val ifu_wb_data = Wire(new FTQWbEntry)
  ifu_wb_data.fromIfuWriteback(fromifu_bits)
  
  ftq_wb_mem.io.wen(0)   := fromifu_valid
  ftq_wb_mem.io.waddr(0) := fromifu_bits.ftqPtr.value
  ftq_wb_mem.io.wdata(0) := ifu_wb_data

  // BUG:为了通过编译先这么写
  ftq_wb_mem.io.raddr(0) := commitPtr.value

  // 提交阶段读取当前 entry 的 meta（后续可用于训练 BPU）
  ftq_meta_mem.io.raddr(0) := commitPtr.value

  // 反转一下，先写入
  when (io.fromBackend.redirect.valid) {
    val cfi_idx = io.fromBackend.redirect.bits.cfi_idx
    // 生成掩码：将 cfi_idx 之后的位置都置1
    // 如果 cfi_idx + 1 >= bankWidth，则所有位都是0（没有位置需要置1）
    val next_idx = cfi_idx + 1.U
    val mask_low = Mux(next_idx >= ssParams.bankWidth.U, 
                       Fill(ssParams.bankWidth, 1.U),
                       ((1.U << next_idx) - 1.U)(ssParams.bankWidth - 1, 0))
    val mask = (~mask_low)(ssParams.bankWidth - 1, 0)
    // 将掩码转换为 Vec[Bool] 格式
    when (io.fromBackend.redirect.bits.flushItself) {

    }.otherwise(
      commitqueue(io.fromBackend.redirect.bits.ftqPtr.value) := commitqueue(io.fromBackend.redirect.bits.ftqPtr.value).zip(VecInit(mask.asBools)).map({case (a, b) => a | b})
    )

  }.elsewhen(fromifu_valid) {
    commitqueue(fromifu_bits.ftqPtr.value) := ifu_wb_data.inst_mask.asTypeOf(commitqueue(fromifu_bits.ftqPtr.value)).map(~_)
  }



  // 当 IFU 成功取指后，标记该表项为已取指
  when(fromifu_valid) {

  }

  // ========== FTQ 到 IFU 的取指请求 ==========
  // ifuPtr 指向下一个需要取指的表项（已在上面定义）
  
  // 计算下一个 ifuPtr（用于提前读取，支持连续 fire）
  // 如果当前周期 fire，则下一个周期读取 ifuPtr+1；否则读取 ifuPtr
  val next_ifuPtr = Mux(io.toIfu.req.fire, ifuPtr + 1.U, ifuPtr)
  
  // 读取 FTQ 表项数据 - 使用 next_ifuPtr 提前读取下一个条目
  // 注意：SyncDataModuleTemplate 是同步读 SRAM，有 1 周期延迟
  ftq_pc_mem.io.raddr(0) := next_ifuPtr.value
  val ifu_req_entry = ftq_pc_mem.io.rdata(0)


  // 由于 SRAM 读取有 1 周期延迟，需要将判断条件和 ftqPtr 打拍


  // 如果上个周期bpu 刚传输过来当前cycle需要使用的数据 ， 直接bypass 过来

  val toifu_data = Mux(bpu_bypass_fire,bpu_last_cycle_data.toIfuBundle,
                   Mux(redirect_valid && redirect_ftq_ptr.value === ifuPtr.value, backend_redirect_pc_entry.toIfuBundle,
                   ifu_req_entry.toIfuBundle))
  
  
  val entry_can_send = Wire(Bool())
  
  // TODO:如果是按照读取第二个cycle 就有效来说，这样写就够了
  // 但是如果要让数据在第3个cycle 输出的话 ，现在还差了一点
  when (bpu_bypass_fire) { // bpu输入的数据直接bpyass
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


  dontTouch(io.toIfu)

  // 一个取指块8条指令
  io.fromBackend.commit.map { i => 
    when (i.valid) {
     commitqueue(i.ftqPtr.value)(i.pc(log2Ceil(ssParams.bankWidth),1)) := true.B
    }
  }

  when(commitqueue(commitPtr.value).reduce(_&_)) {
    commitPtr := commitPtr + 1.U
  }

  // 当 IFU 接受请求后，ifuPtr 前进

  // 重定向时需要调整 ifuPtr, 和bpuPtr

  // 当后端触发重定向的时候,更新bpuPtr指针和ifuPtr 指针到重定向指针

  // 重定向 
  // cycle 0 ftq 读取重定向数据 ，更新指针，建立新的表项
  // cycle 1 获取到 原本的entry 
  // cycle 2 写入 新的 entry

  val s0_backend_redirect = backend_redirect.valid 


  when (s0_backend_redirect) {
    ifuPtr := Mux(backend_redirect.bits.flushItself,backend_redirect.bits.ftqPtr, backend_redirect.bits.ftqPtr + 1.U)
  }.elsewhen(io.toIfu.req.fire) {
    ifuPtr := ifuPtr + 1.U
  }


  when (s0_backend_redirect) {
    bpuPtr := Mux(backend_redirect.bits.flushItself,backend_redirect.bits.ftqPtr, backend_redirect.bits.ftqPtr + 1.U)
  }.elsewhen(io.fromBpu.fire) {
    bpuPtr := bpuPtr + 1.U
  }


  // redirect 必须在后端给出的当拍就送到 IFU/ICache。
  // 否则会出现：
  // cycle 0 更新 ifuPtr 到 redirect 目标；
  // cycle 1 FTQ 开始发送新目标请求，但延迟一拍的 redirect 也正好到 IFU，
  // 结果这拍请求被 IFU 直接冲掉。
  io.toIfu.redirect := backend_redirect

  io.toIcache.redirect := backend_redirect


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
