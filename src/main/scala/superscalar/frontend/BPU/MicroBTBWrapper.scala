package superscalar.frontend.BPU

import chisel3._
import chisel3.util._
import superscalar._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.frontend.FtqPtr
import superscalar.frontend.BPU.{MicroBTB, MicroBTBParams, BranchPredictionUpdate}

/**
 * uBTB Wrapper
 *
 * 将现有的uBTB适配到BasePredictor接口
 */
class MicroBTBWrapper(implicit p: Parameters) extends BasePredictor {
  val latency = 1
  val metaSize = ssParams.bankWidth * 2
  val ubtbParams = MicroBTBParams()
  // S1 is intentionally a register-resident fast table.  Do not export it
  // as SRAM collateral; the larger S2 L1BTB remains the macro candidate.
  val mems = Nil

  val io = IO(new BasePredictorIO)
  io.update_ready := true.B

  // 额外的复位状态输出（uBTB特有）
  // val doing_reset = Wire(Bool())

  // 实例化原始uBTB
  val ubtb = Module(new MicroBTB(ubtbParams))

  // 适配请求接口
  val s0_fire = io.stage_fire(0)
  ubtb.io.bpu_req.s0_valid := io.req.valid && s0_fire && !ubtb.io.doing_reset
  ubtb.io.bpu_req.s0_vpc := io.req.bits.pc
  // 将 BPU 的节拍控制/flush 下发给 uBTB 内部流水
  ubtb.io.stage_fire(0) := s0_fire
  ubtb.io.stage_fire(1) := io.stage_fire(1)

  ubtb.io.flush        := io.flush

  // 处理uBTB的响应（bankWidth个响应）
  // 直接传递多槽位预测，不再压缩为单个预测
  val s1_ubtb_resp = ubtb.io.bpu_resp

  // ========= 对外响应：按 BPU stageFire(0) 节拍推进 =========
  //
  // uBTB 本体固定 1 周期延迟，这里在 wrapper 中增加一层
  // “可停拍”的响应缓存：
  // - 当 uBTB 对当前请求给出响应时，先缓存到本地寄存器中
  // - BPU 广播 stageFire(0) 为 true 时，再将该响应对外暴露一次
  //   并视作被消费，清空本地 valid

  val s1_resp = WireInit(0.U.asTypeOf(new PredictorResponse))

  // 捕获 uBTB 的响应（至少有一个槽位 valid 即认为本次有响应）

  val resp = WireInit(0.U.asTypeOf(new PredictorResponse))
  resp.preds := VecInit((0 until ssParams.bankWidth).map { i =>
    val pred = Wire(new BranchPrediction)
    pred.taken := s1_ubtb_resp(i).taken
    pred.is_br := s1_ubtb_resp(i).is_br
    pred.is_jal := s1_ubtb_resp(i).is_jal
    pred.is_rvc := s1_ubtb_resp(i).is_rvc
    pred.rvc_known := s1_ubtb_resp(i).rvc_known
    pred.predicted_pc := s1_ubtb_resp(i).predicted_pc
    pred.stage := 1.U
    pred.ghr := 0.U
    pred.valid := s1_ubtb_resp(i).valid
    pred
  })

  resp.ftq_ptr := 0.U.asTypeOf(new FtqPtr)
  resp.redirect := false.B
  resp.ghr := 0.U
  resp.stage := 1.U
  s1_resp := resp

  // flush：丢弃当前缓存的响应
  // when (io.flush) {
  //   s1_resp_store_valid := false.B
  // }

  io.meta := ubtb.io.meta
  io.resp := s1_resp



  // 对 BPU 的 ready 回报：
  // - SRAM 模式下，reset/update 占用单端口时暂停新的预测读
  // - reg 模式没有端口冲突，保持 ready
  // - 其他 stage 对 uBTB 无意义，恒为 true
  io.stage_ready(0) := ubtb.io.port_ready
  io.stage_ready(1) := true.B
  io.stage_ready(2) := true.B

  // 适配更新接口
  val update_bits = Wire(new BranchPredictionUpdate)
  update_bits.pc := io.update.bits.pc
  update_bits.target := io.update.bits.target
  update_bits.br_mask := io.update.bits.br_mask
  update_bits.cfi_idx := io.update.bits.cfi_idx
  update_bits.cfi_taken := io.update.bits.cfi_taken
  update_bits.cfi_mispredicted := io.update.bits.cfi_mispredicted
  update_bits.cfi_is_br := io.update.bits.cfi_is_br
  update_bits.cfi_is_jal := io.update.bits.cfi_is_jal
  update_bits.cfi_is_jalr := io.update.bits.cfi_is_jalr
  update_bits.rvc_mask := io.update.bits.rvc_mask
  update_bits.rvc_known_mask := io.update.bits.rvc_known_mask
  update_bits.meta := io.update.bits.meta
  update_bits.is_commit_update := io.update.bits.is_commit_update
  update_bits.invalidate := io.update.bits.invalidate_ubtb
  update_bits.ghr := io.update.bits.ghr
  update_bits.stage := 1.U

  ubtb.io.update.valid := io.update.valid &&
    (io.update.bits.is_commit_update || io.update.bits.invalidate_ubtb)
  ubtb.io.update.bits := update_bits

  // 暴露复位状态
  io.doing_reset := ubtb.io.doing_reset


  // 辅助函数
  def bankAlign(addr: UInt) = ~(~addr | (2 * ssParams.bankWidth-1).U)
  def nextFetch(addr: UInt) = bankAlign(addr) + (2 * ssParams.bankWidth).U
  def fetchMask(addr: UInt) = {
    val idx = addr(
      log2Ceil(ssParams.bankWidth) + log2Ceil(ssParams.coreInstBytes) - 1,
      log2Ceil(ssParams.coreInstBytes)
    )
    ((1 << ssParams.fetchWidth)-1).U << idx
  }
}
