package superscalar.frontend

import chisel3._
import chisel3.util._
import superscalar._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._


case class uBTBParams(
  nSets: Int = 256,
  offsetSz: Int = 13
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
    val update = Flipped(Valid(new BranchPredictionUpdate))
    val bpuResp = Vec(ssParams.bankWidth, Valid(new BranchPrediction))

    val meta  = Output(UInt((ssParams.bankWidth * 2).W)) 
    val doing_reset = Output(Bool())  // 暴露复位状态

  })

  val bankWidth = ssParams.bankWidth
  val nSets         = params.nSets
  // uBTB的一个表项存放的是bankWidth个bank的meta和entry
  // tag的总位数, 1 是由于两字节对齐 ， fetchWidth 是 区分指令bankd的，Sets是区分哪个set , 剩下的作为tag
  val tagSz         = ssParams.vaddrBitsExtended - log2Ceil(nSets) - log2Ceil(ssParams.fetchWidth) - 1
  val offsetSz      = params.offsetSz
  val nWrBypassEntries = 2

  val btbMetaSz = tagSz + 2 + 1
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

  val s0_idx = io.bpuReq.s0_vpc >> (log2Ceil(ssParams.fetchWidth) + 1) // 其实就是移动了 fetchBytes , 按照取指块为粒度
  val s0_valid = io.bpuReq.s0_valid // 握手成功

  val s1_idx = RegNext(s0_idx)
  val s1_valid = RegNext(s0_valid)


  // 读取的btb和meta, 在第二个周期获取成功
  val s1_req_rbtb  = VecInit(btb.read(s0_idx , s0_valid).map(_.asTypeOf(new uBTBEntry)))
  val s1_req_rmeta = VecInit(meta.read(s0_idx, s0_valid).map(_.asTypeOf(new uBTBMeta)))
  val s1_req_tag   = s1_idx >> log2Ceil(nSets)
  val s1_pc        = RegNext(io.bpuReq.s0_vpc)

  // 按照取指块为粒度进行划分的
  // 如果命中了的话
  // ubtb命中
  // 匹配上，有效
  for (i <- 0 until bankWidth) {
      // tag 保存的都是一致的
      io.bpuResp(i).valid := Mux(s1_req_rmeta(i).tag === s1_req_tag && !doing_reset, true.B, false.B)
      io.bpuResp(i).bits.taken := (s1_req_rmeta(i).ctr(1) || !s1_req_rmeta(i).is_br)   // 是否跳转
      io.bpuResp(i).bits.is_br := s1_req_rmeta(i).is_br   // 是否是分支
      io.bpuResp(i).bits.is_jal := !s1_req_rmeta(i).is_br // 是否是jal
      io.bpuResp(i).bits.predicted_pc := (s1_pc.asSInt + (i << 1).S + s1_req_rbtb(i).offset).asUInt
  }

  // meta 在后续后用来训练分支预测器
  io.meta := s1_req_rmeta.asTypeOf(UInt((ssParams.bankWidth * 2).W))
  io.doing_reset := doing_reset

  val s1_update = RegNext(io.update)

  val max_offset_value = (~(0.U)((offsetSz-1).W)).asSInt
  val min_offset_value = Cat(1.B, (0.U)((offsetSz-1).W)).asSInt
  val new_offset_value = (s1_update.bits.target.asSInt -
    (s1_update.bits.pc + (s1_update.bits.cfi_idx.bits << 1)).asSInt)

  // 更新的wbtb信号
  val s1_update_wbtb_data     = Wire(new uBTBEntry)
  s1_update_wbtb_data.offset := new_offset_value

  val s1_update_wbtb_meta     = Wire(Vec(bankWidth, new uBTBMeta))

  val s1_update_meta = s1_update.bits.meta.asTypeOf(new uBTBPredictMeta)

  // 更新meta 数据 ，在update的时候进行更新
  // 更新 tag , br 和 ctr
  for (w <- 0 until bankWidth) {

      // 所有的tag都是一样的
      s1_update_wbtb_meta(w).tag := s1_update.bits.pc >> (log2Ceil(nSets) + log2Ceil(ssParams.fetchWidth) + 1)
      s1_update_wbtb_meta(w).is_br := s1_update.bits.br_mask(w)

      // 跳转
      // 为什么 jal 要训练
      val was_taken =  (s1_update.bits.cfi_idx.valid && s1_update.bits.cfi_idx.bits === w.U &&
      (
        (s1_update.bits.cfi_is_br && s1_update.bits.cfi_taken) ||
        s1_update.bits.cfi_is_jal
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

  // 写meta的情况
  val s1_update_wmeta_mask = ((s1_update_wbtb_mask | s1_update.bits.br_mask) &
    Fill(bankWidth, s1_update.valid && s1_update.bits.is_commit_update))

  // 处理复位的情况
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

  // 还有bypass逻辑没有写





}


object uBTB {
  def apply()(implicit p: Parameters): uBTB = {
    new uBTB(uBTBParams())
  }
}