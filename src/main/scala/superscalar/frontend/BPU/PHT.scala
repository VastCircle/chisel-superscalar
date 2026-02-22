package superscalar.frontend.BPU

import chisel3._
import chisel3.util._
import superscalar._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._

/**
 * PHT - Pattern History Table
 * 
 * 模式历史表，结合局部历史和全局历史进行预测
 * 
 * 延迟：3周期
 * - Stage 0: 计算索引（PC + 局部历史 + 全局历史）
 * - Stage 1: 读取PHT表项
 * - Stage 2: 处理表项
 * - Stage 3: 输出预测结果
 */
class PHT(implicit p: Parameters) extends SSModule {
  val io = IO(new Bundle {
    // 预测请求
    val req = Input(Valid(new PHTReq))
    
    // 预测响应（3周期延迟）
    val resp = Output(Valid(new PHTResp))
    
    // 更新接口
    val update = Input(Valid(new PHTUpdate))

    // 来自 BPU 的流水线节拍控制（参考 XiangShan 的 fire 风格）：
    // - s0_fire：Stage 0 -> Stage 1（计算索引 / 读取 LHT）的推进
    // - s1_fire：Stage 1 -> Stage 2（读取 PHT / 处理表项）的推进
    // - s2_fire：Stage 2 -> Stage 3（形成最终预测）的推进
    val stageFire = Input(Vec(3, Bool()))

    // redirect/flush：来自 BPU 的统一冲刷信号，用于清空本地 valid
    val flush = Input(Bool())
  })
  
  val phtSize = ssParams.bpuPHTSize
  val indexWidth = log2Ceil(phtSize)
  val localHistoryWidth = 10  // 局部历史宽度
  
  // PHT表：2位饱和计数器
  val pht = SyncReadMem(phtSize, UInt(2.W))
  
  // 局部历史表（LHT）：为每个PC存储局部历史
  val lhtSize = 512
  val lht = SyncReadMem(lhtSize, UInt(localHistoryWidth.W))
  
  // 饱和计数器更新函数
  def ctrUpdate(v: UInt, taken: Bool): UInt = {
    val old_ctr_sat_taken  = v === 3.U
    val old_ctr_sat_ntaken = v === 0.U
    Mux(old_ctr_sat_taken  &&  taken, 3.U,
      Mux(old_ctr_sat_ntaken && !taken, 0.U,
      Mux(taken, v + 1.U, v - 1.U)))
  }
  
  // Stage 0: 计算索引
  val s0_pc = io.req.bits.pc
  val s0_ghr = io.req.bits.ghr
  val s0_valid = io.req.valid

  val s0_fire = io.stageFire(0)
  val s1_fire = io.stageFire(1)
  val s2_fire = io.stageFire(2)
  
  // 读取局部历史
  val s0_lht_index = s0_pc(log2Ceil(lhtSize) + 1, 2)
  val s0_local_history = lht.read(s0_lht_index, s0_valid)
  
  // 为避免位宽越界，局部历史折叠宽度取 indexWidth 和 localHistoryWidth 中的较小值
  val localFoldWidth = math.min(indexWidth, localHistoryWidth)

  // 计算PHT索引：PC + 局部历史 + 全局历史（折叠后）异或
  val s0_ghr_folded   = s0_ghr(indexWidth-1, 0)                 // 使用GHR的低位
  val s0_local_folded = s0_local_history(localFoldWidth-1, 0)   // 使用局部历史的低位（裁剪）
  val s0_pc_folded    = s0_pc(indexWidth-1, 0)                  // PC的低位
  val s0_index = s0_pc_folded ^ s0_local_folded ^ s0_ghr_folded
  
  // Stage 1: 读取PHT（受 s0_fire 控制）
  val s1_index = RegEnable(s0_index, s0_fire)
  val s1_valid = RegInit(false.B)
  val s1_pc = RegEnable(s0_pc, s0_fire)
  val s1_ghr = RegEnable(s0_ghr, s0_fire)
  val s1_local_history = RegEnable(s0_local_history, s0_fire)
  val s1_lht_index = RegEnable(s0_lht_index, s0_fire)

  when (io.flush) {
    s1_valid := false.B
  }.elsewhen (s0_fire) {
    s1_valid := s0_valid
  }
  
  val s1_pht_entry = pht.read(s0_index, s0_valid)
  
  // Stage 2: 处理（受 s1_fire 控制）
  val s2_pht_entry = RegEnable(s1_pht_entry, s1_fire)
  val s2_valid = RegInit(false.B)
  val s2_pc = RegEnable(s1_pc, s1_fire)
  val s2_ghr = RegEnable(s1_ghr, s1_fire)
  val s2_local_history = RegEnable(s1_local_history, s1_fire)
  val s2_lht_index = RegEnable(s1_lht_index, s1_fire)

  when (io.flush) {
    s2_valid := false.B
  }.elsewhen (s1_fire) {
    s2_valid := s1_valid
  }
  
  // Stage 3: 输出预测结果（受 s2_fire 控制）
  val s3_pht_entry = RegEnable(s2_pht_entry, s2_fire)
  val s3_valid = RegInit(false.B)
  val s3_pc = RegEnable(s2_pc, s2_fire)
  val s3_ghr = RegEnable(s2_ghr, s2_fire)

  when (io.flush) {
    s3_valid := false.B
  }.elsewhen (s2_fire) {
    s3_valid := s2_valid
  }
  
  // 预测方向：2位饱和计数器的高位决定（>=2表示taken）
  val predicted_taken = s3_pht_entry(1)
  
  io.resp.valid := s3_valid
  io.resp.bits.taken := predicted_taken
  io.resp.bits.pc := s3_pc
  io.resp.bits.ghr := s3_ghr
  
  // 更新逻辑
  val update = io.update
  when(update.valid) {
    // 更新局部历史
    val update_lht_index = update.bits.pc(log2Ceil(lhtSize) + 1, 2)
    val old_local_history = lht.read(update_lht_index)
    val new_local_history = (old_local_history << 1) | update.bits.taken
    lht.write(update_lht_index, new_local_history)
    
    // 更新PHT：同样使用 localFoldWidth 避免越界
    val update_local_history = new_local_history(localFoldWidth-1, 0)
    val update_ghr_folded = update.bits.ghr(indexWidth-1, 0)
    val update_pc_folded = update.bits.pc(indexWidth-1, 0)
    val update_index = update_pc_folded ^ update_local_history ^ update_ghr_folded
    
    val old_ctr = pht.read(update_index)
    val new_ctr = ctrUpdate(old_ctr, update.bits.taken)
    pht.write(update_index, new_ctr)
  }
}

/**
 * PHT预测请求
 */
class PHTReq(implicit p: Parameters) extends SSBundle {
  val pc = UInt(ssParams.vaddrBitsExtended.W)
  val ghr = UInt(ssParams.bpuGHRWidth.W)
}

/**
 * PHT预测响应
 */
class PHTResp(implicit p: Parameters) extends SSBundle {
  val taken = Bool()
  val pc = UInt(ssParams.vaddrBitsExtended.W)
  val ghr = UInt(ssParams.bpuGHRWidth.W)
}

/**
 * PHT更新信息
 */
class PHTUpdate(implicit p: Parameters) extends SSBundle {
  val pc = UInt(ssParams.vaddrBitsExtended.W)
  val ghr = UInt(ssParams.bpuGHRWidth.W)
  val taken = Bool()
}
