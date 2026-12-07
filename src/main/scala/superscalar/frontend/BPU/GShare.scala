package superscalar.frontend.BPU

import chisel3._
import chisel3.util._
import superscalar._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._

/**
 * GShare - Global Shared Predictor
 *
 * 全局共享预测器，使用PC和全局分支历史（GHR）异或索引PHT
 *
 * 延迟：2周期
 * - Stage 0: PC和GHR异或计算索引
 * - Stage 1: 读取PHT表项
 * - Stage 2: 输出预测结果
 */
class GShare(implicit p: Parameters) extends SSModule {
  val io = IO(new Bundle {
    // 预测请求
    val req = Input(Valid(new GShareReq))

    // 预测响应（2周期延迟）
    val resp = Output(new GShareResp)

    // 更新接口
    val update = Input(Valid(new GShareUpdate))

    // GHR接口（用于获取当前GHR值）
    val ghr = Input(UInt(ssParams.bpuGHRWidth.W))

    // PHT reset sweep status. BPU must not issue requests while this is high.
    val doing_reset = Output(Bool())

    val meta = Output(UInt(ssParams.bpuMaxMetaLength.W))

    // 来自 BPU 的流水线节拍控制（仿照 XiangShan 的 stage fire 风格）：
    // - s0_fire：GShare 的 Stage 0（计算 index / 发起读）是否在本拍推进
    // - s1_fire：GShare 的 Stage 1（拿到读出数据 / 形成结果）是否在本拍推进
    //
    // 注意：这里的 stage 是 GShare 内部局部流水级，与 BPU 的全局 Stage1/Stage2
    // 通过 Wrapper 做简单映射（BPU 统一决定何时推进）。
    val stage_fire = Input(Vec(3, Bool()))

    // redirect/flush：来自 BPU 的统一冲刷信号，用于清空本地 valid
    val flush = Input(Bool())
  })

  val phtSize = ssParams.bpuGShareSize
  val indexWidth = log2Ceil(phtSize)

  // PHT表：2位饱和计数器，以槽位为粒度存储
  // 索引以取指块为粒度，但每个表项存储bankWidth个槽位的预测
  val pht = SyncReadMem(phtSize, Vec(ssParams.bankWidth, UInt(2.W)))
  // The PHT is a 1R1W candidate. In SRAM mode reset/training owns the
  // physical port for the cycle, so a concurrent prediction read is dropped.
  private val singlePortedPht = ssParams.storageType.isSram

  // SyncReadMem has no power-up contents in VCS. Initialize the PHT a row at
  // a time, just like a foundry SRAM wrapper with a reset sweep.
  val doing_reset = RegInit(true.B)
  val reset_idx = RegInit(0.U(log2Ceil(phtSize).W))
  when (doing_reset) {
    when (reset_idx === (phtSize - 1).U) {
      doing_reset := false.B
    }.otherwise {
      reset_idx := reset_idx + 1.U
    }
  }
  io.doing_reset := doing_reset

  // 预测阶段需要对外暴露的本地 meta：
  // - 当前使用的 PHT index（以取指块为粒度）
  // - 该 index 下 bankWidth 个槽位的旧 2-bit 计数器值
  class GShareMeta extends SSBundle {
    val index = UInt(indexWidth.W)
    val ctrs  = Vec(ssParams.bankWidth, UInt(2.W))
  }

  // 饱和计数器更新函数
  def ctrUpdate(v: UInt, taken: Bool): UInt = {
    val old_ctr_sat_taken  = v === 3.U
    val old_ctr_sat_ntaken = v === 0.U
    Mux(old_ctr_sat_taken  &&  taken, 3.U,
      Mux(old_ctr_sat_ntaken && !taken, 0.U,
      Mux(taken, v + 1.U, v - 1.U)))
  }

  // Stage 0: 计算索引（以取指块为粒度）
  val s0_pc = io.req.bits.pc
  val s0_ghr = io.req.bits.ghr
  val s0_valid = io.req.valid

  // BPU 下发的局部流水节拍控制
  val s0_fire = io.stage_fire(0)
  val s1_fire = io.stage_fire(1)
  val s2_fire = io.stage_fire(2)


  // 索引计算：以取指块为粒度（fetchIdx = PC >> log2Ceil(fetchBytes)）
  // 然后与GHR异或作为PHT索引
  val s0_fetch_idx = s0_pc >> log2Ceil(ssParams.fetchBytes)
  val s0_index = (s0_fetch_idx(indexWidth-1, 0) ^ s0_ghr(indexWidth-1, 0))


  // Stage 1: 读取PHT（一次读取一个取指块的所有槽位）
  // 按 s0_fire 节拍推进：只有当上一阶段 fire 时，才更新本阶段寄存器
  val s0_req_valid = s0_valid && s0_fire && !doing_reset
  val pht_write_en = doing_reset || io.update.valid
  val pht_read_valid = s0_req_valid && (if (singlePortedPht) !pht_write_en else true.B)
  val pht_write_addr = WireDefault(reset_idx)
  val pht_write_data = WireDefault(0.U.asTypeOf(Vec(ssParams.bankWidth, UInt(2.W))))
  val s1_index = RegEnable(s0_index, 0.U(indexWidth.W), s0_fire)
  val s1_valid = RegInit(false.B)
  val s1_pc    = RegEnable(s0_pc, 0.U(ssParams.vaddrBitsExtended.W), s0_fire)
  val s1_ghr   = RegEnable(s0_ghr, 0.U(ssParams.bpuGHRWidth.W), s0_fire)

  when (io.flush || doing_reset) {
    s1_valid := false.B
  }.elsewhen (s0_fire) {
    s1_valid := pht_read_valid
  }.elsewhen (s1_fire) {
    s1_valid := false.B
  }

  val s1_pht_entry = if (singlePortedPht) {
    pht.readWrite(
      Mux(pht_write_en, pht_write_addr, s0_index),
      pht_write_data,
      pht_read_valid || pht_write_en,
      pht_write_en
    )
  } else {
    pht.read(s0_index, s0_req_valid)
  } // Vec(bankWidth, UInt(2.W))

  // A stalled response must carry its SRAM payload with its valid bit. The
  // raw SyncReadMem output is not defined after a disabled read or a training
  // write, so keeping only s1_valid would still lose the prediction.
  val s1_hold_valid = RegInit(false.B)
  val s1_hold_entry = RegInit(VecInit(Seq.fill(ssParams.bankWidth)(0.U(2.W))))
  when (io.flush || doing_reset) {
    s1_hold_valid := false.B
  }.elsewhen (s1_fire) {
    s1_hold_valid := false.B
  }.elsewhen (s1_valid && !s1_hold_valid) {
    s1_hold_entry := s1_pht_entry
    s1_hold_valid := true.B
  }
  val s1_pht_entry_held = Mux(s1_hold_valid, s1_hold_entry, s1_pht_entry)

  // Stage 2: 输出预测结果（为每个槽位生成预测）
  // 按 s1_fire 节拍推进：只有当上一阶段 fire 时，才更新本阶段寄存器
  val s1_pht_entry_safe = Mux(
    s1_valid,
    s1_pht_entry_held,
    VecInit(Seq.fill(ssParams.bankWidth)(0.U(2.W)))
  )
  val s2_pht_entry = RegEnable(
    s1_pht_entry_safe,
    VecInit(Seq.fill(ssParams.bankWidth)(0.U(2.W))),
    s1_fire
  )
  val s2_valid     = RegInit(false.B)
  val s2_pc        = RegEnable(s1_pc, 0.U(ssParams.vaddrBitsExtended.W), s1_fire)
  val s2_ghr       = RegEnable(s1_ghr, 0.U(ssParams.bpuGHRWidth.W), s1_fire)
  val s2_index      = RegEnable(s1_index, 0.U(indexWidth.W), s1_fire)

  // 为提交阶段准备的本地 meta（旧计数器 + index）
  val s2_meta = Wire(new GShareMeta)
  s2_meta.index := s2_index
  s2_meta.ctrs  := s2_pht_entry


  when (io.flush || doing_reset) {
    s2_valid := false.B
  }.elsewhen (s1_fire) {
    s2_valid := s1_valid
  }.elsewhen (s2_fire) {
    s2_valid := false.B
  }


  // 为每个槽位生成预测方向：2位饱和计数器的高位决定（>=2表示taken）
  io.resp.preds := VecInit((0 until ssParams.bankWidth).map { i =>
    val pred = Wire(new GShareSlotPrediction)
    pred.taken := Mux(s2_valid, s2_pht_entry(i)(1), false.B)  // 2位饱和计数器的高位
    pred
  })

  io.resp.valid := s2_valid && !doing_reset
  io.resp.pc := Mux(io.resp.valid, s2_pc, 0.U)
  io.resp.ghr := Mux(io.resp.valid, s2_ghr, 0.U)

  io.meta := Mux(io.resp.valid, s2_meta.asUInt, 0.U(ssParams.bpuMaxMetaLength.W))  // 输出meta（index + ctrs）

  // 更新逻辑：使用meta中的旧计数器，避免重新读取PHT
  val update = io.update
  val update_meta = update.bits.meta.asTypeOf(new GShareMeta)
  val update_index = update_meta.index
  val old_ctrs = update_meta.ctrs
  val slot_idx = update.bits.slot_idx

  // Several in-flight branches can hash to the same PHT row and carry
  // snapshots from before either branch trained it. Forward the newest row
  // written by this predictor so a later update cannot overwrite an earlier
  // counter change with stale prediction metadata. This mirrors BOOM's small
  // write-bypass table; the SRAM port arbitration above handles the separate
  // physical read/write collision problem.
  private val numWriteBypassEntries = 2
  val write_bypass_valid = RegInit(VecInit(Seq.fill(numWriteBypassEntries)(false.B)))
  val write_bypass_index = Reg(Vec(numWriteBypassEntries, UInt(indexWidth.W)))
  val write_bypass_data = Reg(Vec(
    numWriteBypassEntries,
    Vec(ssParams.bankWidth, UInt(2.W))
  ))
  val write_bypass_enq = RegInit(0.U(log2Ceil(numWriteBypassEntries).W))
  val write_bypass_hits = VecInit((0 until numWriteBypassEntries).map { i =>
    write_bypass_valid(i) && write_bypass_index(i) === update_index
  })
  val write_bypass_hit = write_bypass_hits.asUInt.orR
  val write_bypass_hit_idx = PriorityEncoder(write_bypass_hits)
  val forwarded_old_ctrs = Mux(
    write_bypass_hit,
    write_bypass_data(write_bypass_hit_idx),
    old_ctrs
  )

  val new_ctrs = Wire(Vec(ssParams.bankWidth, UInt(2.W)))
  for (i <- 0 until ssParams.bankWidth) {
    when(i.U === slot_idx) {
      new_ctrs(i) := ctrUpdate(forwarded_old_ctrs(i), update.bits.taken)
    }.otherwise {
      new_ctrs(i) := forwarded_old_ctrs(i)
    }
  }

  val training_write = update.valid && !doing_reset
  superscalar.perf.PerformanceAnalysis.observe("bpu_gshare", Seq(
    "lookup_reads" -> pht_read_valid.asUInt,
    "training_writes" -> training_write.asUInt,
    "training_write_bypass_hits" -> (training_write && write_bypass_hit).asUInt
  ))
  when (training_write) {
    when (write_bypass_hit) {
      write_bypass_data(write_bypass_hit_idx) := new_ctrs
    }.otherwise {
      write_bypass_valid(write_bypass_enq) := true.B
      write_bypass_index(write_bypass_enq) := update_index
      write_bypass_data(write_bypass_enq) := new_ctrs
      write_bypass_enq := write_bypass_enq + 1.U
    }
  }

  // Reset and training share one physical write port.
  pht_write_addr := Mux(doing_reset, reset_idx, update_index)
  when (doing_reset) {
    pht_write_data := VecInit(Seq.fill(ssParams.bankWidth)(0.U(2.W)))
  }.otherwise {
    pht_write_data := new_ctrs
  }
  if (!singlePortedPht) {
    when (pht_write_en) {
    pht.write(pht_write_addr, pht_write_data)
    }
  }

}

/**
 * GShare预测请求
 */
class GShareReq(implicit p: Parameters) extends SSBundle {
  val pc = UInt(ssParams.vaddrBitsExtended.W)
  val ghr = UInt(ssParams.bpuGHRWidth.W)
}

/**
 * GShare单个槽位预测结果
 */
class GShareSlotPrediction(implicit p: Parameters) extends SSBundle {
  val taken = Bool()  // 方向预测
}

/**
 * GShare预测响应（多槽位）
 */
class GShareResp(implicit p: Parameters) extends SSBundle {
  val valid = Bool()
  val preds = Vec(ssParams.bankWidth, new GShareSlotPrediction)  // 每个槽位的预测
  val pc = UInt(ssParams.vaddrBitsExtended.W)
  val ghr = UInt(ssParams.bpuGHRWidth.W)
}

/**
 * GShare更新信息
 */
class GShareUpdate(implicit p: Parameters) extends SSBundle {
  val pc = UInt(ssParams.vaddrBitsExtended.W)
  val ghr = UInt(ssParams.bpuGHRWidth.W)
  val taken = Bool()
  val slot_idx = UInt(log2Ceil(ssParams.bankWidth).W)  // 更新的槽位索引
  val meta = UInt(ssParams.bpuMaxMetaLength.W)  // 元数据（包含index和旧计数器）
}
