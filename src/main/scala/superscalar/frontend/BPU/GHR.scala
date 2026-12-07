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
    val spec_update = Input(Valid(new GHRUpdate))

    // 非推测更新接口（指令提交后）
    val commit_update = Input(Valid(new GHRUpdate))

    // 恢复接口（重定向时）
    val restore = Input(Valid(UInt(ssParams.bpuGHRWidth.W)))

    // 当前GHR值
    val current_ghr = Output(UInt(ssParams.bpuGHRWidth.W))

    // 当前预测请求应使用的推测历史。
    val prediction_ghr = Output(UInt(ssParams.bpuGHRWidth.W))

    // 用于比较的历史值（用于覆盖预测逻辑）
    val compare_ghr = Output(UInt(ssParams.bpuGHRWidth.W))
  })

  // 全局分支历史寄存器
  val ghr = RegInit(0.U(ssParams.bpuGHRWidth.W))

  // 推测GHR（用于覆盖预测比较）
  val spec_ghr = RegInit(0.U(ssParams.bpuGHRWidth.W))

  // 更新GHR的函数：根据分支指令数量和方向更新
  def updateGHR(old_ghr: UInt, update: GHRUpdate): UInt = {
    var next_ghr = old_ghr
    for (i <- 0 until ssParams.bankWidth) {
      val shifted = Cat(next_ghr(ssParams.bpuGHRWidth - 2, 0), update.taken_bits(i))
      next_ghr = Mux(update.branch_mask(i), shifted, next_ghr)
    }
    next_ghr
  }

  val speculative_next = Wire(UInt(ssParams.bpuGHRWidth.W))
  speculative_next := Mux(
    io.spec_update.valid,
    updateGHR(spec_ghr, io.spec_update.bits),
    spec_ghr
  )


  // 推测更新（预测时）
  when(io.spec_update.valid) {
    spec_ghr := speculative_next
  }

  // 非推测更新（指令提交后）
  when(io.commit_update.valid) {
    ghr := updateGHR(ghr, io.commit_update.bits)
  }

  // 恢复（重定向时）。这里只恢复推测历史，提交态历史由 commitUpdate 维护。
  when(io.restore.valid) {
    spec_ghr := io.restore.bits
  }

  io.current_ghr := ghr
  io.prediction_ghr := Mux(io.restore.valid, io.restore.bits, speculative_next)
  io.compare_ghr := spec_ghr
}

/**
 * GHR更新信息
 */
class GHRUpdate(implicit p: Parameters) extends SSBundle {
  val br_num = UInt(log2Ceil(ssParams.bankWidth + 1).W)  // 分支指令数量（0到bankWidth）
  val branch_mask = UInt(ssParams.bankWidth.W)           // 每个槽位是否包含条件分支
  val taken_bits = UInt(ssParams.bankWidth.W)            // 每个分支的跳转方向（1=taken, 0=not taken）
}
