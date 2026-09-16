package superscalar.frontend.BPU

import chisel3._
import chisel3.util._
import superscalar._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.frontend.{FtqToBpuIO, BPUtoFTQBundle, FtqPtr}

/**
 * BPU - Branch Prediction Unit
 * 
 * 可配置的多级覆盖预测器（Overriding Predictor）
 * 
 * 参照BOOM的设计模式：
 * - 通过配置参数选择使用的预测器
 * - 预测器实现统一的BasePredictor接口
 * - 支持预测器的可插拔替换
 * 
 * 架构：
 * - Stage 1 (1周期): uBTB - 快速预测（方向+地址）
 * - Stage 2 (2周期): GShare - 更准确的预测
 * - Stage 3 (3周期): PHT - 最高准确率（可选）
 * 
 * 覆盖预测机制：
 * - 每一级都产生预测结果
 * - 后续级的预测结果与前面级比较
 * - 如果不同，触发重定向，使用更准确的预测结果
 */
class BPU(implicit p: Parameters) extends SSModule {
  val io = IO(new Bundle {
    val fromFtq = Flipped(new FtqToBpuIO)
    val toFtq = Decoupled(new BPUtoFTQBundle())

    // 初始 PC
    val initPC = Input(UInt(ssParams.vaddrBitsExtended.W))
    val start = Input(Bool())
    val branchPredictionPerf = Output(new BranchPredictionPerfEvents)
  })

  // ========== 辅助函数 ==========
  def bankAlign(addr: UInt) = ~(~addr | (2 * ssParams.bankWidth-1).U)

  def nextFetch(addr:UInt) = {
    bankAlign(addr) + (2 * ssParams.bankWidth).U
  }

  // fetchMask 就是从分支地址开始，到下一个block 
  def fetchMask(addr: UInt) = { 
    val idx = addr(
      log2Ceil(ssParams.bankWidth) + log2Ceil(ssParams.coreInstBytes) - 1,
      log2Ceil(ssParams.coreInstBytes)
    )
    ((1 << ssParams.fetchWidth)-1).U << idx
  }

  /**
   * 提取控制流跳转信息
   * 
   * 从预测结果中找出第一个需要跳转的槽位（JAL 或 taken 的分支）
   * 
   * @param fetchMask 有效指令槽掩码
   * @param preds 预测结果向量
   * @return (has_taken: Bool, taken_idx: UInt, predicted_pc: UInt)
   */
  def extractTakenInfo(
    fetchMask: UInt,
    preds: Vec[BranchPrediction]
  ): (Bool, UInt, UInt) = {
    val takens = (0 until ssParams.bankWidth).map { i =>
      fetchMask(i) && preds(i).valid && preds(i).taken && 
      (preds(i).is_jal || (preds(i).is_br && preds(i).taken))
    }
    val has_taken = takens.reduce(_ || _)
    val taken_idx = PriorityEncoder(VecInit(takens))
    val predicted_pc = Mux1H(VecInit(takens), preds.map(_.predicted_pc))
    (has_taken, taken_idx, predicted_pc)
  }

  /**
   * 构建被选中的分支槽位预测信息
   * 
   * 从 extractTakenInfo 的结果和预测响应中构建 SelectedBranchPrediction
   * 
   * @param has_taken 是否有跳转
   * @param taken_idx 被选中的槽位索引
   * @param predicted_pc 预测的目标地址
   * @param preds 所有槽位的预测结果向量
   * @param resp_ghr 预测响应的 GHR（当没有 taken 时使用）
   * @param stage 预测器阶段编号
   * @param ftqPtr FTQ 指针
   * @param redirect 是否需要重定向
   * @return SelectedBranchPrediction
   */
  def buildSelectedPrediction(
    pc: UInt,
    has_taken: Bool,
    taken_idx: UInt,
    predicted_pc: UInt,
    preds: Vec[BranchPrediction],
    resp_ghr: UInt,
    stage: UInt,
    ftqPtr: FtqPtr,
    redirect: Bool
  ): SelectedBranchPrediction = {
    val selectedPred = Wire(new SelectedBranchPrediction)
    selectedPred.pc := pc
    selectedPred.taken := has_taken
    selectedPred.predicted_pc := Mux(has_taken, predicted_pc, nextFetch(pc))
    selectedPred.cfi_idx.valid := has_taken
    selectedPred.cfi_idx.bits := taken_idx
    // 从被选中的槽位提取其他信息
    when(has_taken) {
      selectedPred.is_br := preds(taken_idx).is_br
      selectedPred.is_jal := preds(taken_idx).is_jal
      selectedPred.ghr := preds(taken_idx).ghr
    }.otherwise {
      selectedPred.is_br := false.B
      selectedPred.is_jal := false.B
      selectedPred.ghr := resp_ghr
    }
    selectedPred.stage := stage
    selectedPred.ftqPtr := ftqPtr
    selectedPred.redirect := redirect
    selectedPred
  }


  // ========== 通过工厂创建预测器阶段 ==========
  val predictorStages = PredictorFactory.createPredictorStages


  // 确保至少有一个预测器
  require(predictorStages.nonEmpty, "至少需要启用一个预测器")

  // ========== 创建Composer模块 ==========
  val composer = Module(new Composer(predictorStages))

  composer.io.updateMeta <> DontCare
  
  // ========== GHR管理 ==========
  val ghr = Module(new GHR)

  val reset_pc = io.initPC

  // ========== PC管理 ==========
  val s0PcReg = RegInit(0.U(ssParams.vaddrBitsExtended.W))
  val startInitialized = RegInit(false.B)
  val startRequest = io.start && !startInitialized

  val s0_fire,s1_fire,s2_fire,s3_fire = WireInit(false.B)
  val s0_pc = Wire(UInt(ssParams.vaddrBitsExtended.W))

  when (!io.start) {
    startInitialized := false.B
  }.elsewhen(startRequest && s0_fire) {
    startInitialized := true.B
  }

  // ========== 维护发送给 FTQ 的 bundle（包含所有 stage 的结果）==========
  val toFtqBundle = WireInit(0.U.asTypeOf(new BPUtoFTQBundle()))
  
  // 调试信号
  dontTouch(toFtqBundle)

  val redirect_req = io.fromFtq.redirect
  val s1_ready,s2_ready,s3_ready = WireInit(false.B)
  val s1_flush,s2_flush,s3_flush = WireInit(false.B)
  
  // Stage valid 寄存器
  val s1_valid,s2_valid,s3_valid = WireInit(false.B)

  val s2_redirect = WireInit(false.B)
  
  // Flush all in-flight prediction requests on a backend redirect.
  s3_flush := io.fromFtq.redirect.valid
  s2_flush := io.fromFtq.redirect.valid
  s1_flush := io.fromFtq.redirect.valid

  dontTouch(s1_ready)
  dontTouch(s2_ready)
  dontTouch(s3_ready)
  dontTouch(s0_fire)
  dontTouch(s1_fire)
  dontTouch(s2_fire)
  dontTouch(s3_fire)

  s1_valid := generatePipeControl(s0_fire, s1_fire, s1_flush, false.B)
  s2_valid := generatePipeControl(s1_fire, s2_fire, s2_flush, s1_flush)
  s3_valid := generatePipeControl(s2_fire, s3_fire, s3_flush, s2_flush)

  
  // 使用 valid_reg 作为 s*_valid
  val s0_valid = s0_fire

  // ========== 向所有预测器发送请求 ==========
  val s0_mask = fetchMask(s0_pc)
  predictorStages.foreach { stage =>
    val req = Wire(Valid(new PredictorRequest))
    req.valid := s0_valid
    req.bits.pc := s0_pc
    req.bits.ghr := ghr.io.currentGHR
    req.bits.fetchMask := s0_mask  // 传递fetchMask
    stage.io.req := req
  }

  // ========== 将 BPU 的 fire/flush 广播给各个预测器，并汇总 ready ==========
  //
  // stage 编号约定：
  // - 0: Stage 1（uBTB）
  // - 1: Stage 2（GShare）
  // - 2: Stage 3（PHT）

  // 广播本拍各级 fire
  predictorStages.foreach { stage =>
    stage.io.stageFire(0) := s0_fire  // 对 uBTB 有效，其他预测器忽略为恒 ready
    stage.io.stageFire(1) := s1_fire  // 对 GShare 有效
    stage.io.stageFire(2) := s2_fire  // 对 PHT 有效

    // redirect 时统一 flush
    stage.io.flush := io.fromFtq.redirect.valid
  }


  // 汇总各级 ready：只有所有挂在该 stage 的预测器都 ready 时，该 stage 才能 fire
  def stageReadyFor(stageIdx: Int): Bool = {
    val readyVec = predictorStages.map(_.io.stageReady(stageIdx))
    if (readyVec.isEmpty) {
      true.B
    } else {
      readyVec.reduce(_ && _)
    }
  }

  val s1_pred_ready = stageReadyFor(0)
  val s2_pred_ready = stageReadyFor(1)
  val s3_pred_ready = stageReadyFor(2)

  dontTouch(s1_pred_ready)
  dontTouch(s2_pred_ready)
  dontTouch(s3_pred_ready)
  
  // Ready 信号：下一级 ready 且所有对应预测器 ready，或者当前级没有有效数据或者被 flush
  // 不加入flush 是因为 假设 s2_flush , 然后s2_ready 了, 但是此时 s2_valid 在下周期是拉不高的
  s1_ready := s1_fire || !s1_valid
  s2_ready := s2_fire || !s2_valid
  // s3_ready := s3_fire || !s3_valid 


  // Fire 信号：当前级 valid 且本级 ready
  // 检查是否有预测器正在复位（如uBTB）
  val anyPredictorResetting = predictorStages.map(_.doing_reset).collect {
    case Some(reset) => reset
  }.foldLeft(false.B)(_ || _)

  s0_fire := s1_ready && !anyPredictorResetting && s1_pred_ready && !io.fromFtq.redirect.valid
  s1_fire := s1_valid && io.toFtq.ready && !io.fromFtq.redirect.valid
  s2_fire := s2_valid 
  // s3_fire := s3_valid 
  dontTouch(anyPredictorResetting)

  
  // ========== 流水线寄存器（使用 fire 信号控制更新）==========
  // Stage 0 -> Stage 1 (1周期延迟，uBTB响应)
  val s1_pc = RegEnable(s0_pc,reset_pc, s0_fire)
  val s1_mask = RegEnable(fetchMask(s0_pc),0.U.asTypeOf(s0_mask), s0_fire)
  val s1_ghr = RegEnable(ghr.io.currentGHR, s0_fire)
  val s1_ftqPtr = RegEnable(io.fromFtq.ftqPtr, s0_fire)
  
  // Stage 1 -> Stage 2 (2周期延迟，GShare响应)
  val s2_pc = RegEnable(s1_pc, reset_pc, s1_fire)
  val s2_mask = RegEnable(s1_mask, s1_fire)
  val s2_ghr = RegEnable(s1_ghr, s1_fire)
  val s2_ftqPtr = RegEnable(s1_ftqPtr, s1_fire)
  
  // Stage 2 -> Stage 3 (3周期延迟，PHT响应)
  val s3_pc = RegEnable(s2_pc, s2_fire)
  val s3_mask = RegEnable(s2_mask, s2_fire)
  val s3_ghr = RegEnable(s2_ghr, s2_fire)
  val s3_ftqPtr = RegEnable(s2_ftqPtr, s2_fire)
  
  // ========== 收集各阶段的预测结果 ==========
  val stage1Resp = predictorStages.find(_.stageNum == 1).map(_.io.resp).getOrElse(Wire(new PredictorResponse))

  // Stage2 可能挂有多个预测器：L1BTB（地址预测）+ GShare（方向预测）
  val stage2Resps = predictorStages.filter(_.stageNum == 2).map(_.io.resp)

  val stage2L1RespOpt = stage2Resps.headOption
  val stage2DirRespOpt = if (stage2Resps.length > 1) Some(stage2Resps(1)) else None

  val stage2L1Resp = stage2L1RespOpt.getOrElse(Wire(new PredictorResponse))
  val stage2DirResp = stage2DirRespOpt.getOrElse(Wire(new PredictorResponse))


  // ========== 使用Composer组合各预测器的meta ==========
  // 收集各预测器的meta
  for (i <- predictorStages.indices) {
    composer.io.predictMetas(i) := predictorStages(i).io.meta
  }

  // 获取组合后的meta
  val composedMeta = composer.io.composedMeta
  
  // ========== 合并不同预测器的结果 ==========
  // Stage1：uBTB 提供完整信息
  // Stage2：L1BTB 提供 is_br/is_jal/predicted_pc，GShare 提供 taken
  val mergedStage1Resp = Wire(Valid(new PredictorResponse))
  val mergedStage2Resp = Wire(Valid(new PredictorResponse))
  // val mergedStage3Resp = Wire(Valid(new PredictorResponse))
  
  mergedStage1Resp.bits := stage1Resp
  mergedStage1Resp.valid := s1_fire && !s1_flush
  

  mergedStage2Resp.valid := s2_fire && !s2_flush

  val preds = VecInit((0 until ssParams.bankWidth).map { i =>

    val pred = Wire(new BranchPrediction)

    val dirTaken = stage2DirResp.preds(i).taken

    val isBrFrom = stage2L1Resp.preds(i).is_br
    val isJalFrom = stage2L1Resp.preds(i).is_jal
    val pcFrom = stage2L1Resp.preds(i).predicted_pc

    pred.taken := dirTaken
    pred.is_br := isBrFrom
    pred.is_jal := isJalFrom
    pred.predicted_pc := pcFrom
    pred.stage := 2.U
    pred.valid := stage2L1Resp.preds(i).valid
    // GHR/meta 优先来自方向预测器，其次 L1BTB / Stage1
    val ghrFrom = stage2L1Resp.ghr

    pred.ghr := ghrFrom
    pred
  })


  mergedStage2Resp.bits.preds := preds
  mergedStage2Resp.bits.ghr := stage2DirResp.ghr
                             
  // meta：优先使用方向预测器（GShare）的 meta（目前为 0），其次 L1BTB，再次 Stage1
  mergedStage2Resp.bits.stage := 2.U
  mergedStage2Resp.bits.ftqPtr := DontCare
  mergedStage2Resp.bits.redirect := false.B


  val (s1_has_taken, s1_taken_idx, s1_predicted_pc) = 
    extractTakenInfo(s1_mask, mergedStage1Resp.bits.preds)

  dontTouch(s1_has_taken)
  dontTouch(s1_taken_idx)
  dontTouch(s1_predicted_pc)

  val last_s1_has_taken = RegEnable(s1_has_taken,0.U.asTypeOf(s1_has_taken), s1_fire)
  val last_s1_taken_idx = RegEnable(s1_taken_idx,0.U.asTypeOf(s1_taken_idx), s1_fire)
  val last_s1_predicted_pc = RegEnable(s1_predicted_pc,0.U.asTypeOf(s1_predicted_pc), s1_fire)

  val (s2_has_taken, s2_taken_idx, s2_predicted_pc) = 
    extractTakenInfo(s2_mask, mergedStage2Resp.bits.preds)

  s2_redirect := Mux(s2_valid && s2_has_taken =/= last_s1_has_taken, true.B,
                    Mux(s2_valid && (s2_has_taken && (s2_taken_idx =/= last_s1_taken_idx || last_s1_predicted_pc =/= s2_predicted_pc)), true.B,false.B))   

  val branchPredictionPerf = WireInit(BranchPredictionPerfEvents.zero)
  branchPredictionPerf.predictionRequests := s0_fire.asUInt
  branchPredictionPerf.s1TakenPredictions := (mergedStage1Resp.valid && s1_has_taken).asUInt
  branchPredictionPerf.s2Overrides := (s2_redirect && !s2_flush).asUInt
  io.branchPredictionPerf := branchPredictionPerf


  dontTouch(s2_has_taken)
  dontTouch(s2_taken_idx)
  dontTouch(s2_predicted_pc)
  
  
  // ========== GHR推测更新 ==========
  // 根据 S1 预测结果推测更新GHR（多槽位）
  // 注意：现在覆盖决策在 FTQ 中，这里只用 S1 的结果做推测更新
  val spec_ghr_update = Wire(Valid(new GHRUpdate))
  val br_mask = VecInit((0 until ssParams.bankWidth).map { i =>
    s1_mask(i) && mergedStage1Resp.bits.preds(i).is_br
  }).asUInt
  val taken_bits = VecInit((0 until ssParams.bankWidth).map { i =>
    mergedStage1Resp.bits.preds(i).taken && br_mask(i)
  }).asUInt
  
  spec_ghr_update.valid := s1_fire && (br_mask =/= 0.U)
  spec_ghr_update.bits.brNum := PopCount(br_mask)
  spec_ghr_update.bits.takenBits := taken_bits
  ghr.io.specUpdate := spec_ghr_update
  
  // ========== 输出到FTQ ==========
  // 从 extractTakenInfo 结果构建 SelectedBranchPrediction
  // S1 预测结果
  val s1_selectedPred = buildSelectedPrediction(
    pc = s1_pc,
    has_taken = s1_has_taken,
    taken_idx = s1_taken_idx,
    predicted_pc = s1_predicted_pc,
    preds = mergedStage1Resp.bits.preds,
    resp_ghr = mergedStage1Resp.bits.ghr,
    stage = 1.U,
    ftqPtr = s1_ftqPtr,
    redirect = false.B
  )

  // The register update takes effect after the current cycle. Bypass the
  // just-consumed S1 prediction so a simultaneous S0 request sees the next PC.
  s0_pc := Mux(startRequest, io.initPC,
    Mux(redirect_req.valid, redirect_req.bits.target,
      Mux(s1_fire, s1_selectedPred.predicted_pc, s0PcReg)))

  // S2 预测结果
  val s2_selectedPred = buildSelectedPrediction(
    pc = s2_pc,
    has_taken = s2_has_taken,
    taken_idx = s2_taken_idx,
    predicted_pc = s2_predicted_pc,
    preds = mergedStage2Resp.bits.preds,
    resp_ghr = mergedStage2Resp.bits.ghr,
    stage = 2.U,
    ftqPtr = s2_ftqPtr,
    redirect = s2_redirect
  )

  dontTouch(s1_selectedPred)
  dontTouch(s2_selectedPred)


  // S1 结果 ready 时更新并发送（使用 fire 信号）
  toFtqBundle.stage1Pred.valid := mergedStage1Resp.valid
  toFtqBundle.stage1Pred.bits := s1_selectedPred
  // 使用Composer组合的meta（包含所有预测器的meta）
  toFtqBundle.meta := composedMeta
    
  // S2 结果 ready 时更新并发送（延迟 2 周期，使用 fire 信号）
  toFtqBundle.stage2Pred.valid := false.B
  toFtqBundle.stage2Pred.bits := s2_selectedPred

  
  // 注意：s1_fire 已经包含了 io.toFtq.ready 的检查，所以这里不需要再检查
  val shouldSend = s1_fire && mergedStage1Resp.valid

  
  io.toFtq.valid := shouldSend
  io.toFtq.bits := toFtqBundle

  val ghr_restore = WireInit(0.U.asTypeOf(Valid(UInt(ssParams.bpuGHRWidth.W))))
  
  // ========== PC更新 ==========
  when (startRequest) {
    s0PcReg := io.initPC
  }.elsewhen (redirect_req.valid) {
    s0PcReg := redirect_req.bits.target
  }.elsewhen (s1_fire) {
    s0PcReg := s1_selectedPred.predicted_pc
  }

  ghr.io.restore := ghr_restore
  
  // ========== 更新逻辑（指令提交后） ==========
  val update = io.fromFtq.update
  when(update.valid && update.bits.is_commit_update) {
    // 使用Composer拆分meta
    composer.io.updateMeta := update.bits.meta

    // 为每个预测器构造更新Bundle，使用拆分后的meta
    for (i <- predictorStages.indices) {
      val predictorUpdate = Wire(Valid(new PredictorUpdate))
      predictorUpdate.bits.pc := update.bits.pc
      predictorUpdate.bits.target := update.bits.actualTarget
      predictorUpdate.bits.br_mask := update.bits.br_mask
      predictorUpdate.bits.cfi_idx := update.bits.cfi_idx
      predictorUpdate.bits.cfi_taken := update.bits.cfi_taken
      predictorUpdate.bits.cfi_mispredicted := update.bits.cfi_mispredicted
      predictorUpdate.bits.cfi_is_br := update.bits.cfi_is_br
      predictorUpdate.bits.cfi_is_jal := update.bits.cfi_is_jal
      predictorUpdate.bits.cfi_is_jalr := update.bits.cfi_is_jalr
      predictorUpdate.bits.ghr := update.bits.ghr
      predictorUpdate.bits.is_commit_update := true.B
      // 使用Composer拆分后的meta（每个预测器只收到自己的meta）
      predictorUpdate.bits.meta := composer.io.splitMetas(i)

      if (predictorStages(i).stageNum == 1) {
        predictorUpdate.valid := update.valid && update.bits.is_commit_update
      } else {
        predictorUpdate.valid := false.B
      }
      predictorStages(i).io.update := predictorUpdate
    }
    
    // 更新GHR（非推测更新）
    val ghr_update = Wire(Valid(new GHRUpdate))
    ghr_update.valid := true.B
    ghr_update.bits.brNum := PopCount(update.bits.br_mask)
    ghr_update.bits.takenBits := update.bits.br_mask & Fill(ssParams.bankWidth, update.bits.cfi_taken)
    ghr.io.commitUpdate := ghr_update
  }.otherwise {
    // 不更新时，所有预测器的update都无效
    predictorStages.foreach { stage =>
      stage.io.update.valid := false.B
      stage.io.update.bits := DontCare
    }
    ghr.io.commitUpdate.valid := false.B
    ghr.io.commitUpdate.bits := DontCare
  }

}
