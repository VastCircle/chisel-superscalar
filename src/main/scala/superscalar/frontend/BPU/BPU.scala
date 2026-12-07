package superscalar.frontend.BPU

import chisel3._
import chisel3.util._
import superscalar._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.frontend.{FtqToBpuIO, BPUtoFTQBundle, BPUtoFTQIO, FtqPtr}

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
    val toFtq = new BPUtoFTQIO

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

  // The physical mask only removes parcels before the starting PC.
  def fetchMask(addr: UInt) = {
    val idx = addr(
      log2Ceil(ssParams.bankWidth) + log2Ceil(ssParams.coreInstBytes) - 1,
      log2Ceil(ssParams.coreInstBytes)
    )
    (((1 << ssParams.fetchWidth) - 1).U << idx)(ssParams.fetchWidth - 1, 0)
  }

  // Keep the final parcel on IFU's last-half path until an FTQ-generation-
  // qualified prediction checker can prove its instruction boundary.
  def predictionMask(physicalMask: UInt): UInt = {
    val finalSlot = ssParams.bankWidth - 1
    physicalMask & ~(1.U(ssParams.fetchWidth.W) << finalSlot)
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
      // A CFI at the final parcel may be a 32-bit RVI whose upper half is in
      // the next fetch block. Keep it on IFU's last-half path until a
      // generation-qualified FTQ prediction checker can prove its boundary.
      val parcelCanRedirect = if (i == ssParams.bankWidth - 1) false.B else fetchMask(i)
      parcelCanRedirect && preds(i).valid && preds(i).taken &&
      (preds(i).is_jal || (preds(i).is_br && preds(i).taken))
    }
    val has_taken = takens.reduce(_ || _)
    val taken_idx = PriorityEncoder(VecInit(takens))
    val predicted_pc = PriorityMux(takens.zip(preds.map(_.predicted_pc)))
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
    }.otherwise {
      selectedPred.is_br := false.B
      selectedPred.is_jal := false.B
    }
    selectedPred.ghr := resp_ghr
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

  // Keep Composer's split metadata deterministic while no commit update is
  // present. The predictor write enables are valid-gated, but leaving this
  // input as DontCare still creates avoidable X activity in simulation.
  composer.io.updateMeta := Mux(
    io.fromFtq.update.valid && (io.fromFtq.update.bits.is_commit_update ||
      io.fromFtq.update.bits.invalidateUBTB || io.fromFtq.update.bits.invalidateL1BTB),
    io.fromFtq.update.bits.stage1Meta | io.fromFtq.update.bits.stage2Meta,
    0.U(ssParams.bpuMaxMetaLength.W)
  )
  
  // ========== GHR管理 ==========
  val ghr = Module(new GHR)
  ghr.io.commitUpdate := io.fromFtq.commitHistory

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
  
  // A stage2 override is consumed by FTQ in the current cycle. The S1
  // response is younger than the S2 response, so it must be killed in this
  // same cycle; the delayed flush clears any state that is still behind S2.
  val internalFlush = RegNext(s2_redirect, init = false.B)
  s3_flush := io.fromFtq.redirect.valid || internalFlush
  s2_flush := io.fromFtq.redirect.valid || internalFlush
  s1_flush := io.fromFtq.redirect.valid || internalFlush || s2_redirect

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
  // 新请求使用推测历史，而不是提交态 GHR。GHR 模块会对本拍 S1 更新做旁路。
  val s0_ghr = ghr.io.predictionGHR
  val s0_mask = fetchMask(s0_pc)
  predictorStages.foreach { stage =>
    val req = Wire(Valid(new PredictorRequest))
    req.valid := s0_valid
    req.bits.pc := s0_pc
    req.bits.ghr := s0_ghr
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
    stage.io.flush := io.fromFtq.redirect.valid || internalFlush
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
  val anyPredictorResetting = predictorStages.map(_.doing_reset).reduce(_ || _)

  // SRAM-backed Stage 2 predictors share a read/write port. GShare's commit
  // update is aligned with L1BTB's existing one-cycle write pipeline. A lookup
  // accepted with the update captures its read response first; defer only new
  // requests in the common write cycle. Otherwise a missing SRAM read is
  // indistinguishable from a completed BTB miss and S2 may override a taken S1
  // path with fall-through.
  val committedPredictorUpdate = io.fromFtq.update.valid &&
    io.fromFtq.update.bits.is_commit_update
  val updateNeedsSramPort = committedPredictorUpdate &&
    (ssParams.bpuUseL1BTB.B || (ssParams.bpuUseGShare.B && io.fromFtq.update.bits.cfi_is_br))
  val delayedBtbWrite = RegNext(updateNeedsSramPort, init = false.B)
  val stage2TrainingPortBusy = if (ssParams.storageType.isSram &&
    (ssParams.bpuUseGShare || ssParams.bpuUseL1BTB)) delayedBtbWrite else false.B

  // These are the actual transfer offers to FTQ. Keep the internally visible
  // stage fire tied to the same offer so flush and backpressure cannot drift.
  val s1OutValid = s1_valid && s2_ready &&
    !io.fromFtq.redirect.valid && !s1_flush
  val s2OutValid = s2_valid && !io.fromFtq.redirect.valid && !s2_flush

  val s0CanFire = s1_ready && !anyPredictorResetting &&
    !io.fromFtq.redirect.valid && !internalFlush && !s2_redirect
  // Match XiangShan's component-ready arbitration: predictor SRAM writes
  // lower s1_ready, and this shared fire holds the PC/history request token.
  s0_fire := s0CanFire && s1_pred_ready
  when (stage2TrainingPortBusy && s0CanFire) {
    assert(!s1_pred_ready, "Stage-2 SRAM write must block a new BPU lookup")
  }
  superscalar.perf.PerformanceAnalysis.observe("bpu_control", Seq(
    "prediction_port_stall_cycles" -> (s0CanFire && stage2TrainingPortBusy).asUInt,
    "s0_fire" -> s0_fire.asUInt,
    "s1_fire" -> s1_fire.asUInt,
    "s2_fire" -> s2_fire.asUInt,
    "s0_blocked" -> (s0CanFire && !s1_pred_ready).asUInt,
    "s1_blocked" -> (s1_valid && !s1_fire && !s1_flush).asUInt,
    "s2_blocked" -> (s2_valid && !s2_fire && !s2_flush).asUInt,
    "redirect_flush" -> (io.fromFtq.redirect.valid || internalFlush).asUInt,
    "predictor_reset" -> anyPredictorResetting.asUInt
  ))
  s1_fire := s1OutValid && io.toFtq.s1.ready
  s2_fire := s2OutValid && io.toFtq.s2.ready
  // s3_fire := s3_valid 
  dontTouch(anyPredictorResetting)

  
  // ========== 流水线寄存器（使用 fire 信号控制更新）==========
  // Stage 0 -> Stage 1 (1周期延迟，uBTB响应)
  val s1_pc = RegEnable(s0_pc,reset_pc, s0_fire)
  val s1_mask = RegEnable(fetchMask(s0_pc),0.U.asTypeOf(s0_mask), s0_fire)
  val s1_ghr = RegEnable(s0_ghr, s0_fire)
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
  // Disabled predictor slots must still present a legal, deterministic
  // response. A bare Wire(new PredictorResponse) leaves every field
  // uninitialized and can reintroduce X values into the merge logic.
  val stage1Resp = predictorStages.find(_.stageNum == 1).map(_.io.resp).getOrElse(
    WireInit(0.U.asTypeOf(new PredictorResponse))
  )

  // Stage2 可能挂有多个预测器：L1BTB（地址预测）+ GShare（方向预测）
  val stage2Resps = predictorStages.filter(_.stageNum == 2).map(_.io.resp)

  val stage2L1RespOpt = stage2Resps.headOption
  val stage2DirRespOpt = if (stage2Resps.length > 1) Some(stage2Resps(1)) else None

  val stage2L1Resp = stage2L1RespOpt.getOrElse(
    WireInit(0.U.asTypeOf(new PredictorResponse))
  )
  val stage2DirResp = stage2DirRespOpt.getOrElse(
    WireInit(0.U.asTypeOf(new PredictorResponse))
  )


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
  mergedStage1Resp.bits.ghr := s1_ghr
  mergedStage1Resp.valid := s1_valid && !s1_flush
  

  mergedStage2Resp.valid := s2_valid && !s2_flush

  val preds = VecInit((0 until ssParams.bankWidth).map { i =>

    val pred = Wire(new BranchPrediction)

    val dirTaken = stage2DirResp.preds(i).valid && stage2DirResp.preds(i).taken

    val l1Valid = stage2L1Resp.preds(i).valid
    val isBrFrom = l1Valid && stage2L1Resp.preds(i).is_br
    val isJalFrom = l1Valid && stage2L1Resp.preds(i).is_jal
    val pcFrom = Mux(l1Valid, stage2L1Resp.preds(i).predicted_pc, 0.U)

    pred.taken := isJalFrom || (isBrFrom && dirTaken)
    pred.is_br := isBrFrom
    pred.is_jal := isJalFrom
    // Length metadata is meaningful even for a non-CFI slot.  It is carried
    // separately from `valid`, which denotes a BTB control-flow hit.
    pred.isRVC := stage2L1Resp.preds(i).isRVC
    pred.rvcKnown := stage2L1Resp.preds(i).rvcKnown
    pred.predicted_pc := pcFrom
    pred.stage := 2.U
    pred.valid := l1Valid
    // GHR/meta 优先来自方向预测器，其次 L1BTB / Stage1
    val ghrFrom = Mux(stage2DirResp.preds(i).valid, stage2DirResp.ghr, 0.U)

    pred.ghr := ghrFrom
    pred
  })


  mergedStage2Resp.bits := 0.U.asTypeOf(new PredictorResponse)
  mergedStage2Resp.bits.preds := preds
  mergedStage2Resp.bits.ghr := s2_ghr
                             
  // meta：优先使用方向预测器（GShare）的 meta（目前为 0），其次 L1BTB，再次 Stage1
  mergedStage2Resp.bits.stage := 2.U
  mergedStage2Resp.bits.ftqPtr := 0.U.asTypeOf(new FtqPtr)
  mergedStage2Resp.bits.redirect := false.B

  val s1_prediction_mask = predictionMask(s1_mask)
  val s2_prediction_mask = predictionMask(s2_mask)


  val (s1_has_taken, s1_taken_idx, s1_predicted_pc) = 
    extractTakenInfo(s1_prediction_mask, mergedStage1Resp.bits.preds)

  dontTouch(s1_has_taken)
  dontTouch(s1_taken_idx)
  dontTouch(s1_predicted_pc)

  val last_s1_has_taken = RegEnable(s1_has_taken,0.U.asTypeOf(s1_has_taken), s1_fire)
  val last_s1_taken_idx = RegEnable(s1_taken_idx,0.U.asTypeOf(s1_taken_idx), s1_fire)
  val last_s1_predicted_pc = RegEnable(s1_predicted_pc,0.U.asTypeOf(s1_predicted_pc), s1_fire)

  val (s2_has_taken, s2_taken_idx, s2_predicted_pc) = 
    extractTakenInfo(s2_prediction_mask, mergedStage2Resp.bits.preds)

  // S2 is a completed response for the same fetch block whenever s2_fire is
  // asserted. A predictor miss is still a meaningful result: it means the
  // fall-through path, not "no result". Compare that result with S1 so an
  // S1-taken path can be killed before it reaches the backend. Do not gate
  // this comparison on per-slot `pred.valid`, since that bit represents a
  // BTB hit and is false for a completed miss.
  val s2PathChanged =
    (s2_has_taken =/= last_s1_has_taken) ||
      (s2_has_taken &&
        (s2_taken_idx =/= last_s1_taken_idx ||
         last_s1_predicted_pc =/= s2_predicted_pc))
  val s2OverrideCandidate = s2_fire && s2PathChanged

  superscalar.perf.PerformanceAnalysis.observe("bpu_resolution", Seq(
    "s2_override" -> s2OverrideCandidate.asUInt,
    "s2_path_changed" -> s2PathChanged.asUInt
  ))

  // S2 overrides the S1 decision for the same fetch block. FTQ consumes
  // this as an in-place prediction update and decides whether IFU replay is
  // required based on the current IFU pointer.
  s2_redirect := s2OverrideCandidate

  val branchPredictionPerf = WireInit(BranchPredictionPerfEvents.zero)
  branchPredictionPerf.predictionRequests := s0_fire.asUInt
  branchPredictionPerf.s1TakenPredictions := (mergedStage1Resp.valid && s1_has_taken).asUInt
  branchPredictionPerf.s2Overrides := (s2OverrideCandidate && !s2_flush).asUInt
  io.branchPredictionPerf := branchPredictionPerf


  dontTouch(s2_has_taken)
  dontTouch(s2PathChanged)
  dontTouch(s2_taken_idx)
  dontTouch(s2_predicted_pc)
  
  
  // ========== GHR推测更新 ==========
  // 只把当前 fetch block 中、第一条预测 taken CFI 之前的条件分支写入历史。
  // 这样既保留前面的 not-taken 分支，也不会把 taken 分支之后的指令带入历史。
  def historyBranchMask(fetchMask: UInt, preds: Vec[BranchPrediction]): UInt = {
    var stopped = false.B
    val mask = (0 until ssParams.bankWidth).map { i =>
      val isConditional = fetchMask(i) && preds(i).valid && preds(i).is_br
      val include = isConditional && !stopped
      val takenCfi = fetchMask(i) && preds(i).valid && preds(i).taken &&
        (preds(i).is_br || preds(i).is_jal)
      stopped = stopped || takenCfi
      include
    }
    VecInit(mask).asUInt
  }

  def historyAfterPrediction(
    base: UInt,
    branchMask: UInt,
    takenBits: UInt
  ): UInt = {
    var next = base
    for (i <- 0 until ssParams.bankWidth) {
      val shifted = Cat(next(ssParams.bpuGHRWidth - 2, 0), takenBits(i))
      next = Mux(branchMask(i), shifted, next)
    }
    next
  }

  val s1_history_mask = historyBranchMask(s1_prediction_mask, mergedStage1Resp.bits.preds)
  val s1_taken_bits = VecInit((0 until ssParams.bankWidth).map { i =>
    mergedStage1Resp.bits.preds(i).taken && s1_history_mask(i)
  }).asUInt

  val spec_ghr_update = Wire(Valid(new GHRUpdate))
  spec_ghr_update.valid := s1_fire && (s1_history_mask =/= 0.U)
  spec_ghr_update.bits.brNum := PopCount(s1_history_mask)
  spec_ghr_update.bits.branchMask := s1_history_mask
  spec_ghr_update.bits.takenBits := s1_taken_bits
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

  def composeMetaForStage(stageNum: Int): UInt = {
    var result = 0.U(ssParams.bpuMaxMetaLength.W)
    var offset = 0
    predictorStages.foreach { stage =>
      val size = stage.predictor.metaSize
      if (size > 0) {
        val selected = if (stage.stageNum == stageNum) {
          stage.io.meta(size - 1, 0)
        } else {
          0.U(size.W)
        }
        result = result | (selected << offset)
        offset += size
      }
    }
    result
  }

  val stage1MetaNow = composeMetaForStage(1)
  val stage2MetaNow = composeMetaForStage(2)

  // Keep the S1 snapshot for the same request while it advances to S2.
  // The current-stage meta is used for the response being emitted now;
  // these registers are only used by the following stage.
  val stage2Stage1Pred = RegEnable(
    s1_selectedPred,
    0.U.asTypeOf(new SelectedBranchPrediction),
    s1_fire
  )
  val stage2Stage1Meta = RegEnable(
    stage1MetaNow,
    0.U(ssParams.bpuMaxMetaLength.W),
    s1_fire
  )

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

  if (p(superscalar.perf.PerformanceAnalysisEnabledKey)) {
    val observation = Wire(Valid(new superscalar.perf.BpuPerformancePrediction))
    observation.valid := s2_fire
    observation.bits.ftqPtr := s2_ftqPtr
    observation.bits.pc := s2_pc
    observation.bits.rawValid := VecInit(stage2DirResp.preds.map(_.valid)).asUInt
    observation.bits.rawTaken := VecInit(stage2DirResp.preds.map(_.taken)).asUInt
    observation.bits.btbHits := VecInit(stage2L1Resp.preds.map(_.valid)).asUInt
    observation.bits.btbBranches := VecInit(stage2L1Resp.preds.map(_.is_br)).asUInt
    observation.bits.fetchMask := s2_prediction_mask(ssParams.bankWidth - 1, 0)
    observation.bits.selectedTaken := s2_selectedPred.taken
    observation.bits.selectedIndex := s2_selectedPred.cfi_idx.bits
    chisel3.util.experimental.BoringUtils.addSource(
      observation, superscalar.perf.BpuCommitPerformanceMonitor.predictionName,
      disableDedup = true
    )
  }

  // The S1 prediction is the next-PC decision for a simultaneous S0 request.
  // Keep this bypass until PC and speculative-history state are retimed as one
  // XiangShan-style NPC snapshot; otherwise S0 re-issues the previous block
  // while s0PcReg is still waiting for the clock edge below.
  s0_pc := Mux(startRequest, io.initPC,
    Mux(redirect_req.valid, redirect_req.bits.target,
      Mux(s2_redirect, s2_selectedPred.predicted_pc,
        Mux(s1_fire, s1_selectedPred.predicted_pc, s0PcReg))))

  dontTouch(s1_selectedPred)
  dontTouch(s2_selectedPred)


  // Each bundle carries a stable snapshot while its own Decoupled channel is
  // stalled. S1 allocates a new entry; S2 updates the older tagged entry.
  toFtqBundle.stage1Pred.valid := s1_valid && !s1_flush
  toFtqBundle.stage1Pred.bits := s1_selectedPred
  toFtqBundle.stage1Meta := stage1MetaNow
  toFtqBundle.stage2Meta := stage2MetaNow
  toFtqBundle.stage2RawValid := VecInit(stage2DirResp.preds.map(_.valid)).asUInt
  toFtqBundle.stage2RawTaken := VecInit(stage2DirResp.preds.map(_.taken)).asUInt
  toFtqBundle.stage2Stage1Pred.valid := s2_valid && !s2_flush
  toFtqBundle.stage2Stage1Pred.bits := stage2Stage1Pred
  toFtqBundle.stage2Stage1Meta := stage2Stage1Meta
  toFtqBundle.meta := Mux(
    mergedStage2Resp.valid,
    stage2Stage1Meta | stage2MetaNow,
    stage1MetaNow
  )
    
  toFtqBundle.stage2Pred.valid := s2_valid && !s2_flush
  toFtqBundle.stage2Pred.bits := s2_selectedPred

  // An S1 transfer must also have room to advance into S2. An S2 update
  // consumes no FTQ capacity and therefore has its own ready path.
  io.toFtq.s1.valid := s1OutValid
  io.toFtq.s1.bits := toFtqBundle
  io.toFtq.s2.valid := s2OutValid
  io.toFtq.s2.bits := toFtqBundle

  val s2_history_mask = historyBranchMask(s2_prediction_mask, mergedStage2Resp.bits.preds)
  val s2_taken_bits = VecInit((0 until ssParams.bankWidth).map { i =>
    mergedStage2Resp.bits.preds(i).taken && s2_history_mask(i)
  }).asUInt
  val s2_history_after_prediction = historyAfterPrediction(
    s2_ghr,
    s2_history_mask,
    s2_taken_bits
  )

  val redirect_history_mask = Mux(
    redirect_req.bits.cfi_type === CFI_BR,
    UIntToOH(redirect_req.bits.cfi_idx, ssParams.bankWidth),
    0.U(ssParams.bankWidth.W)
  )
  val redirect_taken_bits = redirect_history_mask & Fill(ssParams.bankWidth, redirect_req.bits.taken)
  val redirect_history = historyAfterPrediction(
    ghr.io.currentGHR,
    redirect_history_mask,
    redirect_taken_bits
  )

  // 启动时清空历史；后端 redirect 时从提交态历史恢复，并纳入实际条件分支结果。
  // S2 override 则使用该 fetch block 的 prediction-time history 重放最终预测。
  val ghr_restore = WireInit(0.U.asTypeOf(Valid(UInt(ssParams.bpuGHRWidth.W))))
  // An S2 path override may be caused by a completed predictor miss.  It is
  // still an authoritative result for this fetch block and must restore the
  // speculative history, so do not gate restoration on BTB hit metadata.
  ghr_restore.valid := startRequest || redirect_req.valid || s2_redirect
  ghr_restore.bits := Mux(
    startRequest,
    0.U,
    Mux(redirect_req.valid,
      Mux(io.fromFtq.redirectHistory.valid, io.fromFtq.redirectHistory.bits, redirect_history),
      s2_history_after_prediction)
  )
  
  // ========== PC更新 ==========
  when (startRequest) {
    s0PcReg := io.initPC
  }.elsewhen (redirect_req.valid) {
    s0PcReg := redirect_req.bits.target
  }.elsewhen (s2_redirect) {
    s0PcReg := s2_selectedPred.predicted_pc
  }.elsewhen (s1_fire) {
    s0PcReg := s1_selectedPred.predicted_pc
  }

  ghr.io.restore := ghr_restore
  
  // ========== 更新逻辑（指令提交后） ==========
  val update = io.fromFtq.update
  val predictorUpdateValid = update.valid && (update.bits.is_commit_update ||
    update.bits.invalidateUBTB || update.bits.invalidateL1BTB)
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
    predictorUpdate.bits.rvcMask := update.bits.rvcMask
    predictorUpdate.bits.rvcKnownMask := update.bits.rvcKnownMask
    predictorUpdate.bits.ghr := update.bits.ghr
    predictorUpdate.bits.is_commit_update := update.bits.is_commit_update
    predictorUpdate.bits.invalidateUBTB := update.bits.invalidateUBTB
    predictorUpdate.bits.invalidateL1BTB := update.bits.invalidateL1BTB
    // Split the generation-owned snapshot back into each predictor's field.
    predictorUpdate.bits.meta := composer.io.splitMetas(i)
    predictorUpdate.valid := predictorUpdateValid
    predictorStages(i).io.update := predictorUpdate
  }

}
