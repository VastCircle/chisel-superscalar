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

    // 当前预测请求应使用的推测历史。
    val predictionGHR = Output(UInt(ssParams.bpuGHRWidth.W))
    
    // 用于比较的历史值（用于覆盖预测逻辑）
    val compareGHR = Output(UInt(ssParams.bpuGHRWidth.W))
  })
  
  // 全局分支历史寄存器
  val ghr = RegInit(0.U(ssParams.bpuGHRWidth.W))
  
  // 推测GHR（用于覆盖预测比较）
  val specGHR = RegInit(0.U(ssParams.bpuGHRWidth.W))
  
  // 更新GHR的函数：根据分支指令数量和方向更新
  def updateGHR(oldGHR: UInt, update: GHRUpdate): UInt = {
    var nextGHR = oldGHR
    for (i <- 0 until ssParams.bankWidth) {
      val shifted = Cat(nextGHR(ssParams.bpuGHRWidth - 2, 0), update.takenBits(i))
      nextGHR = Mux(update.branchMask(i), shifted, nextGHR)
    }
    nextGHR
  }

  val speculativeNext = Wire(UInt(ssParams.bpuGHRWidth.W))
  speculativeNext := Mux(
    io.specUpdate.valid,
    updateGHR(specGHR, io.specUpdate.bits),
    specGHR
  )

  
  // 推测更新（预测时）
  when(io.specUpdate.valid) {
    specGHR := speculativeNext
  }
  
  // 非推测更新（指令提交后）
  when(io.commitUpdate.valid) {
    ghr := updateGHR(ghr, io.commitUpdate.bits)
  }
  
  // 恢复（重定向时）。这里只恢复推测历史，提交态历史由 commitUpdate 维护。
  when(io.restore.valid) {
    specGHR := io.restore.bits
  }
  
  io.currentGHR := ghr
  io.predictionGHR := Mux(io.restore.valid, io.restore.bits, speculativeNext)
  io.compareGHR := specGHR
}

/**
 * GHR更新信息
 */
class GHRUpdate(implicit p: Parameters) extends SSBundle {
  val brNum = UInt(log2Ceil(ssParams.bankWidth + 1).W)  // 分支指令数量（0到bankWidth）
  val branchMask = UInt(ssParams.bankWidth.W)           // 每个槽位是否包含条件分支
  val takenBits = UInt(ssParams.bankWidth.W)            // 每个分支的跳转方向（1=taken, 0=not taken）
}
