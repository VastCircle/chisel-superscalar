package superscalar.frontend.BPU

import chisel3._
import chisel3.util._
import superscalar._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.frontend.{FtqToBpuIO, BpuToFtqBundle, BpuToFtqIO, FtqPtr}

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
    val from_ftq = Flipped(new FtqToBpuIO)
    val to_ftq = new BpuToFtqIO

    // 初始 PC
    val init_pc = Input(UInt(ssParams.vaddrBitsExtended.W))
    val start = Input(Bool())
    val branch_prediction_perf = Output(new BranchPredictionPerfEvents)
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
  def predictionMask(physical_mask: UInt): UInt = {
    val finalSlot = ssParams.bankWidth - 1
    physical_mask & ~(1.U(ssParams.fetchWidth.W) << finalSlot)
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
    fetch_mask: UInt,
    preds: Vec[BranchPrediction]
  ): (Bool, UInt, UInt) = {
    val takens = (0 until ssParams.bankWidth).map { i =>
      // A CFI at the final parcel may be a 32-bit RVI whose upper half is in
      // the next fetch block. Keep it on IFU's last-half path until a
      // generation-qualified FTQ prediction checker can prove its boundary.
      val parcel_can_redirect = if (i == ssParams.bankWidth - 1) false.B else fetch_mask(i)
      parcel_can_redirect && preds(i).valid && preds(i).taken &&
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
    ftq_ptr: FtqPtr,
    redirect: Bool
  ): SelectedBranchPrediction = {
    val selected_pred = Wire(new SelectedBranchPrediction)
    selected_pred.pc := pc
    selected_pred.taken := has_taken
    selected_pred.predicted_pc := Mux(has_taken, predicted_pc, nextFetch(pc))
    selected_pred.cfi_idx.valid := has_taken
    selected_pred.cfi_idx.bits := taken_idx
    // 从被选中的槽位提取其他信息
    when(has_taken) {
      selected_pred.is_br := preds(taken_idx).is_br
      selected_pred.is_jal := preds(taken_idx).is_jal
    }.otherwise {
      selected_pred.is_br := false.B
      selected_pred.is_jal := false.B
    }
    selected_pred.ghr := resp_ghr
    selected_pred.stage := stage
    selected_pred.ftq_ptr := ftq_ptr
    selected_pred.redirect := redirect
    selected_pred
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
  composer.io.update_meta := Mux(
    io.from_ftq.update.valid && (io.from_ftq.update.bits.is_commit_update ||
      io.from_ftq.update.bits.invalidate_ubtb || io.from_ftq.update.bits.invalidate_l1_btb),
    io.from_ftq.update.bits.stage1_meta | io.from_ftq.update.bits.stage2_meta,
    0.U(ssParams.bpuMaxMetaLength.W)
  )

  // ========== GHR管理 ==========
  val ghr = Module(new GHR)
  ghr.io.commit_update := io.from_ftq.commit_history

  val reset_pc = io.init_pc

  // ========== PC管理 ==========
  val s0_pc_reg = RegInit(0.U(ssParams.vaddrBitsExtended.W))
  val start_initialized = RegInit(false.B)
  val start_request = io.start && !start_initialized

  val s0_fire,s1_fire,s2_fire,s3_fire = WireInit(false.B)
  val s0_pc = Wire(UInt(ssParams.vaddrBitsExtended.W))

  when (!io.start) {
    start_initialized := false.B
  }.elsewhen(start_request && s0_fire) {
    start_initialized := true.B
  }

  // ========== 维护发送给 FTQ 的 bundle（包含所有 stage 的结果）==========
  val to_ftq_bundle = WireInit(0.U.asTypeOf(new BpuToFtqBundle()))

  // 调试信号
  dontTouch(to_ftq_bundle)

  val redirect_req = io.from_ftq.redirect
  val s1_ready,s2_ready,s3_ready = WireInit(false.B)
  val s1_flush,s2_flush,s3_flush = WireInit(false.B)

  // Stage valid 寄存器
  val s1_valid,s2_valid,s3_valid = WireInit(false.B)

  val s2_redirect = WireInit(false.B)

  // A stage2 override is consumed by FTQ in the current cycle. The S1
  // response is younger than the S2 response, so it must be killed in this
  // same cycle; the delayed flush clears any state that is still behind S2.
  val internal_flush = RegNext(s2_redirect, init = false.B)
  s3_flush := io.from_ftq.redirect.valid || internal_flush
  s2_flush := io.from_ftq.redirect.valid || internal_flush
  s1_flush := io.from_ftq.redirect.valid || internal_flush || s2_redirect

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
  val s0_ghr = ghr.io.prediction_ghr
  val s0_mask = fetchMask(s0_pc)
  predictorStages.foreach { stage =>
    val req = Wire(Valid(new PredictorRequest))
    req.valid := s0_valid
    req.bits.pc := s0_pc
    req.bits.ghr := s0_ghr
    req.bits.fetch_mask := s0_mask  // 传递fetchMask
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
    stage.io.stage_fire(0) := s0_fire  // 对 uBTB 有效，其他预测器忽略为恒 ready
    stage.io.stage_fire(1) := s1_fire  // 对 GShare 有效
    stage.io.stage_fire(2) := s2_fire  // 对 PHT 有效

    // redirect 时统一 flush
    stage.io.flush := io.from_ftq.redirect.valid || internal_flush
  }


  // 汇总各级 ready：只有所有挂在该 stage 的预测器都 ready 时，该 stage 才能 fire
  def stageReadyFor(stageIdx: Int): Bool = {
    val ready_vec = predictorStages.map(_.io.stage_ready(stageIdx))
    if (ready_vec.isEmpty) {
      true.B
    } else {
      ready_vec.reduce(_ && _)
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
  val any_predictor_resetting = predictorStages.map(_.doing_reset).reduce(_ || _)

  // SRAM-backed Stage 2 predictors share a read/write port. GShare's commit
  // update is aligned with L1BTB's existing one-cycle write pipeline. A lookup
  // accepted with the update captures its read response first; defer only new
  // requests in the common write cycle. Otherwise a missing SRAM read is
  // indistinguishable from a completed BTB miss and S2 may override a taken S1
  // path with fall-through.
  val committed_predictor_update = io.from_ftq.update.valid &&
    io.from_ftq.update.bits.is_commit_update
  val update_needs_sram_port = committed_predictor_update &&
    (ssParams.bpuUseL1BTB.B || (ssParams.bpuUseGShare.B && io.from_ftq.update.bits.cfi_is_br))
  val delayed_btb_write = RegNext(update_needs_sram_port, init = false.B)
  val stage2_training_port_busy = if (ssParams.storageType.isSram &&
    (ssParams.bpuUseGShare || ssParams.bpuUseL1BTB)) delayed_btb_write else false.B

  // These are the actual transfer offers to FTQ. Keep the internally visible
  // stage fire tied to the same offer so flush and backpressure cannot drift.
  val s1_out_valid = s1_valid && s2_ready &&
    !io.from_ftq.redirect.valid && !s1_flush
  val s2_out_valid = s2_valid && !io.from_ftq.redirect.valid && !s2_flush

  val s0_can_fire = s1_ready && !any_predictor_resetting &&
    !io.from_ftq.redirect.valid && !internal_flush && !s2_redirect
  // Match XiangShan's component-ready arbitration: predictor SRAM writes
  // lower s1_ready, and this shared fire holds the PC/history request token.
  s0_fire := s0_can_fire && s1_pred_ready
  when (stage2_training_port_busy && s0_can_fire) {
    assert(!s1_pred_ready, "Stage-2 SRAM write must block a new BPU lookup")
  }
  superscalar.perf.PerformanceAnalysis.observe("bpu_control", Seq(
    "prediction_port_stall_cycles" -> (s0_can_fire && stage2_training_port_busy).asUInt,
    "s0_fire" -> s0_fire.asUInt,
    "s1_fire" -> s1_fire.asUInt,
    "s2_fire" -> s2_fire.asUInt,
    "s0_blocked" -> (s0_can_fire && !s1_pred_ready).asUInt,
    "s1_blocked" -> (s1_valid && !s1_fire && !s1_flush).asUInt,
    "s2_blocked" -> (s2_valid && !s2_fire && !s2_flush).asUInt,
    "redirect_flush" -> (io.from_ftq.redirect.valid || internal_flush).asUInt,
    "predictor_reset" -> any_predictor_resetting.asUInt
  ))
  s1_fire := s1_out_valid && io.to_ftq.s1.ready
  s2_fire := s2_out_valid && io.to_ftq.s2.ready
  // s3_fire := s3_valid
  dontTouch(any_predictor_resetting)


  // ========== 流水线寄存器（使用 fire 信号控制更新）==========
  // Stage 0 -> Stage 1 (1周期延迟，uBTB响应)
  val s1_pc = RegEnable(s0_pc,reset_pc, s0_fire)
  val s1_mask = RegEnable(fetchMask(s0_pc),0.U.asTypeOf(s0_mask), s0_fire)
  val s1_ghr = RegEnable(s0_ghr, s0_fire)
  val s1_ftq_ptr = RegEnable(io.from_ftq.ftq_ptr, s0_fire)

  // Stage 1 -> Stage 2 (2周期延迟，GShare响应)
  val s2_pc = RegEnable(s1_pc, reset_pc, s1_fire)
  val s2_mask = RegEnable(s1_mask, s1_fire)
  val s2_ghr = RegEnable(s1_ghr, s1_fire)
  val s2_ftq_ptr = RegEnable(s1_ftq_ptr, s1_fire)

  // Stage 2 -> Stage 3 (3周期延迟，PHT响应)
  val s3_pc = RegEnable(s2_pc, s2_fire)
  val s3_mask = RegEnable(s2_mask, s2_fire)
  val s3_ghr = RegEnable(s2_ghr, s2_fire)
  val s3_ftq_ptr = RegEnable(s2_ftq_ptr, s2_fire)

  // ========== 收集各阶段的预测结果 ==========
  // Disabled predictor slots must still present a legal, deterministic
  // response. A bare Wire(new PredictorResponse) leaves every field
  // uninitialized and can reintroduce X values into the merge logic.
  val stage1_resp = predictorStages.find(_.stageNum == 1).map(_.io.resp).getOrElse(
    WireInit(0.U.asTypeOf(new PredictorResponse))
  )

  // Stage2 可能挂有多个预测器：L1BTB（地址预测）+ GShare（方向预测）
  val stage2_resps = predictorStages.filter(_.stageNum == 2).map(_.io.resp)

  val stage2_l1_resp_opt = stage2_resps.headOption
  val stage2_dir_resp_opt = if (stage2_resps.length > 1) Some(stage2_resps(1)) else None

  val stage2_l1_resp = stage2_l1_resp_opt.getOrElse(
    WireInit(0.U.asTypeOf(new PredictorResponse))
  )
  val stage2_dir_resp = stage2_dir_resp_opt.getOrElse(
    WireInit(0.U.asTypeOf(new PredictorResponse))
  )


  // ========== 使用Composer组合各预测器的meta ==========
  // 收集各预测器的meta
  for (i <- predictorStages.indices) {
    composer.io.predict_metas(i) := predictorStages(i).io.meta
  }

  // 获取组合后的meta
  val composed_meta = composer.io.composed_meta

  // ========== 合并不同预测器的结果 ==========
  // Stage1：uBTB 提供完整信息
  // Stage2：L1BTB 提供 is_br/is_jal/predicted_pc，GShare 提供 taken
  val merged_stage1_resp = Wire(Valid(new PredictorResponse))
  val merged_stage2_resp = Wire(Valid(new PredictorResponse))
  // val mergedStage3Resp = Wire(Valid(new PredictorResponse))

  merged_stage1_resp.bits := stage1_resp
  merged_stage1_resp.bits.ghr := s1_ghr
  merged_stage1_resp.valid := s1_valid && !s1_flush


  merged_stage2_resp.valid := s2_valid && !s2_flush

  val preds = VecInit((0 until ssParams.bankWidth).map { i =>

    val pred = Wire(new BranchPrediction)

    val dir_taken = stage2_dir_resp.preds(i).valid && stage2_dir_resp.preds(i).taken

    val l1_valid = stage2_l1_resp.preds(i).valid
    val is_br_from = l1_valid && stage2_l1_resp.preds(i).is_br
    val is_jal_from = l1_valid && stage2_l1_resp.preds(i).is_jal
    val pc_from = Mux(l1_valid, stage2_l1_resp.preds(i).predicted_pc, 0.U)

    pred.taken := is_jal_from || (is_br_from && dir_taken)
    pred.is_br := is_br_from
    pred.is_jal := is_jal_from
    // Length metadata is meaningful even for a non-CFI slot.  It is carried
    // separately from `valid`, which denotes a BTB control-flow hit.
    pred.is_rvc := stage2_l1_resp.preds(i).is_rvc
    pred.rvc_known := stage2_l1_resp.preds(i).rvc_known
    pred.predicted_pc := pc_from
    pred.stage := 2.U
    pred.valid := l1_valid
    // GHR/meta 优先来自方向预测器，其次 L1BTB / Stage1
    val ghr_from = Mux(stage2_dir_resp.preds(i).valid, stage2_dir_resp.ghr, 0.U)

    pred.ghr := ghr_from
    pred
  })


  merged_stage2_resp.bits := 0.U.asTypeOf(new PredictorResponse)
  merged_stage2_resp.bits.preds := preds
  merged_stage2_resp.bits.ghr := s2_ghr

  // meta：优先使用方向预测器（GShare）的 meta（目前为 0），其次 L1BTB，再次 Stage1
  merged_stage2_resp.bits.stage := 2.U
  merged_stage2_resp.bits.ftq_ptr := 0.U.asTypeOf(new FtqPtr)
  merged_stage2_resp.bits.redirect := false.B

  val s1_prediction_mask = predictionMask(s1_mask)
  val s2_prediction_mask = predictionMask(s2_mask)


  val (s1_has_taken, s1_taken_idx, s1_predicted_pc) =
    extractTakenInfo(s1_prediction_mask, merged_stage1_resp.bits.preds)

  dontTouch(s1_has_taken)
  dontTouch(s1_taken_idx)
  dontTouch(s1_predicted_pc)

  val last_s1_has_taken = RegEnable(s1_has_taken,0.U.asTypeOf(s1_has_taken), s1_fire)
  val last_s1_taken_idx = RegEnable(s1_taken_idx,0.U.asTypeOf(s1_taken_idx), s1_fire)
  val last_s1_predicted_pc = RegEnable(s1_predicted_pc,0.U.asTypeOf(s1_predicted_pc), s1_fire)

  val (s2_has_taken, s2_taken_idx, s2_predicted_pc) =
    extractTakenInfo(s2_prediction_mask, merged_stage2_resp.bits.preds)

  // S2 is a completed response for the same fetch block whenever s2_fire is
  // asserted. A predictor miss is still a meaningful result: it means the
  // fall-through path, not "no result". Compare that result with S1 so an
  // S1-taken path can be killed before it reaches the backend. Do not gate
  // this comparison on per-slot `pred.valid`, since that bit represents a
  // BTB hit and is false for a completed miss.
  val s2_path_changed =
    (s2_has_taken =/= last_s1_has_taken) ||
      (s2_has_taken &&
        (s2_taken_idx =/= last_s1_taken_idx ||
         last_s1_predicted_pc =/= s2_predicted_pc))
  val s2_override_candidate = s2_fire && s2_path_changed

  superscalar.perf.PerformanceAnalysis.observe("bpu_resolution", Seq(
    "s2_override" -> s2_override_candidate.asUInt,
    "s2_path_changed" -> s2_path_changed.asUInt
  ))

  // S2 overrides the S1 decision for the same fetch block. FTQ consumes
  // this as an in-place prediction update and decides whether IFU replay is
  // required based on the current IFU pointer.
  s2_redirect := s2_override_candidate

  val branch_prediction_perf = WireInit(BranchPredictionPerfEvents.zero)
  branch_prediction_perf.prediction_requests := s0_fire.asUInt
  branch_prediction_perf.s1_taken_predictions := (merged_stage1_resp.valid && s1_has_taken).asUInt
  branch_prediction_perf.s2_overrides := (s2_override_candidate && !s2_flush).asUInt
  io.branch_prediction_perf := branch_prediction_perf


  dontTouch(s2_has_taken)
  dontTouch(s2_path_changed)
  dontTouch(s2_taken_idx)
  dontTouch(s2_predicted_pc)


  // ========== GHR推测更新 ==========
  // 只把当前 fetch block 中、第一条预测 taken CFI 之前的条件分支写入历史。
  // 这样既保留前面的 not-taken 分支，也不会把 taken 分支之后的指令带入历史。
  def historyBranchMask(fetch_mask: UInt, preds: Vec[BranchPrediction]): UInt = {
    var stopped = false.B
    val mask = (0 until ssParams.bankWidth).map { i =>
      val is_conditional = fetch_mask(i) && preds(i).valid && preds(i).is_br
      val include = is_conditional && !stopped
      val taken_cfi = fetch_mask(i) && preds(i).valid && preds(i).taken &&
        (preds(i).is_br || preds(i).is_jal)
      stopped = stopped || taken_cfi
      include
    }
    VecInit(mask).asUInt
  }

  def historyAfterPrediction(
    base: UInt,
    branch_mask: UInt,
    taken_bits: UInt
  ): UInt = {
    var next = base
    for (i <- 0 until ssParams.bankWidth) {
      val shifted = Cat(next(ssParams.bpuGHRWidth - 2, 0), taken_bits(i))
      next = Mux(branch_mask(i), shifted, next)
    }
    next
  }

  val s1_history_mask = historyBranchMask(s1_prediction_mask, merged_stage1_resp.bits.preds)
  val s1_taken_bits = VecInit((0 until ssParams.bankWidth).map { i =>
    merged_stage1_resp.bits.preds(i).taken && s1_history_mask(i)
  }).asUInt

  val spec_ghr_update = Wire(Valid(new GHRUpdate))
  spec_ghr_update.valid := s1_fire && (s1_history_mask =/= 0.U)
  spec_ghr_update.bits.br_num := PopCount(s1_history_mask)
  spec_ghr_update.bits.branch_mask := s1_history_mask
  spec_ghr_update.bits.taken_bits := s1_taken_bits
  ghr.io.spec_update := spec_ghr_update

  // ========== 输出到FTQ ==========
  // 从 extractTakenInfo 结果构建 SelectedBranchPrediction
  // S1 预测结果
  val s1_selected_pred = buildSelectedPrediction(
    pc = s1_pc,
    has_taken = s1_has_taken,
    taken_idx = s1_taken_idx,
    predicted_pc = s1_predicted_pc,
    preds = merged_stage1_resp.bits.preds,
    resp_ghr = merged_stage1_resp.bits.ghr,
    stage = 1.U,
    ftq_ptr = s1_ftq_ptr,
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

  val stage1_meta_now = composeMetaForStage(1)
  val stage2_meta_now = composeMetaForStage(2)

  // Keep the S1 snapshot for the same request while it advances to S2.
  // The current-stage meta is used for the response being emitted now;
  // these registers are only used by the following stage.
  val stage2_stage1_pred = RegEnable(
    s1_selected_pred,
    0.U.asTypeOf(new SelectedBranchPrediction),
    s1_fire
  )
  val stage2_stage1_meta = RegEnable(
    stage1_meta_now,
    0.U(ssParams.bpuMaxMetaLength.W),
    s1_fire
  )

  // S2 预测结果
  val s2_selected_pred = buildSelectedPrediction(
    pc = s2_pc,
    has_taken = s2_has_taken,
    taken_idx = s2_taken_idx,
    predicted_pc = s2_predicted_pc,
    preds = merged_stage2_resp.bits.preds,
    resp_ghr = merged_stage2_resp.bits.ghr,
    stage = 2.U,
    ftq_ptr = s2_ftq_ptr,
    redirect = s2_redirect
  )

  if (p(superscalar.perf.PerformanceAnalysisEnabledKey)) {
    val observation = Wire(Valid(new superscalar.perf.BpuPerformancePrediction))
    observation.valid := s2_fire
    observation.bits.ftq_ptr := s2_ftq_ptr
    observation.bits.pc := s2_pc
    observation.bits.raw_valid := VecInit(stage2_dir_resp.preds.map(_.valid)).asUInt
    observation.bits.raw_taken := VecInit(stage2_dir_resp.preds.map(_.taken)).asUInt
    observation.bits.btb_hits := VecInit(stage2_l1_resp.preds.map(_.valid)).asUInt
    observation.bits.btb_branches := VecInit(stage2_l1_resp.preds.map(_.is_br)).asUInt
    observation.bits.fetch_mask := s2_prediction_mask(ssParams.bankWidth - 1, 0)
    observation.bits.selected_taken := s2_selected_pred.taken
    observation.bits.selected_index := s2_selected_pred.cfi_idx.bits
    chisel3.util.experimental.BoringUtils.addSource(
      observation, superscalar.perf.BpuCommitPerformanceMonitor.predictionName,
      disableDedup = true
    )
  }

  // The S1 prediction is the next-PC decision for a simultaneous S0 request.
  // Keep this bypass until PC and speculative-history state are retimed as one
  // XiangShan-style NPC snapshot; otherwise S0 re-issues the previous block
  // while s0PcReg is still waiting for the clock edge below.
  s0_pc := Mux(start_request, io.init_pc,
    Mux(redirect_req.valid, redirect_req.bits.target,
      Mux(s2_redirect, s2_selected_pred.predicted_pc,
        Mux(s1_fire, s1_selected_pred.predicted_pc, s0_pc_reg))))

  dontTouch(s1_selected_pred)
  dontTouch(s2_selected_pred)


  // Each bundle carries a stable snapshot while its own Decoupled channel is
  // stalled. S1 allocates a new entry; S2 updates the older tagged entry.
  to_ftq_bundle.stage1_pred.valid := s1_valid && !s1_flush
  to_ftq_bundle.stage1_pred.bits := s1_selected_pred
  to_ftq_bundle.stage1_meta := stage1_meta_now
  to_ftq_bundle.stage2_meta := stage2_meta_now
  to_ftq_bundle.stage2_raw_valid := VecInit(stage2_dir_resp.preds.map(_.valid)).asUInt
  to_ftq_bundle.stage2_raw_taken := VecInit(stage2_dir_resp.preds.map(_.taken)).asUInt
  to_ftq_bundle.stage2_stage1_pred.valid := s2_valid && !s2_flush
  to_ftq_bundle.stage2_stage1_pred.bits := stage2_stage1_pred
  to_ftq_bundle.stage2_stage1_meta := stage2_stage1_meta
  to_ftq_bundle.meta := Mux(
    merged_stage2_resp.valid,
    stage2_stage1_meta | stage2_meta_now,
    stage1_meta_now
  )

  to_ftq_bundle.stage2_pred.valid := s2_valid && !s2_flush
  to_ftq_bundle.stage2_pred.bits := s2_selected_pred

  // An S1 transfer must also have room to advance into S2. An S2 update
  // consumes no FTQ capacity and therefore has its own ready path.
  io.to_ftq.s1.valid := s1_out_valid
  io.to_ftq.s1.bits := to_ftq_bundle
  io.to_ftq.s2.valid := s2_out_valid
  io.to_ftq.s2.bits := to_ftq_bundle

  val s2_history_mask = historyBranchMask(s2_prediction_mask, merged_stage2_resp.bits.preds)
  val s2_taken_bits = VecInit((0 until ssParams.bankWidth).map { i =>
    merged_stage2_resp.bits.preds(i).taken && s2_history_mask(i)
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
    ghr.io.current_ghr,
    redirect_history_mask,
    redirect_taken_bits
  )

  // 启动时清空历史；后端 redirect 时从提交态历史恢复，并纳入实际条件分支结果。
  // S2 override 则使用该 fetch block 的 prediction-time history 重放最终预测。
  val ghr_restore = WireInit(0.U.asTypeOf(Valid(UInt(ssParams.bpuGHRWidth.W))))
  // An S2 path override may be caused by a completed predictor miss.  It is
  // still an authoritative result for this fetch block and must restore the
  // speculative history, so do not gate restoration on BTB hit metadata.
  ghr_restore.valid := start_request || redirect_req.valid || s2_redirect
  ghr_restore.bits := Mux(
    start_request,
    0.U,
    Mux(redirect_req.valid,
      Mux(io.from_ftq.redirect_history.valid, io.from_ftq.redirect_history.bits, redirect_history),
      s2_history_after_prediction)
  )

  // ========== PC更新 ==========
  when (start_request) {
    s0_pc_reg := io.init_pc
  }.elsewhen (redirect_req.valid) {
    s0_pc_reg := redirect_req.bits.target
  }.elsewhen (s2_redirect) {
    s0_pc_reg := s2_selected_pred.predicted_pc
  }.elsewhen (s1_fire) {
    s0_pc_reg := s1_selected_pred.predicted_pc
  }

  ghr.io.restore := ghr_restore

  // ========== 更新逻辑（指令提交后） ==========
  val update = io.from_ftq.update
  val predictor_update_valid = update.valid && (update.bits.is_commit_update ||
    update.bits.invalidate_ubtb || update.bits.invalidate_l1_btb)
  for (i <- predictorStages.indices) {
    val predictor_update = Wire(Valid(new PredictorUpdate))
    predictor_update.bits.pc := update.bits.pc
    predictor_update.bits.target := update.bits.actual_target
    predictor_update.bits.br_mask := update.bits.br_mask
    predictor_update.bits.cfi_idx := update.bits.cfi_idx
    predictor_update.bits.cfi_taken := update.bits.cfi_taken
    predictor_update.bits.cfi_mispredicted := update.bits.cfi_mispredicted
    predictor_update.bits.cfi_is_br := update.bits.cfi_is_br
    predictor_update.bits.cfi_is_jal := update.bits.cfi_is_jal
    predictor_update.bits.cfi_is_jalr := update.bits.cfi_is_jalr
    predictor_update.bits.rvc_mask := update.bits.rvc_mask
    predictor_update.bits.rvc_known_mask := update.bits.rvc_known_mask
    predictor_update.bits.ghr := update.bits.ghr
    predictor_update.bits.is_commit_update := update.bits.is_commit_update
    predictor_update.bits.invalidate_ubtb := update.bits.invalidate_ubtb
    predictor_update.bits.invalidate_l1_btb := update.bits.invalidate_l1_btb
    // Split the generation-owned snapshot back into each predictor's field.
    predictor_update.bits.meta := composer.io.split_metas(i)
    predictor_update.valid := predictor_update_valid
    predictorStages(i).io.update := predictor_update
  }

}
