package superscalar.backend.exu

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.backend.BackendParams
import superscalar.backend.decode.ImmGen
import freechips.rocketchip.rocket.ALU._
import freechips.rocketchip.rocket.constants.ScalarOpConstants

class MguUnit(implicit p: Parameters) extends SSModule
  with ScalarOpConstants
{
  val io = IO(new MguExuIO)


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

  val isMul = uop.fu_code(FC_MUL)
  val isDiv = uop.fu_code(FC_DIV)
  val isWord = uop.fcn_dw === DW_32 // 判断是否为 32位 字指令

  val op1_data = Mux(isWord, signExt(op1_raw(31, 0), 32, xLen), op1_raw)
  val op2_data = Mux(isWord, signExt(op2_raw(31, 0), 32, xLen), op2_raw)

  // ========== 2. 乘除法运算单元例化 ==========
  val mul = Module(new BoothMul3Stage(width = xLen))
  val div = Module(new SRT16Divider(width = xLen))

  val div_flush = io.redirect.valid && uop.rob_ptr.needFlush(io.redirect)  

  val divInFire = io.req.valid && isDiv && !div_flush

  // ========== 3. 乘法器控制逻辑 (3级流水线追踪) ==========
  // 确定乘法符号
  val mul_a_signed = Mux(isWord, true.B, uop.fcn_op =/= FN_MULHU)
  val mul_b_signed = Mux(isWord, true.B, (uop.fcn_op =/= FN_MULHU) && (uop.fcn_op =/= FN_MULHSU))

  val mulUopStage1 , mulUopStage2 , mulUopStage3 = WireInit(0.U.asTypeOf(new MicroOp()))
  val mulValid1, mulValid2 , mulValid3 = WireInit(false.B)
  val mulReady1, mulReady2 , mulReady3,mulReady4 = WireInit(false.B)
  val mulFire0 , mulFire1  , mulFire2 ,mulFire3  = WireInit(false.B)

  val mul0_flush = io.redirect.valid && uop.rob_ptr.needFlush(io.redirect)
  val mul1_flush = io.redirect.valid && mulUopStage1.rob_ptr.needFlush(io.redirect) 
  val mul2_flush = io.redirect.valid && mulUopStage2.rob_ptr.needFlush(io.redirect)
  val mul3_flush = io.redirect.valid && mulUopStage3.rob_ptr.needFlush(io.redirect)


  mulFire0 := io.req.valid && isMul && mulReady1 && !mul0_flush
  mulFire1 := mulValid1 && mulReady2 && !mul1_flush
  mulFire2 := mulValid2 && mulReady3 && !mul2_flush
  mulFire3 := mulValid3 && mulReady4 && !mul3_flush


  mulReady1 := mulFire1 || !mulValid1
  mulReady2 := mulFire2 || !mulValid2
  mulReady3 := mulFire3 || !mulValid3
  mulReady4 := true.B// TODO:现在writeback 没有做 仲裁，ready一直为1


  mulValid1 := generatePipeControl(mulFire0,mulFire1,mul1_flush)
  mulValid2 := generatePipeControl(mulFire1,mulFire2,mul2_flush)
  mulValid3 := generatePipeControl(mulFire2,mulFire3,mul3_flush)

  mulUopStage1 := RegEnable(uop, mulFire0)
  mulUopStage2 := RegEnable(mulUopStage1, mulFire1)
  mulUopStage3 := RegEnable(mulUopStage2, mulFire2)

  mul.io.a := op1_data
  mul.io.b := op2_data
  mul.io.a_signed := mul_a_signed
  mul.io.b_signed := mul_b_signed
  mul.io.fire(0)  := mulFire0
  mul.io.fire(1)  := mulFire1
  mul.io.fire(2)  := mulFire2

  // ========== 4. 除法器控制逻辑 (多周期状态机) ==========
  val divUopReg = RegEnable(uop, divInFire) // 锁存除法指令

  div.io.in.valid := divInFire
  div.io.in.bits.dividend := op1_data
  div.io.in.bits.divisor  := op2_data
  div.io.in.bits.isSigned := MuxLookup(uop.fcn_op, false.B) (Seq(
    FN_DIV  -> true.B,
    FN_REM  -> true.B,
    FN_DIVU -> false.B,
    FN_REMU -> false.B
  ))

  div.io.flush := io.redirect.valid && divUopReg.rob_ptr.needFlush(io.redirect)


  io.req.ready := Mux(isDiv, !div.io.in.valid || div.io.out.fire, true.B)

  val mulLow = mul.io.p(xLen - 1, 0)
  val mulHigh = mul.io.p(2 * xLen - 1, xLen)
  
  val mulRawOut = MuxLookup(mulUopStage3.fcn_op, mulLow)(Seq(
    FN_MUL    -> mulLow,
    FN_MULH   -> mulHigh,
    FN_MULHU  -> mulHigh,
    FN_MULHSU -> mulHigh
  ))
  val mulFinalData = Mux(mulUopStage3.fcn_dw === DW_32, signExt(mulRawOut(31, 0), 32, xLen), mulRawOut)

  val divQuotient  = div.io.out.bits.quotient
  val divRemainder = div.io.out.bits.remainder
  
  val divRawOut = MuxLookup(divUopReg.fcn_op, divQuotient)(Seq(
    FN_DIV  -> divQuotient,
    FN_DIVU -> divQuotient,
    FN_REM  -> divRemainder,
    FN_REMU -> divRemainder
  ))

  val divFinalData = Mux(divUopReg.fcn_dw === DW_32, signExt(divRawOut(31, 0), 32, xLen), divRawOut)

  // ========== 6. 写回仲裁机制 (Writeback Arbiter) ==========
  val mulOutValid = mulFire3 
  val divOutValid = div.io.out.valid

  // 【核心修复】结构冲突解决：如果乘除法同时完成，乘法器优先！
  // 乘法器是流水线，不能停；除法器有握手协议，可以等。
  val divCanWrite = divOutValid && !mulOutValid
  div.io.out.ready := !mulOutValid // 当乘法器不写回时，除法器才能弹出结果

  val wbValid = mulOutValid || divOutValid
  val wbUop   = Mux(mulOutValid, mulUopStage3, divUopReg)
  val wbData  = Mux(mulOutValid, mulFinalData, divFinalData)

  io.writeBack.valid := wbValid
  io.writeBack.bits.uop := wbUop
  io.writeBack.bits.data := wbData

  io.writeBack.bits.redirect.valid := false.B
  io.writeBack.bits.redirect.bits := DontCare

  io.writeBack.bits.robPtr := wbUop.rob_ptr
  io.writeBack.bits.pdest := wbUop.pdst
  io.writeBack.bits.exception := false.B
  io.writeBack.bits.rfWen := wbUop.dst_rtype =/= RT_X
  io.writeBack.bits.exceptionVec := 0.U
  io.writeBack.bits.memAddr := 0.U
  io.writeBack.bits.debug_pc := wbUop.pc
}