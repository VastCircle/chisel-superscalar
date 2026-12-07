package superscalar.backend.exu

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.backend.BackendParams
import superscalar.backend.decode.ImmGen
import freechips.rocketchip.rocket.ALU._
import scala.annotation.meta.param

/**
 * AluExu - ALU 执行单元
 *
 * 执行所有算术和逻辑运算指令，包括：
 * - 算术运算：ADD, SUB, ADDI, ADDW, SUBW, ADDIW
 * - 逻辑运算：AND, OR, XOR, ANDI, ORI, XORI
 * - 比较运算：SLT, SLTU, SLTI, SLTIU
 * - 移位运算：SLL, SRL, SRA, SLLI, SRLI, SRAI, SLLW, SRLW, SRAW
 *
 */
class AluUnit(implicit p: Parameters) extends SSModule
  with freechips.rocketchip.rocket.constants.ScalarOpConstants
{
  val io = IO(new ExuIO)

  val fu_type = WireInit(0.U.asTypeOf(io.fu_type))

  fu_type(FC_ALU) := true.B


  io.fu_type := fu_type



  // 符号位扩展
  def sext (x: UInt, length: Int): UInt = {
    if (x.getWidth == length) return x
    else return Cat(Fill(length-x.getWidth, x(x.getWidth-1)), x)
  }


  // ========== 输入信号 ==========
  val valid = io.req.valid
  val uop = io.req.bits.uop
  val rs1_data = io.req.bits.prs1_data
  val rs2_data = io.req.bits.prs2_data

  // ========== 立即数解码 (Task 2.2) ==========
  val imm = ImmGen(uop.imm_packed, uop.imm_sel)

  val op1_data = MuxLookup(uop.op1_sel, 0.U)(Seq(
    OP1_RS1    -> rs1_data
    // OP1_RS1SHL  -> op1_shl // 指令指令先不管
  ))

  val op2_data = MuxLookup(uop.op2_sel, 0.U)(Seq(
    OP2_IMM  -> sext(imm, ssParams.xlen),
    OP2_RS2  -> rs2_data
  ))

  // ========== ALU 计算逻辑 ==========
  // 简化的 ALU 实现，避免依赖 RocketChip 的 TileKey 配置
  val alu = Module(new ALU())

  alu.io.in1 := op1_data
  alu.io.in2 := op2_data
  alu.io.fn := uop.fcn_op
  alu.io.dw := uop.fcn_dw


  io.write_back.valid := io.req.valid
  io.write_back.bits.uop := uop
  io.write_back.bits.data := alu.io.out

  io.write_back.bits.redirect <> DontCare

  io.write_back.bits.rob_ptr := uop.rob_ptr

  io.write_back.bits.pdest := uop.pdst
  io.write_back.bits.exception := false.B  // ALU 不产生异常
  io.write_back.bits.rf_wen := uop.dst_rtype =/= RT_X
  io.write_back.bits.exception_vec := 0.U
  io.write_back.bits.mem_addr := 0.U
  io.write_back.bits.is_mmio := false.B
  io.write_back.bits.sfence := 0.U.asTypeOf(io.write_back.bits.sfence)



  // io.writeBack.bits.redirect := false.B
  // io.writeBack.bits.redirect_pc := 0.U
  io.write_back.bits.debug_pc := uop.pc


  // flush 信号处理
  // 当 flush 信号有效时，取消所有输出


  // 输入握手信号
  io.req.ready := true.B  // ALU 总是 ready（单周期执行）
}
