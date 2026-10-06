package superscalar.frontend.BPU

import chisel3._
import chisel3.util._
import superscalar._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.frontend.FtqPtr

/**
 * GShare Wrapper
 * 
 * 将现有的GShare适配到BasePredictor接口
 */
class GShareWrapper(implicit p: Parameters) extends BasePredictor {
  val latency = 2
  // GShare的meta包含：index(log2Ceil(GShareSize)位) + bankWidth个2位计数器
  val indexWidth = log2Ceil(ssParams.bpuGShareSize)
  val metaSize = indexWidth + ssParams.bankWidth * 2
  val mems = Seq(
    ("GShare_PHT", ssParams.bpuGShareSize, ssParams.bankWidth * 2)  // 每个表项存储bankWidth个2位计数器
  )
  
  val io = IO(new BasePredictorIO)

  // 实例化原始GShare
  val gshare = Module(new GShare)

  io.doing_reset := gshare.io.doing_reset

  
  // 适配请求接口
  val gshare_req = Wire(Valid(new GShareReq))
  gshare_req.valid := io.req.valid && !gshare.io.doing_reset
  gshare_req.bits.pc := io.req.bits.pc
  gshare_req.bits.ghr := io.req.bits.ghr
  gshare.io.req := gshare_req
  gshare.io.ghr := io.req.bits.ghr

  gshare.io.stageFire(0) := io.stageFire(0)
  gshare.io.stageFire(1) := io.stageFire(1)
  gshare.io.stageFire(2) := io.stageFire(2)

  gshare.io.flush        := io.flush

  // ========= 对外响应：直接使用 GShare 内部按 fire 推进后的结果 =========
  io.resp.preds := VecInit((0 until ssParams.bankWidth).map { i =>
    val pred = Wire(new BranchPrediction)
    pred.taken := gshare.io.resp.preds(i).taken
    // 注意：is_br、is_jal、predicted_pc需要从uBTB等其他预测器获取
    // 这些字段在BPU顶层会被合并
    pred.is_br := false.B
    pred.is_jal := false.B
    pred.predicted_pc := 0.U
    pred.stage := 2.U
    pred.ghr := Mux(gshare.io.resp.valid, gshare.io.resp.ghr, 0.U)
    pred.valid := gshare.io.resp.valid
    pred
  })
  io.resp.ghr := Mux(gshare.io.resp.valid, gshare.io.resp.ghr, 0.U)
  io.resp.ftqPtr := 0.U.asTypeOf(new FtqPtr)
  io.resp.redirect := false.B

  // 生成meta：从GShare内部获取meta（需要访问GShare的内部信号）
  // 由于GShare模块没有直接暴露meta，这里我们需要重新构造
  // meta格式：index + ctrs
  io.meta := Mux(
    gshare.io.resp.valid,
    gshare.io.meta,
    0.U(ssParams.bpuMaxMetaLength.W)
  )
  io.resp.stage := 2.U  // Stage 2

  // 对 BPU 的 ready 回报：
  // 目前简化为“永远 ready”，如果以后需要内部反压，可以在 GShare 内部增加 buffer 再改写这里
  io.stageReady(0) := true.B
  io.stageReady(1) := true.B
  io.stageReady(2) := true.B
  
  // 适配更新接口
  val gshare_update = Wire(Valid(new GShareUpdate))
  gshare_update.valid := io.update.valid && io.update.bits.is_commit_update
  gshare_update.bits.pc := io.update.bits.pc
  gshare_update.bits.ghr := io.update.bits.ghr
  gshare_update.bits.taken := io.update.bits.cfi_taken
  // 从cfi_idx获取槽位索引
  gshare_update.bits.slot_idx := io.update.bits.cfi_idx.bits
  // 传递meta（从Composer拆分后的meta）
  gshare_update.bits.meta := io.update.bits.meta
  gshare.io.update := gshare_update





}
