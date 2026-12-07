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
    pred.isRVC := false.B
    pred.rvcKnown := false.B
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

  // SRAM training writes occupy the Stage-2 read port one cycle after the
  // FTQ update arrives. Tell BPU's normal s0/s1-ready handshake to hold the
  // next request; register storage retains the always-ready behavior.
  val conditionalTrainingUpdate = io.update.valid && io.update.bits.is_commit_update &&
    io.update.bits.cfi_is_br
  val gshareTrainingWriteBusy = if (ssParams.storageType.isSram) {
    RegNext(conditionalTrainingUpdate, init = false.B)
  } else {
    false.B
  }
  io.stageReady(0) := !gshareTrainingWriteBusy
  io.stageReady(1) := true.B
  io.stageReady(2) := true.B
  
  // 适配更新接口
  val gshare_update = Wire(Valid(new GShareUpdate))
  gshare_update.valid := conditionalTrainingUpdate
  gshare_update.bits.pc := io.update.bits.pc
  gshare_update.bits.ghr := io.update.bits.ghr
  gshare_update.bits.taken := io.update.bits.cfi_taken
  // 从cfi_idx获取槽位索引
  gshare_update.bits.slot_idx := io.update.bits.cfi_idx.bits
  // 传递meta（从Composer拆分后的meta）
  gshare_update.bits.meta := io.update.bits.meta
  // L1BTB's SRAM wrapper delays the same committed update by one cycle to
  // match its registered read/write port. Align GShare's SRAM write with it:
  // a lookup accepted in the commit-update cycle completes from its captured
  // read data, and the following cycle is the single shared training-write
  // bubble. Register storage keeps its original same-cycle update behavior.
  val gshareUpdatePort = if (ssParams.storageType.isSram) {
    RegNext(gshare_update, 0.U.asTypeOf(gshare_update))
  } else {
    gshare_update
  }
  gshare.io.update := gshareUpdatePort





}
