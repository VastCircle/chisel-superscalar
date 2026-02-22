// package superscalar.frontend.BPU

// import chisel3._
// import chisel3.util._
// import superscalar._
// import org.chipsalliance.cde.config.Parameters
// import superscalar.common._

// /**
//  * PHT Wrapper
//  * 
//  * 将现有的PHT适配到BasePredictor接口
//  */
// class PHTWrapper(implicit p: Parameters) extends BasePredictor {
//   val latency = 3
//   val metaSize = 0
//   val mems = Seq(
//     ("PHT_PHT", ssParams.bpuPHTSize, 2),
//     ("PHT_LHT", 512, 10)
//   )
  
//   val io = IO(new BasePredictorIO)

//   io.doing_reset := false.B
  
//   // 实例化原始PHT
//   val pht = Module(new PHT)
  
//   // 适配请求接口
//   val pht_req = Wire(Valid(new PHTReq))
//   pht_req.valid := io.req.valid
//   pht_req.bits.pc := io.req.bits.pc
//   pht_req.bits.ghr := io.req.bits.ghr
//   pht.io.req := pht_req
//   // 将 BPU 的节拍控制/flush 下发给 PHT 内部流水
//   // 这里让 PHT 内部所有 stage 都受同一个 BPU Stage3 的 fire 控制，
//   // 保证当 BPU 停拍时，PHT 内部所有流水级也一并停住。
//   pht.io.stageFire(0) := io.stageFire(2)
//   pht.io.stageFire(1) := io.stageFire(2)
//   pht.io.stageFire(2) := io.stageFire(2)
//   pht.io.flush        := io.flush
  
//   // ========= 对外响应：直接使用 PHT 内部按 fire 推进后的结果 =========
//   io.resp := pht.io.resp.valid
//   // 将单槽位预测扩展为多槽位（所有槽位使用相同的预测）
//   io.resp.bits.preds := VecInit((0 until ssParams.bankWidth).map { i =>
//     val pred = Wire(new BranchPrediction)
//     pred.taken := pht.io.resp.bits.taken
//     // 注意：is_br、is_jal、predicted_pc需要从uBTB等其他预测器获取
//     // 这些字段在BPU顶层会被合并
//     pred.is_br := false.B
//     pred.is_jal := false.B
//     pred.predicted_pc := 0.U
//     pred.stage := 3.U
//     pred.ghr := pht.io.resp.bits.ghr
//     pred
//   })
//   io.resp.bits.ghr := pht.io.resp.bits.ghr
//   io.resp.bits.meta := 0.U
//   io.resp.bits.stage := 3.U
  
//   // 对 BPU 的 ready 回报：
//   // 目前简化为“永远 ready”，如果以后需要内部反压，可以在 PHT 内部增加 buffer 再改写这里
//   io.stageReady(0) := true.B
//   io.stageReady(1) := true.B
//   io.stageReady(2) := true.B
  
//   // 适配更新接口
//   val pht_update = Wire(Valid(new PHTUpdate))
//   pht_update.valid := io.update.valid && io.update.bits.is_commit_update
//   pht_update.bits.pc := io.update.bits.pc
//   pht_update.bits.ghr := io.update.bits.ghr
//   pht_update.bits.taken := io.update.bits.cfi_taken
//   pht.io.update := pht_update
// }
