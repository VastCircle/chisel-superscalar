package superscalar.frontend.BPU

import chisel3._
import chisel3.util._
import superscalar._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.frontend.BPU.{BranchPredictionUpdate, BranchPrediction}

import chisel3.util.random._


// L1 BTB 参数（可根据需要调整容量/路数）
case class L1BTBParams(
  nSets: Int = 256,
  nWays: Int = 2,
  offsetSz: Int = 13
)

// s0 阶段 （ 请求/索引计算阶段）
// s1阶段  （匹配/命中检测阶段）
// s2阶段  （输出返回的结果）
// s3阶段  （继续输出结果）



/**
 * L1BTB - Level-1 Branch Target Buffer
 *
 * 作为 uBTB 之后的更大 BTB，用于提高命中率。
 * 核心结构基于原来的 rBTB，实现两级流水：
 * - S0：接收请求，计算索引并发起对 meta / btb 的读
 * - S1：根据读出结果做 tag 匹配，生成预测结果（方向 + 目标地址）
 *
 * 注意：这里内部不感知 BPU 的全局 stageFire / flush，由外层 Wrapper 适配为 BasePredictor。
 */
class L1BTB(params: L1BTBParams)(implicit p: Parameters) extends SSModule {
  val io = IO(new Bundle {
    // 预测请求
    val bpuReq = new Bundle {
      val s0_valid = Input(Bool())
      val s0_vpc = Input(UInt(ssParams.vaddrBitsExtended.W))
    }
    val update = Flipped(Valid(new BranchPredictionUpdate))
    val bpuResp = Vec(ssParams.bankWidth, new BranchPrediction)

    val meta  = Output(UInt((ssParams.bankWidth * 2).W)) 
    val doing_reset = Output(Bool())

    val stageFire = Input(Vec(3, Bool()))  // 只有 stageFire(0) 有效

  })

  val bankWidth = ssParams.bankWidth
  val nSets         = params.nSets
  val nWays         = params.nWays
  // 一个表项存放的是 bankWidth 个 bank 的 meta 和 entry
  // tag 的总位数: 1 是由于两字节对齐, fetchWidth 区分 bank, nSets 区分 set, 剩下作为 tag
  val tagSz         = ssParams.vaddrBitsExtended - log2Ceil(nSets) - log2Ceil(ssParams.fetchWidth) - 1
  val offsetSz      = params.offsetSz
  val nWrBypassEntries = 2

  val btbMetaSz = tagSz + 2 + 1
  val btbEntrySz = offsetSz 

 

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
  // btb 存放的数据
  class L1BTBEntry extends Bundle {
    val offset = SInt(params.offsetSz.W)
  }

  class L1BTBMeta extends Bundle {
    val valid = Bool()     // 表项是否已经被初始化/写入
    val is_cfi = Bool()   // 是否是控制流指令
    val is_br = Bool()   // 是否是分支指令
    val tag = UInt(tagSz.W)
  }

  class Meta extends Bundle {
    val way   = UInt(log2Ceil(nWays).W)  // 命中的路号
  }


  // 复位逻辑
  val doing_reset = RegInit(true.B)
  val reset_idx   = RegInit(0.U(log2Ceil(nSets).W))
  reset_idx := reset_idx + doing_reset
  when (reset_idx === (nSets-1).U) { doing_reset := false.B }

  io.doing_reset := doing_reset

  val meta = Seq.fill(nWays) { SyncReadMem(nSets, Vec(bankWidth, UInt(btbMetaSz.W))) }
  val btb = Seq.fill(nWays) { SyncReadMem(nSets, Vec(bankWidth, UInt(btbEntrySz.W))) }


  val s0_idx = io.bpuReq.s0_vpc >> (log2Ceil(ssParams.fetchWidth) + 1) // 其实就是移动了 fetchBytes , 按照取指块为粒度
  val s0_valid = io.bpuReq.s0_valid && !doing_reset // 握手成功

  // The L1 BTB payload is a 1R1W candidate in SRAM mode.  A committed
  // training write owns the port for that cycle; the corresponding
  // prediction response is invalidated rather than reading an undefined
  // value from a single-port macro.
  private val singlePortedBtb = ssParams.storageType.isSram
  val s1_update = RegNext(io.update)
  val s1_update_meta = s1_update.bits.meta.asTypeOf(new Meta)
  val btbUpdateValid = s1_update.valid
  val btbUpdateWay = s1_update_meta.way
  val btbUpdateAddr = WireDefault(0.U(s0_idx.getWidth.W))
  val btbUpdateData = WireDefault(0.U.asTypeOf(Vec(bankWidth, UInt(btbEntrySz.W))))
  val btbUpdateMask = WireDefault(0.U(bankWidth.W))
  val metaUpdateAddr = WireDefault(0.U(s0_idx.getWidth.W))
  val metaUpdateData = WireDefault(0.U.asTypeOf(Vec(bankWidth, UInt(btbMetaSz.W))))
  val metaUpdateMask = WireDefault(0.U(bankWidth.W))

  val s0_fire = io.stageFire(0)
  val s1_fire = io.stageFire(1)
  val s2_fire = io.stageFire(2)


  val s1_idx = RegEnable(s0_idx, 0.U(s0_idx.getWidth.W), s0_fire)
  val s1_pc  = RegEnable(io.bpuReq.s0_vpc, 0.U(ssParams.vaddrBitsExtended.W), s0_fire)
  val s1_valid = RegInit(false.B)
  when (s0_fire) {
    s1_valid := (if (singlePortedBtb) s0_valid && !btbUpdateValid else s0_valid)
  }.otherwise {
    // A disabled SyncReadMem read has no defined output in VCS.
    s1_valid := false.B
  }


  // 读取的 btb 和 meta, 在第二个周期获取成功
  val s1_req_rbtb_raw  = VecInit(btb.zipWithIndex.map { case (w, index) =>
    if (singlePortedBtb) {
      val writeThisWay = doing_reset || (btbUpdateValid && btbUpdateWay === index.U)
      val rwAddr = Mux(writeThisWay, Mux(doing_reset, reset_idx, btbUpdateAddr), s0_idx)
      val rwData = Mux(doing_reset,
        0.U.asTypeOf(Vec(bankWidth, UInt(btbEntrySz.W))),
        btbUpdateData)
      val rwMask = Mux(doing_reset, Fill(bankWidth, 1.U(1.W)), btbUpdateMask).asBools
      w.readWrite(
        rwAddr,
        rwData,
        rwMask,
        writeThisWay || (s0_fire && !doing_reset && !btbUpdateValid),
        writeThisWay
      ).asTypeOf(Vec(bankWidth, new L1BTBEntry))
    } else {
      w.read(s0_idx, s0_fire).asTypeOf(Vec(bankWidth, new L1BTBEntry))
    }
  })
  val s1_req_rmeta_raw = VecInit(meta.zipWithIndex.map { case (w, index) =>
    if (singlePortedBtb) {
      val writeThisWay = doing_reset || (btbUpdateValid && btbUpdateWay === index.U)
      val rwAddr = Mux(writeThisWay, Mux(doing_reset, reset_idx, metaUpdateAddr), s0_idx)
      val rwData = Mux(doing_reset,
        0.U.asTypeOf(Vec(bankWidth, UInt(btbMetaSz.W))),
        metaUpdateData)
      val rwMask = Mux(doing_reset, Fill(bankWidth, 1.U(1.W)), metaUpdateMask).asBools
      w.readWrite(
        rwAddr,
        rwData,
        rwMask,
        writeThisWay || (s0_fire && !doing_reset && !btbUpdateValid),
        writeThisWay
      ).asTypeOf(Vec(bankWidth, new L1BTBMeta))
    } else {
      w.read(s0_idx, s0_fire).asTypeOf(Vec(bankWidth, new L1BTBMeta))
    }
  })
  // Mask the unspecified SyncReadMem output outside the valid response
  // window. This preserves SRAM inference while making comparison and
  // replacement logic deterministic in four-state simulation.
  val s1_req_rbtb = Mux(
    s1_valid,
    s1_req_rbtb_raw,
    0.U.asTypeOf(Vec(nWays, Vec(bankWidth, new L1BTBEntry)))
  )
  val s1_req_rmeta = Mux(
    s1_valid,
    s1_req_rmeta_raw,
    0.U.asTypeOf(Vec(nWays, Vec(bankWidth, new L1BTBMeta)))
  )
  val s1_req_tag   = s1_idx >> log2Ceil(nSets)


  val s1_hit_way_masks = s1_req_rmeta.map (w => w.map (meta =>
    meta.valid && meta.tag === s1_req_tag && s1_valid && !doing_reset
  ).reduce (_ || _))

  val s1_hit = s1_hit_way_masks.reduce(_ || _)
  val s1_hit_meta = Mux1H(s1_hit_way_masks, s1_req_rmeta)
  val s1_hit_btb  = Mux1H(s1_hit_way_masks, s1_req_rbtb)

  val s2_valid = RegInit(false.B)
  val s2_hit = RegEnable(s1_hit && s1_valid, false.B, s1_fire)
  when (s1_fire) {
    s2_valid := s1_valid
  }.otherwise {
    s2_valid := false.B
  }
  val s2_hit_meta = RegEnable(s1_hit_meta, s1_fire)
  val s2_hit_btb  = RegEnable(s1_hit_btb, s1_fire)
  val s2_pc       = RegEnable(s1_pc, s1_fire)


  val reply_way = LFSR(16,s1_fire)(log2Ceil(nWays)-1,0)

  val s1_meta = Wire(new Meta)
  s1_meta.way := Mux(s1_hit,  OHToUInt(s1_hit_way_masks),reply_way)

  val s2_meta = RegEnable(s1_meta, s1_fire)

  

  // 按照取指块为粒度进行划分
  // 命中时输出预测结果
  for (i <- 0 until bankWidth) {
      val hit = s2_valid && s2_hit && s2_hit_meta(i).valid &&
        s2_hit_meta(i).is_cfi && s2_hit_meta(i).is_br && !doing_reset
      io.bpuResp(i) := 0.U.asTypeOf(new BranchPrediction)
      io.bpuResp(i).stage := 2.U
      when (hit) {
        io.bpuResp(i).valid := true.B
        io.bpuResp(i).is_br := true.B
        io.bpuResp(i).predicted_pc :=
          (s2_pc.asSInt + (i << 1).S + s2_hit_btb(i).offset).asUInt
      }
  }

  // meta 在后续用来训练分支预测器
  io.meta := Mux(
    s2_valid && s2_hit,
    s2_meta.asTypeOf(UInt(ssParams.bpuMaxMetaLength.W)),
    0.U(ssParams.bpuMaxMetaLength.W)
  )


  val max_offset_value = (~(0.U)((offsetSz-1).W)).asSInt
  val min_offset_value = Cat(1.B, (0.U)((offsetSz-1).W)).asSInt
  val new_offset_value = (s1_update.bits.target.asSInt -
    (s1_update.bits.pc + (s1_update.bits.cfi_idx.bits << 1)).asSInt)

  // 更新的 wbtb 信号
  val s1_update_wbtb_data     = Wire(new L1BTBEntry)
  s1_update_wbtb_data.offset := new_offset_value

  val s1_update_wbtb_meta     = Wire(Vec(bankWidth, new L1BTBMeta))


  val s1_update_way = s1_update_meta.way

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

  }

  val s1_update_idx = s1_update.bits.pc >> (log2Ceil(ssParams.fetchWidth) + 1)

  btbUpdateAddr := s1_update_idx
  btbUpdateData := VecInit(Seq.fill(bankWidth) { s1_update_wbtb_data.asUInt })
  metaUpdateAddr := s1_update_idx
  metaUpdateData := VecInit(s1_update_wbtb_meta.map(_.asUInt))

  // 写掩码:
  //  - btb：只更新实际发生跳转的那个 bank
  //  - meta：更新所有分支指令的预测器状态，无论是否 taken
  val s1_update_wbtb_mask = (UIntToOH(s1_update.bits.cfi_idx.bits) &
    Fill(bankWidth, s1_update.bits.cfi_idx.valid && s1_update.valid && s1_update.bits.cfi_taken && s1_update.bits.is_commit_update))
  btbUpdateMask := s1_update_wbtb_mask

  // 写meta的情况
  val s1_update_cfi_mask = s1_update.bits.br_mask |
    (UIntToOH(s1_update.bits.cfi_idx.bits) &
      Fill(bankWidth, s1_update.bits.cfi_idx.valid &&
        (s1_update.bits.cfi_is_jal || s1_update.bits.cfi_is_jalr)))

  // Rebuild the whole metadata row on every committed CFI update so an
  // entry replacement cannot retain a stale CFI in another bank.
  val s1_update_wmeta_mask = Fill(
    bankWidth,
    s1_update.valid && s1_update.bits.is_commit_update
  )
  metaUpdateMask := s1_update_wmeta_mask

  val s1_update_way_mask = UIntToOH(s1_update_meta.way) 
  // 处理复位的情况
  if (!singlePortedBtb) {
    btb.zipWithIndex.foreach{case (w, index) =>
      // Do not let the unspecified payload of an invalid update select a way.
      // This keeps SRAM write enables deterministic under VCS random init.
      when (doing_reset || (s1_update.valid && index.U === s1_update_way)) {
        w.write(
        Mux(doing_reset,
          reset_idx,
          s1_update_idx),
        Mux(doing_reset,
          VecInit(Seq.fill(bankWidth) { 0.U(btbEntrySz.W) }),
          VecInit(Seq.fill(bankWidth) { s1_update_wbtb_data.asUInt })),
        Mux(doing_reset,
          (~(0.U(bankWidth.W))),
          s1_update_wbtb_mask).asBools
      )}}
  }


  if (!singlePortedBtb) {
    meta.zipWithIndex.foreach{case (w, index) =>
      when (doing_reset || (s1_update.valid && index.U === s1_update_way)) {
        w.write(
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
    }
  }


}


object L1BTB {
  def apply()(implicit p: Parameters): L1BTB = {
    new L1BTB(L1BTBParams())
  }
}
