package superscalar.frontend.BPU

import chisel3._
import chisel3.util._
import superscalar._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._

/**
 * GHR - Global History Register
 * 
 * 全局分支历史寄存器，用于存储条件分支指令的执行结果序列
 * 
 */
class GHR(implicit p: Parameters) extends SSModule {
  val io = IO(new Bundle {
    // 推测更新接口
    val specUpdate = Input(Valid(new GHRUpdate))
    
    // 非推测更新接口（指令提交后）
    val commitUpdate = Input(Valid(new GHRUpdate))
    
    // 恢复接口（重定向时）
    val restore = Input(Valid(UInt(ssParams.bpuGHRWidth.W)))
    
    // 当前GHR值
    val currentGHR = Output(UInt(ssParams.bpuGHRWidth.W))
    
    // 用于比较的历史值（用于覆盖预测逻辑）
    val compareGHR = Output(UInt(ssParams.bpuGHRWidth.W))
  })
  
  // 全局分支历史寄存器
  val ghr = RegInit(0.U(ssParams.bpuGHRWidth.W))
  
  // 推测GHR（用于覆盖预测比较）
  val specGHR = RegInit(0.U(ssParams.bpuGHRWidth.W))
  
  // 更新GHR的函数：根据分支指令数量和方向更新
  def updateGHR(oldGHR: UInt, update: GHRUpdate): UInt = {
    val newGHR = Wire(UInt(ssParams.bpuGHRWidth.W))
    // 左移，移入新的分支历史位
    // update.brNum表示分支指令数量，update.takenBits表示每个分支的跳转方向
    val shiftAmount = update.brNum
    val takenBits = update.takenBits
    
    // 将takenBits左移到正确位置，然后与左移后的GHR合并
    newGHR := (oldGHR << shiftAmount) | takenBits
    newGHR
  }

  
  // 推测更新（预测时）
  when(io.specUpdate.valid) {
    specGHR := updateGHR(ghr, io.specUpdate.bits)
  }
  
  // 非推测更新（指令提交后）
  when(io.commitUpdate.valid) {
    ghr := updateGHR(ghr, io.commitUpdate.bits)
    // 提交后，推测GHR也应该更新
    specGHR := ghr
  }
  
  // 恢复（重定向时）
  when(io.restore.valid) {
    ghr := io.restore.bits
    specGHR := io.restore.bits
  }
  
  io.currentGHR := ghr
  io.compareGHR := specGHR
}

/**
 * GHR更新信息
 */
class GHRUpdate(implicit p: Parameters) extends SSBundle {
  val brNum = UInt(log2Ceil(ssParams.bankWidth + 1).W)  // 分支指令数量（0到bankWidth）
  val takenBits = UInt(ssParams.bankWidth.W)            // 每个分支的跳转方向（1=taken, 0=not taken）
}
