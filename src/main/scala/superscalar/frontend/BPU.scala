package superscalar.frontend

import chisel3._
import chisel3.util._
import superscalar._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._

class BranchPrediction(implicit p: Parameters) extends SSBundle()(p)
{
  val taken           = Bool()  // 
  val is_br           = Bool()
  val is_jal          = Bool()
  val predicted_pc    = UInt(ssParams.vaddrBitsExtended.W)
}

class BranchPredictionUpdate(implicit p: Parameters) extends SSBundle()(p)
{
  val pc = UInt(ssParams.vaddrBitsExtended.W)  // 取指块的起始pc
  val target = UInt(ssParams.vaddrBitsExtended.W)  // 目标pc

  val br_mask          = UInt(ssParams.bankWidth.W)
  val cfi_idx          = Valid(UInt(log2Ceil(ssParams.bankWidth).W))
  val cfi_taken        = Bool()
  val cfi_mispredicted = Bool()

  val cfi_is_br        = Bool()  // 条件分支指令
  val cfi_is_jal       = Bool()
  val cfi_is_jalr      = Bool()
  val meta             = UInt((ssParams.bankWidth * 2).W)  // 现在只有一个ubtb,一周期的分支预测器

  val is_commit_update = Bool()

}

/**
 * BPU - Branch Prediction Unit
 * 
 * 独立的分支预测单元，不断产生预测结果并发送到 FTQ
 * 
 * 特点：
 * 1. 与取指解耦，可以提前多个周期预测
 * 2. 支持多种预测器组合（BHT, BTB, RAS）
 * 3. 支持预测更新（训练）
 *  btb 目前先一周期预测
 */
class BPU(implicit p: Parameters) extends SSModule {
  val io = IO(new Bundle {
    

    val fromFtq = Flipped(new FtqToBpuIO)
    val toFtq = Decoupled(new BPUtoFTQBundle())

    // 初始 PC
    val initPC = Input(UInt(ssParams.vaddrBitsExtended.W))
    val start = Input(Bool())

  })


  def bankAlign(addr: UInt) = ~(~addr | (2 * ssParams.bankWidth-1).U)

  def nextFetch(addr:UInt) = {
    bankAlign(addr) + (2 * ssParams.bankWidth).U
  }

  def fetchMask(addr: UInt) = {
    // 其实就是选出当前的pc 是第几个bank的
    val idx = addr(
      log2Ceil(ssParams.bankWidth) + log2Ceil(ssParams.coreInstBytes) - 1,
      log2Ceil(ssParams.coreInstBytes)
    )
    ((1 << ssParams.fetchWidth)-1).U << idx
  }

  val currentPC = RegInit(0x80000000L.U(ssParams.vaddrBitsExtended.W))
  // val running = RegInit(false.B)
  // 例化了uBTB模块
  // 
  val uBtb = Module(uBTB())
  // Btb 的输入是按照bankWidth 对齐的 ，也就是按照预测块进行对齐的
  // 输入valid 信号, 现在认为分支预测器总是是ready的, 只要ftq有空间，就可以继续进行预测
  // 只有在uBTB复位完成后才开始预测
  uBtb.io.bpuReq.s0_valid := io.toFtq.ready 
  uBtb.io.bpuReq.s0_vpc := currentPC

  uBtb.io.update.valid := io.fromFtq.redirect.valid
  uBtb.io.update.bits <> DontCare  // TODO:这里需要改一下的
  

  val mask = fetchMask(currentPC)
  val predect_targets = uBtb.io.bpuResp.map(_.bits.predicted_pc)
  // 分支预测认为是需要跳转的
  val redirects = (0 until ssParams.bankWidth).map { i =>
    mask(i) && uBtb.io.bpuResp(i).bits.taken && uBtb.io.bpuResp(i).valid
  }

  // 选出对应的fetch_pc
  val predicted_target = Mux1H(redirects, predect_targets)

  // 构造完整的 FTQ Entry
  // 需要等待btb返回结果吧

  val toftq = Wire(new BPUtoFTQBundle())

  io.toFtq.valid := io.toFtq.ready && !uBtb.io.doing_reset  // 只有在uBTB复位完成后才输出有效预测

  // 直接先在这里解析吧
  toftq.startPC := currentPC
  toftq.fallThroughPC := nextFetch(currentPC)

  toftq.fetchMask := mask

  toftq.cfi_idx.bits := PriorityEncoder(redirects)

  toftq.cfi_idx.valid := redirects.reduce(_||_) // 是否跳转

  io.toFtq.bits := toftq

  // 更新 PC
  // 只有在uBTB复位完成且FTQ ready时才更新PC
  when(io.fromFtq.redirect.valid) {
    currentPC := io.fromFtq.redirect.bits.target // 从目标地址重新取指
  }
  when(io.toFtq.ready && !uBtb.io.doing_reset) {
    currentPC := Mux(redirects.reduce(_||_), predicted_target, nextFetch(currentPC))
  }.otherwise {
    currentPC := currentPC
  }
    
  

}



