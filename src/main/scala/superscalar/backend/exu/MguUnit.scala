package superscalar.backend.exu

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.backend.BackendParams
import superscalar.backend.BackendBundles.ExuOutBundle
import superscalar.backend.decode.ImmGen
import freechips.rocketchip.rocket.ALU._
import freechips.rocketchip.rocket.constants.ScalarOpConstants

class MguUnit(implicit p: Parameters) extends SSModule
  with ScalarOpConstants
{
  val io = IO(new MguExuIO)
  val debug = IO(Output(new MguDebugSignals))


  val fu_type = WireInit(0.U.asTypeOf(io.fu_type))
  fu_type(FC_MUL) := true.B
  fu_type(FC_DIV) := true.B
  io.fu_type := fu_type

  val xLen = ssParams.xlen

  // 辅助函数：符号扩展
  def signExt(value: UInt, fromBits: Int, toBits: Int): UInt = {
    if (fromBits == toBits) value
    else Cat(Fill(toBits - fromBits, value(fromBits - 1)), value)
  }

  def zeroExt(value: UInt, fromBits: Int, toBits: Int): UInt = {
    if (fromBits == toBits) value
    else Cat(0.U((toBits - fromBits).W), value(fromBits - 1, 0))
  }

  def wordResult(value: UInt, is_word_op: Bool): UInt = {
    Mux(is_word_op, signExt(value(31, 0), 32, xLen), value)
  }

  // ========== 1. 输入信号与操作数预处理 ==========
  val uop = io.req.bits.uop
  val rs1_data = io.req.bits.prs1_data
  val rs2_data = io.req.bits.prs2_data

  val imm = ImmGen(uop.imm_packed, uop.imm_sel)

  val op1_raw = MuxLookup(uop.op1_sel, 0.U)(Seq(
    OP1_RS1 -> rs1_data
  ))

  val op2_raw = MuxLookup(uop.op2_sel, 0.U)(Seq(
    OP2_IMM -> signExt(imm, 32, xLen), // 立即数默认做符号扩展
    OP2_RS2 -> rs2_data
  ))

  val is_mul = uop.fu_code(FC_MUL)
  val is_div = uop.fu_code(FC_DIV)
  val is_word = uop.fcn_dw === DW_32 // 判断是否为 32位 字指令
  val is_unsigned_word_div = is_div && is_word && ((uop.fcn_op === FN_DIVU) || (uop.fcn_op === FN_REMU))

  val op1_data = Mux(is_word, Mux(is_unsigned_word_div, zeroExt(op1_raw(31, 0), 32, xLen), signExt(op1_raw(31, 0), 32, xLen)), op1_raw)
  val op2_data = Mux(is_word, Mux(is_unsigned_word_div, zeroExt(op2_raw(31, 0), 32, xLen), signExt(op2_raw(31, 0), 32, xLen)), op2_raw)

  // ========== 2. 乘除法运算单元例化 ==========
  val mul = Module(new BoothMul3Stage(width = xLen))
  val div = Module(new SRT16Divider(width = xLen))
  val wb_arbiter = Module(new Arbiter(new ExuOutBundle, 3))

  val is_zero = (op2_data === 0.U) && is_div

  val div_flush = io.redirect.valid && uop.rob_ptr.needFlush(io.redirect)

  // The divider input is a real Decoupled handshake.  In particular, do
  // not treat `in.valid` (or a completed output) as input capacity: the
  // divider cannot accept a new request while it is in sIter/sDone.
  val div_req_valid = io.req.valid && is_div && !is_zero && !div_flush

  // ========== 3. 乘法器控制逻辑 (3级流水线追踪) ==========
  // 确定乘法符号
  val mul_a_signed = Mux(is_word, true.B, uop.fcn_op =/= FN_MULHU)
  val mul_b_signed = Mux(is_word, true.B, (uop.fcn_op =/= FN_MULHU) && (uop.fcn_op =/= FN_MULHSU))

  val mul_uop_stage1 , mul_uop_stage2 , mul_uop_stage3 = WireInit(0.U.asTypeOf(new MicroOp()))
  val mul_valid1, mul_valid2 , mul_valid3 = WireInit(false.B)
  val mul_ready1, mul_ready2 , mul_ready3,mul_ready4 = WireInit(false.B)
  val mul_fire0 , mul_fire1  , mul_fire2 ,mul_fire3  = WireInit(false.B)

  val mul0_flush = io.redirect.valid && uop.rob_ptr.needFlush(io.redirect)
  val mul1_flush = io.redirect.valid && mul_uop_stage1.rob_ptr.needFlush(io.redirect)
  val mul2_flush = io.redirect.valid && mul_uop_stage2.rob_ptr.needFlush(io.redirect)
  val mul3_flush = io.redirect.valid && mul_uop_stage3.rob_ptr.needFlush(io.redirect)


  mul_fire0 := io.req.valid && is_mul && mul_ready1 && !mul0_flush
  mul_fire1 := mul_valid1 && mul_ready2 && !mul1_flush
  mul_fire2 := mul_valid2 && mul_ready3 && !mul2_flush
  mul_fire3 := mul_valid3 && mul_ready4 && !mul3_flush


  mul_ready1 := mul_fire1 || !mul_valid1
  mul_ready2 := mul_fire2 || !mul_valid2
  mul_ready3 := mul_fire3 || !mul_valid3
  // Input 0 of the local writeback arbiter is the multiply result.  Its
  // ready signal is allowed to stall the final multiply stage when another
  // result owns the single MGU writeback slot.
  mul_ready4 := wb_arbiter.io.in(0).ready


  mul_valid1 := generatePipeControl(mul_fire0,mul_fire1,mul1_flush)
  mul_valid2 := generatePipeControl(mul_fire1,mul_fire2,mul2_flush)
  mul_valid3 := generatePipeControl(mul_fire2,mul_fire3,mul3_flush)

  mul_uop_stage1 := RegEnable(uop, mul_fire0)
  mul_uop_stage2 := RegEnable(mul_uop_stage1, mul_fire1)
  mul_uop_stage3 := RegEnable(mul_uop_stage2, mul_fire2)

  mul.io.a := op1_data
  mul.io.b := op2_data
  mul.io.a_signed := mul_a_signed
  mul.io.b_signed := mul_b_signed
  mul.io.fire(0)  := mul_fire0
  mul.io.fire(1)  := mul_fire1
  mul.io.fire(2)  := mul_fire2

  // ========== 4. 除法器控制逻辑 (多周期状态机) ==========
  val div_in_fire = div_req_valid && div.io.in.ready
  val div_uop_reg = RegEnable(uop, div_in_fire) // 锁存除法指令

  div.io.in.valid := div_req_valid
  div.io.in.bits.dividend := op1_data
  div.io.in.bits.divisor  := op2_data
  div.io.in.bits.is_signed := MuxLookup(uop.fcn_op, false.B) (Seq(
    FN_DIV  -> true.B,
    FN_REM  -> true.B,
    FN_DIVU -> false.B,
    FN_REMU -> false.B
  ))

  val div_result_flush = io.redirect.valid && div_uop_reg.rob_ptr.needFlush(io.redirect)
  // divUopReg describes the previous accepted division. If its redirect
  // arrives on the same cycle that an older DIV is accepted while the
  // divider is idle, the divider's flush branch would otherwise win over
  // io.in.fire and silently discard the new request.
  div.io.flush := div_result_flush && !div_in_fire

  // The arbiter priority is multiply > completed divide > divide-by-zero.
  // The zero-divide candidate is valid while the request is held, so its
  // payload remains stable when an older result wins the slot.
  val zero_req_ready = div_flush || wb_arbiter.io.in(2).ready
  val div_req_ready = div_flush || div.io.in.ready
  io.req.ready := Mux(is_mul, mul_ready1,
    Mux(is_div, Mux(is_zero, zero_req_ready, div_req_ready), true.B))

  val mul_low = mul.io.p(xLen - 1, 0)
  val mul_high = mul.io.p(2 * xLen - 1, xLen)

  val mul_raw_out = MuxLookup(mul_uop_stage3.fcn_op, mul_low)(Seq(
    FN_MUL    -> mul_low,
    FN_MULH   -> mul_high,
    FN_MULHU  -> mul_high,
    FN_MULHSU -> mul_high
  ))
  val mul_final_data = wordResult(mul_raw_out, mul_uop_stage3.fcn_dw === DW_32)

  val div_quotient  = div.io.out.bits.quotient
  val div_remainder = div.io.out.bits.remainder

  val div_raw_out = MuxLookup(div_uop_reg.fcn_op, div_quotient)(Seq(
    FN_DIV  -> div_quotient,
    FN_DIVU -> div_quotient,
    FN_REM  -> div_remainder,
    FN_REMU -> div_remainder
  ))

  val div_final_data = wordResult(div_raw_out, div_uop_reg.fcn_dw === DW_32)

  // ========== 6. 写回仲裁机制 (Writeback Arbiter) ==========
  val div_zero_raw_data = MuxLookup(uop.fcn_op, 0.U)(Seq(
    FN_DIV  -> -1.S(xLen.W).asUInt, // 除数为零时，商定义为 -1
    FN_DIVU -> -1.S(xLen.W).asUInt,
    FN_REM  -> op1_data, // 除数为零时，余数定义为被除数
    FN_REMU -> Mux(uop.fcn_dw === DW_32, op1_raw(31, 0), op1_data)
  ))
  val div_zero_data = wordResult(div_zero_raw_data, uop.fcn_dw === DW_32)




  // Feed all three candidates through one Decoupled arbiter.  The divider
  // result is therefore held automatically when multiply wins, and the
  // zero-divide request is backpressured instead of being dropped.
  div.io.out.ready := wb_arbiter.io.in(1).ready && !div_result_flush

  val mul_wb = WireInit(0.U.asTypeOf(new ExuOutBundle))
  mul_wb.uop := mul_uop_stage3
  mul_wb.data := mul_final_data
  mul_wb.redirect.valid := false.B
  mul_wb.redirect.bits := 0.U.asTypeOf(mul_wb.redirect.bits)
  mul_wb.rob_ptr := mul_uop_stage3.rob_ptr
  mul_wb.pdest := mul_uop_stage3.pdst
  mul_wb.exception := false.B
  mul_wb.rf_wen := mul_uop_stage3.dst_rtype =/= RT_X
  mul_wb.exception_vec := 0.U
  mul_wb.mem_addr := 0.U
  mul_wb.is_mmio := false.B
  mul_wb.debug_pc := mul_uop_stage3.pc
  mul_wb.sfence := 0.U.asTypeOf(mul_wb.sfence)

  val div_wb = WireInit(0.U.asTypeOf(new ExuOutBundle))
  div_wb.uop := div_uop_reg
  div_wb.data := div_final_data
  div_wb.redirect.valid := false.B
  div_wb.redirect.bits := 0.U.asTypeOf(div_wb.redirect.bits)
  div_wb.rob_ptr := div_uop_reg.rob_ptr
  div_wb.pdest := div_uop_reg.pdst
  div_wb.exception := false.B
  div_wb.rf_wen := div_uop_reg.dst_rtype =/= RT_X
  div_wb.exception_vec := 0.U
  div_wb.mem_addr := 0.U
  div_wb.is_mmio := false.B
  div_wb.debug_pc := div_uop_reg.pc
  div_wb.sfence := 0.U.asTypeOf(div_wb.sfence)

  val zero_wb = WireInit(0.U.asTypeOf(new ExuOutBundle))
  zero_wb.uop := io.req.bits.uop
  zero_wb.data := div_zero_data
  zero_wb.redirect.valid := false.B
  zero_wb.redirect.bits := 0.U.asTypeOf(zero_wb.redirect.bits)
  zero_wb.rob_ptr := io.req.bits.uop.rob_ptr
  zero_wb.pdest := io.req.bits.uop.pdst
  zero_wb.exception := false.B
  zero_wb.rf_wen := io.req.bits.uop.dst_rtype =/= RT_X
  zero_wb.exception_vec := 0.U
  zero_wb.mem_addr := 0.U
  zero_wb.is_mmio := false.B
  zero_wb.debug_pc := io.req.bits.uop.pc
  zero_wb.sfence := 0.U.asTypeOf(zero_wb.sfence)

  wb_arbiter.io.in(0).valid := mul_valid3 && !mul3_flush
  wb_arbiter.io.in(0).bits := mul_wb
  wb_arbiter.io.in(1).valid := div.io.out.valid && !div_result_flush
  wb_arbiter.io.in(1).bits := div_wb
  wb_arbiter.io.in(2).valid := io.req.valid && is_zero && !div_flush
  wb_arbiter.io.in(2).bits := zero_wb
  wb_arbiter.io.out.ready := true.B

  // Candidates are already filtered by the current redirect. DataPath and
  // Backend register the selected result at the final RF/completion boundary.
  io.write_back.valid := wb_arbiter.io.out.valid
  io.write_back.bits := wb_arbiter.io.out.bits

  debug.req_valid := io.req.valid
  debug.req_ready := io.req.ready
  debug.req_pc := io.req.bits.uop.pc
  debug.mul_stage_valid := Cat(mul_valid3, mul_valid2, mul_valid1)
  debug.div_req_ready := div.io.in.ready
  debug.div_resp_valid := div.io.out.valid
  debug.writeback_valid := io.write_back.valid
  debug.writeback_pc := io.write_back.bits.debug_pc
}
