package superscalar.frontend.BPU

import chisel3._
import chisel3.util._
import superscalar._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.frontend.BPU.{BranchPredictionUpdate, BranchPrediction}
import utility.HoldUnless


case class uBTBParams(
  nSets: Int = 256,
  offsetSz: Int = 40
)

// uBTB 
// 全相连
// 方向预测和结果预测
  class uBTB(params: uBTBParams)(implicit p: Parameters) extends SSModule {
  val io = IO(new Bundle {
    // 预测请求
    val bpuReq = new Bundle {
      val s0_valid = Input(Bool())
      val s0_vpc = Input(UInt(ssParams.vaddrBitsExtended.W))
    }

    val update  = Flipped(Valid(new BranchPredictionUpdate))
    val bpuResp = Vec(ssParams.bankWidth, new BranchPrediction)

    val meta = UInt(ssParams.bpuMaxMetaLength.W)  // 元数据（index + ctrs）
    val doing_reset = Output(Bool())  // 暴露复位状态
    // In SRAM mode, the predictor can accept a new read only when the
    // single read/write port is not owned by reset or a delayed update.
    val portReady = Output(Bool())

    // uBTB 只有一个显式预测 stage（s0 -> s1），这里仅使用一个 fire 位：
    // - stageFire(0)：控制 s0 -> s1 的推进，本拍若为 0，则 s1_* 保持不变。
    val stageFire = Input(Vec(2, Bool()))

    // redirect/flush：来自 BPU 的统一冲刷信号，用于清空本地 valid（如有）
    val flush = Input(Bool())

  })

  val bankWidth = ssParams.bankWidth
  val nSets         = params.nSets
  // uBTB的一个表项存放的是bankWidth个bank的meta和entry
  // tag的总位数, 1 是由于两字节对齐 ， fetchWidth 是 区分指令bankd的，Sets是区分哪个set , 剩下的作为tag
  val tagSz         = ssParams.vaddrBitsExtended - log2Ceil(nSets) - log2Ceil(ssParams.fetchWidth) - 1
  val offsetSz      = params.offsetSz
  val nWrBypassEntries = 2

  val btbMetaSz = tagSz + 2 + 2 + 1
  val btbEntrySz = offsetSz 

  class uBTBPredictMeta extends Bundle {
    val ctrs  = Vec(bankWidth, UInt(2.W))  // 饱和计数器
  }

  // 更新的方式就是饱和计数器，如果taken为true，
  // 则加1，如果taken为false，则减1，如果加1或减1后超过3，则饱和为3，如果减1后小于0，则饱和为0
  def ctrUpdate(v: UInt, taken: Bool): UInt = {
    val old_ctr_sat_taken  = v === 3.U
    val old_ctr_sat_ntaken = v === 0.U
    Mux(old_ctr_sat_taken  &&  taken, 3.U,
      Mux(old_ctr_sat_ntaken && !taken, 0.U,
      Mux(taken, v + 1.U, v - 1.U)))
  }

  // offset
  // btb存放的数据是以
  class uBTBEntry extends Bundle {
    val offset = SInt(params.offsetSz.W)
  }

  class uBTBMeta extends Bundle {
    val valid = Bool()     // 表项是否已经被初始化/写入
    val is_cfi = Bool()   // 是否是控制流指令
    val is_br = Bool()   // 是否是分支指令
    val ctr = UInt(2.W)  // 2位饱和计数器
    val tag = UInt(tagSz.W)
  }

  // 复位逻辑
  val doing_reset = RegInit(true.B)
  val reset_idx   = RegInit(0.U(log2Ceil(nSets).W))
  reset_idx := reset_idx + doing_reset
  when (reset_idx === (nSets-1).U) { doing_reset := false.B }


  val meta     = SyncReadMem(nSets, Vec(bankWidth, UInt(btbMetaSz.W)))
  val btb      = SyncReadMem(nSets, Vec(bankWidth, UInt(btbEntrySz.W)))

  // The uBTB entry array is a 1R1W SRAM candidate.  A delayed training
  // update (or the reset sweep) owns the single port for that cycle; do not
  // issue a prediction read concurrently with it.
  private val singlePortedBtb = ssParams.storageType.isSram
  val btbUpdateAddr = WireDefault(0.U(log2Ceil(nSets).W))
  val btbUpdateData = WireDefault(0.U.asTypeOf(Vec(bankWidth, UInt(btbEntrySz.W))))
  val btbUpdateMask = WireDefault(0.U(bankWidth.W))
  val metaUpdateAddr = WireDefault(0.U(log2Ceil(nSets).W))
  val metaUpdateData = WireDefault(0.U.asTypeOf(Vec(bankWidth, UInt(btbMetaSz.W))))
  val metaUpdateMask = WireDefault(0.U(bankWidth.W))

  val s0_idx   = io.bpuReq.s0_vpc >> (log2Ceil(ssParams.fetchWidth) + 1) // 其实就是移动了 fetchBytes , 按照取指块为粒度
  val s0_valid = io.bpuReq.s0_valid && !doing_reset // 握手成功

  // 来自 BPU 的 fire：控制 s0 -> s1 是否在本拍推进
  val s0_fire = io.stageFire(0)
  val s1_fire = io.stageFire(1)
  val s1_idx   = RegEnable(s0_idx, 0.U(ssParams.vaddrBitsExtended.W), s0_fire)
  val s1_valid = RegInit(false.B)
  // The delayed update drives the physical write in SRAM mode.  Initialize
  // it explicitly because an uninitialized valid bit becomes X in VCS.
  val s1_update = RegNext(
    io.update,
    0.U.asTypeOf(Valid(new BranchPredictionUpdate))
  )
  val btbWriteValid = doing_reset || (if (singlePortedBtb) s1_update.valid else false.B)
  val metaWriteValid = doing_reset || (if (singlePortedBtb) s1_update.valid else false.B)
  io.portReady := !doing_reset && (if (singlePortedBtb) !s1_update.valid else true.B)
  val btbReadValid = s0_valid && !btbWriteValid
  val metaReadValid = s0_valid && !metaWriteValid
  // Keep a response resident while the BPU stage is back-pressured.  This is
  // the same valid/register discipline used by XiangShan's predictor pipe:
  // flush kills it, a new request replaces it, and a consumed response clears
  // it only when no replacement arrives in the same cycle.
  when (io.flush) {
    s1_valid := false.B
  }.elsewhen (s0_fire) {
    s1_valid := btbReadValid && metaReadValid
  }.elsewhen (s1_fire) {
    s1_valid := false.B
  }



  // 读取的btb和meta, 在第二个周期获取成功（以 s0_* 为地址）
  val s1_req_rbtb_raw  = if (singlePortedBtb) {
    val rwAddr = Mux(btbWriteValid, Mux(doing_reset, reset_idx, btbUpdateAddr), s0_idx)
    val rwData = Mux(doing_reset,
      VecInit(Seq.fill(bankWidth) { 0.U(btbEntrySz.W) }),
      btbUpdateData)
    val rwMask = Mux(doing_reset,
      ~(0.U(bankWidth.W)),
      btbUpdateMask).asBools
    VecInit(btb.readWrite(
      rwAddr,
      rwData,
      rwMask,
      btbReadValid || btbWriteValid,
      btbWriteValid
    ).map(_.asTypeOf(new uBTBEntry)))
  } else {
    VecInit(btb.read(s0_idx, s0_valid).map(_.asTypeOf(new uBTBEntry)))
  }
  val s1_req_rmeta_raw = if (singlePortedBtb) {
    val rwAddr = Mux(metaWriteValid, Mux(doing_reset, reset_idx, metaUpdateAddr), s0_idx)
    val rwData = Mux(doing_reset,
      VecInit(Seq.fill(bankWidth) { 0.U(btbMetaSz.W) }),
      metaUpdateData)
    val rwMask = Mux(doing_reset,
      ~(0.U(bankWidth.W)),
      metaUpdateMask).asBools
    VecInit(meta.readWrite(
      rwAddr,
      rwData,
      rwMask,
      metaReadValid || metaWriteValid,
      metaWriteValid
    ).map(_.asTypeOf(new uBTBMeta)))
  } else {
    VecInit(meta.read(s0_idx, s0_valid).map(_.asTypeOf(new uBTBMeta)))
  }
  // SRAM read data is unspecified when the port is idle.  Keep the response
  // from the last accepted read while the BPU output stage is stalled.
  val s1_read_response_valid = RegNext(
    s0_fire && btbReadValid && metaReadValid,
    false.B
  )
  val s1_req_rbtb_held = HoldUnless(
    s1_req_rbtb_raw,
    s1_read_response_valid,
    init = Some(0.U.asTypeOf(Vec(bankWidth, new uBTBEntry)))
  )
  val s1_req_rmeta_held = HoldUnless(
    s1_req_rmeta_raw,
    s1_read_response_valid,
    init = Some(0.U.asTypeOf(Vec(bankWidth, new uBTBMeta)))
  )
  // SyncReadMem does not define its output when read enable is low. Keep the
  // raw SRAM wires for inference, but never feed an invalid response window
  // into tag comparisons or metadata consumers.
  val s1_req_rbtb = Mux(
    s1_valid,
    s1_req_rbtb_held,
    0.U.asTypeOf(Vec(bankWidth, new uBTBEntry))
  )
  val s1_req_rmeta = Mux(
    s1_valid,
    s1_req_rmeta_held,
    0.U.asTypeOf(Vec(bankWidth, new uBTBMeta))
  )
  val s1_req_tag   = s1_idx >> log2Ceil(nSets)
  val s1_pc        = RegEnable(io.bpuReq.s0_vpc, s0_fire)

  // 按照取指块为粒度进行划分的
  // 如果命中了的话
  // ubtb命中
  // 匹配上，有效


  for (i <- 0 until bankWidth) {
      val hit = s1_valid && s1_req_rmeta(i).valid && s1_req_rmeta(i).is_cfi && s1_req_rmeta(i).is_br &&
        (s1_req_rmeta(i).tag === s1_req_tag) && !doing_reset
      io.bpuResp(i) := 0.U.asTypeOf(new BranchPrediction)
      io.bpuResp(i).stage := 1.U
      when (hit) {
        io.bpuResp(i).valid := true.B
        io.bpuResp(i).taken := s1_req_rmeta(i).ctr(1)
        io.bpuResp(i).is_br := true.B
        io.bpuResp(i).predicted_pc :=
          (s1_pc.asSInt + (i << 1).S + s1_req_rbtb(i).offset).asUInt
      }
  }

  // meta 在后续后用来训练分支预测器
  val predictMeta = Wire(new uBTBPredictMeta)
  for (w <- 0 until bankWidth) {
    predictMeta.ctrs(w) := s1_req_rmeta(w).ctr
  }
  val predictionMetaValue = if (singlePortedBtb) {
    predictMeta.asUInt
  } else {
    s1_req_rmeta.asTypeOf(io.meta)
  }
  io.meta := Mux(
    s1_valid && !doing_reset,
    predictionMetaValue,
    0.U(ssParams.bpuMaxMetaLength.W)
  )

  io.doing_reset := doing_reset

  val update_idx = io.update.bits.pc >> (log2Ceil(ssParams.fetchWidth) + 1)
  val update_meta_read = if (singlePortedBtb) {
    VecInit(Seq.fill(bankWidth)(0.U.asTypeOf(new uBTBMeta)))
  } else {
    VecInit(meta.read(update_idx, io.update.valid).map(_.asTypeOf(new uBTBMeta)))
  }

  val max_offset_value = (~(0.U)((offsetSz-1).W)).asSInt
  val min_offset_value = Cat(1.B, (0.U)((offsetSz-1).W)).asSInt
  val new_offset_value = (s1_update.bits.target.asSInt -
    (s1_update.bits.pc + (s1_update.bits.cfi_idx.bits << 1)).asSInt)

  // 更新的wbtb信号
  val s1_update_wbtb_data     = Wire(new uBTBEntry)
  s1_update_wbtb_data.offset := new_offset_value

  val s1_update_wbtb_meta     = Wire(Vec(bankWidth, new uBTBMeta))

  val s1_update_meta = Wire(new uBTBPredictMeta)
  if (singlePortedBtb) {
    val snapshotMeta = s1_update.bits.meta.asTypeOf(new uBTBPredictMeta)
    for (w <- 0 until bankWidth) {
      s1_update_meta.ctrs(w) := snapshotMeta.ctrs(w)
    }
  } else {
    for (w <- 0 until bankWidth) {
      s1_update_meta.ctrs(w) := update_meta_read(w).ctr
    }
  }

  // 更新meta 数据 ，在update的时候进行更新
  // 更新 tag , br 和 ctr
  for (w <- 0 until bankWidth) {

      // 所有的tag都是一样的
      s1_update_wbtb_meta(w).tag := s1_update.bits.pc >> (log2Ceil(nSets) + log2Ceil(ssParams.fetchWidth) + 1)
      s1_update_wbtb_meta(w).is_cfi := s1_update.bits.br_mask(w) ||
        (s1_update.bits.cfi_idx.valid &&
          (s1_update.bits.cfi_is_jal || s1_update.bits.cfi_is_jalr) &&
          s1_update.bits.cfi_idx.bits === w.U)
      s1_update_wbtb_meta(w).is_br := s1_update.bits.br_mask(w)
      s1_update_wbtb_meta(w).valid := s1_update_wbtb_meta(w).is_cfi

      // 跳转
      // 为什么 jal 要训练
      val was_taken =  (s1_update.bits.cfi_idx.valid && s1_update.bits.cfi_idx.bits === w.U &&
      (
        (s1_update.bits.cfi_is_br && s1_update.bits.cfi_taken) ||
        s1_update.bits.cfi_is_jal || s1_update.bits.cfi_is_jalr
      )
      )
      // meta 也是传递过去的
      val new_ctr = ctrUpdate(s1_update_meta.ctrs(w), was_taken)
      s1_update_wbtb_meta(w).ctr := new_ctr
  }

  val s1_update_idx = s1_update.bits.pc >> (log2Ceil(ssParams.fetchWidth) + 1)

  // 写掩码 
  // 只有有cfi_idx , cfi_idx.valid 
  // 只更新跳转的那个bank
  // btb ，btb 只更新那些跳转的
  // meta ,  btb meta 需要更新所有分支指令的预测器状态，无论是否taken
  val s1_update_wbtb_mask = (UIntToOH(s1_update.bits.cfi_idx.bits) &
    Fill(bankWidth, s1_update.bits.cfi_idx.valid && s1_update.valid && s1_update.bits.cfi_taken && s1_update.bits.is_commit_update))
  btbUpdateAddr := s1_update_idx
  btbUpdateData := VecInit(Seq.fill(bankWidth) { s1_update_wbtb_data.asUInt })
  btbUpdateMask := s1_update_wbtb_mask

  // 写meta的情况
  val s1_update_wmeta_mask = Fill(
    bankWidth,
    s1_update.valid && s1_update.bits.is_commit_update
  )
  metaUpdateAddr := s1_update_idx
  metaUpdateData := VecInit(s1_update_wbtb_meta.map(_.asUInt))
  metaUpdateMask := s1_update_wmeta_mask

  // 处理复位的情况
  if (!singlePortedBtb) {
    btb.write(
      Mux(doing_reset,
        reset_idx,
        s1_update_idx),
      Mux(doing_reset,
        VecInit(Seq.fill(bankWidth) { 0.U(btbEntrySz.W) }),
        VecInit(Seq.fill(bankWidth) { s1_update_wbtb_data.asUInt })),
      Mux(doing_reset,
        (~(0.U(bankWidth.W))),
        s1_update_wbtb_mask).asBools
    )
  }

  if (!singlePortedBtb) {
    meta.write(
      Mux(doing_reset,
        reset_idx,
        s1_update_idx),
      Mux(doing_reset,
        VecInit(Seq.fill(bankWidth) { 0.U(btbMetaSz.W) }),
        VecInit(s1_update_wbtb_meta.map(_.asUInt))),
      Mux(doing_reset,
        (~(0.U(bankWidth.W))),
        s1_update_wmeta_mask).asBools
    )
  }

  // 还有bypass逻辑没有写
  // 关于bypass , s0 发起读请求 ， s1 获得读的数据

  // s0 发起的写 ， s1 发起的写都需要bypass
  // s-1 发起的写也要bypass吗





}


object uBTB {
  def apply()(implicit p: Parameters): uBTB = {
    new uBTB(uBTBParams())
  }
}
