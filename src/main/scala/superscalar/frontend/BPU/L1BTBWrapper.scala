package superscalar.frontend.BPU

import chisel3._
import chisel3.util._
import superscalar._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.frontend.FtqPtr

/**
 * L1BTB Wrapper
 *
 * 将 L1BTB 适配到 BasePredictor 接口，在 BPU 的 Stage2 上工作：
 * - latency = 2（从 S0 请求到 S2 输出结果）
 * - 使用 stageFire(1) / stageReady(1) 与 BPU 的全局流水协调
 */
class L1BTBWrapper(implicit p: Parameters) extends BasePredictor {
  // 从 S0 到 S2 总延迟 2 周期
  val latency = 2
  // 每个 bank 2 bit 计数器，这里沿用 uBTB 的 meta 尺寸定义方式
  val metaSize = ssParams.bankWidth * 2
  val l1Params = L1BTBParams()
  val mems = Seq(
    ("L1BTB_meta", l1Params.nSets, ssParams.bankWidth * (ssParams.vaddrBitsExtended - log2Ceil(l1Params.nSets) - log2Ceil(ssParams.fetchWidth) - 1 + 2 + 2 + 1 + 2)),
    ("L1BTB_btb",  l1Params.nSets, ssParams.bankWidth * l1Params.offsetSz)
  )

  val io = IO(new BasePredictorIO)

  // 实例化 L1BTB 核心
  val l1btb = Module(new L1BTB(l1Params))

  io.doing_reset := l1btb.io.doing_reset

  // ===== 请求适配 =====
  //
  // L1BTB 内部只看 s0_valid/s0_vpc，由外层决定何时接收新请求。
  // 这里简单使用 req.valid 作为 s0_valid，BPU 已保证 req.valid 只在 s0_fire 时拉高。
  l1btb.io.bpu_req.s0_valid := io.req.valid && !l1btb.io.doing_reset
  l1btb.io.bpu_req.s0_vpc   := io.req.bits.pc

  // The shared flush also cancels any locally held SRAM response.

  // ===== 响应缓存 & 对外节拍 =====
  //
  // 设计与 uBTBWrapper 类似：
  // - 当 L1BTB 有任意槽位 valid 时，认为本次预测“命中”，捕获一次完整响应到本地缓存
  // - 只有在 BPU 对 Stage2 发出 stageFire(1) 时才对外“消费”该响应
  // - 通过 stageReady(1) 告诉 BPU：当本地有缓存响应时，该 stage 已 ready

  val s2_fire = io.stage_fire(1)

  l1btb.io.stage_fire(0) := io.stage_fire(0)  // 控制 S0 -> S1 推进
  l1btb.io.stage_fire(1) := io.stage_fire(1)  // S1 ->
  l1btb.io.stage_fire(2) := io.stage_fire(2)          // S2 -> 输出
  l1btb.io.flush := io.flush



  val s2_resp = WireInit(0.U.asTypeOf(new PredictorResponse))

  // 是否有至少一个槽位命中
  val response_valid = l1btb.io.bpu_resp.map(_.valid).reduce(_ || _)

    val resp = WireInit(0.U.asTypeOf(new PredictorResponse))
    val cur_pc  = io.req.bits.pc
    val cur_ghr = io.req.bits.ghr

    resp.preds := VecInit((0 until ssParams.bankWidth).map { i =>
      val pred = Wire(new BranchPrediction)
      // L1BTB 提供 is_br / is_jal / predicted_pc：
      pred.taken        := l1btb.io.bpu_resp(i).taken
      pred.is_br        := l1btb.io.bpu_resp(i).is_br
      pred.is_jal       := l1btb.io.bpu_resp(i).is_jal
      pred.is_rvc        := l1btb.io.bpu_resp(i).is_rvc
      pred.rvc_known     := l1btb.io.bpu_resp(i).rvc_known
      pred.predicted_pc := l1btb.io.bpu_resp(i).predicted_pc
      pred.stage        := 2.U
      pred.ghr          := Mux(response_valid, cur_ghr, 0.U)
      pred.valid        := l1btb.io.bpu_resp(i).valid && response_valid
      pred
    })
    resp.ghr   := Mux(response_valid, cur_ghr, 0.U)
    resp.stage := 2.U
    resp.ftq_ptr := 0.U.asTypeOf(new FtqPtr)
    resp.redirect := false.B

    s2_resp := resp

  // flush 时丢弃当前缓存
  // when (io.flush) {
  //   s2_resp_store_valid := false.B
  // }

  // 对外响应：仅当缓存中有值且 BPU 允许该 stage 推进时“fire”一次
  io.resp := s2_resp
  io.meta := l1btb.io.meta


  // 对 BPU 的 ready 回报：
  // - Stage2：当本地有缓存响应时认为 ready（允许 BPU 在本拍消费）
  // - 其他 stage 对 L1BTB 无意义，恒为 true
  // L1BTB registers the committed update internally before its SRAM write.
  // Expose that occupied cycle through BPU's normal component-ready handshake.
  val l1_btb_training_write_busy = if (ssParams.storageType.isSram) {
    RegNext(io.update.valid &&
      (io.update.bits.is_commit_update || io.update.bits.invalidate_l1_btb), init = false.B)
  } else {
    false.B
  }
  io.stage_ready(0) := !l1_btb_training_write_busy && !l1btb.io.invalidation_busy
  io.stage_ready(1) := true.B
  io.stage_ready(2) := true.B

  // ===== 更新适配 =====
  //
  // 复用 BranchPredictionUpdate，与 uBTB 保持一致
  val update_bits = Wire(new BranchPredictionUpdate)
  update_bits.pc              := io.update.bits.pc
  update_bits.target          := io.update.bits.target
  update_bits.br_mask         := io.update.bits.br_mask
  update_bits.cfi_idx         := io.update.bits.cfi_idx
  update_bits.cfi_taken       := io.update.bits.cfi_taken
  update_bits.cfi_mispredicted:= io.update.bits.cfi_mispredicted
  update_bits.cfi_is_br       := io.update.bits.cfi_is_br
  update_bits.cfi_is_jal      := io.update.bits.cfi_is_jal
  update_bits.cfi_is_jalr     := io.update.bits.cfi_is_jalr
  update_bits.rvc_mask         := io.update.bits.rvc_mask
  update_bits.rvc_known_mask    := io.update.bits.rvc_known_mask
  update_bits.meta            := io.update.bits.meta
  update_bits.is_commit_update:= io.update.bits.is_commit_update
  update_bits.invalidate        := io.update.bits.invalidate_l1_btb
  update_bits.ghr             := io.update.bits.ghr
  update_bits.stage           := 2.U

  l1btb.io.update.valid := io.update.valid &&
    (io.update.bits.is_commit_update || io.update.bits.invalidate_l1_btb)
  l1btb.io.update.bits  := update_bits
}
