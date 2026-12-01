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

  def wordResult(value: UInt, isWordOp: Bool): UInt = {
    Mux(isWordOp, signExt(value(31, 0), 32, xLen), value)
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
  val isUnsignedWordDiv = isDiv && isWord && ((uop.fcn_op === FN_DIVU) || (uop.fcn_op === FN_REMU))

  val op1_data = Mux(isWord, Mux(isUnsignedWordDiv, zeroExt(op1_raw(31, 0), 32, xLen), signExt(op1_raw(31, 0), 32, xLen)), op1_raw)
  val op2_data = Mux(isWord, Mux(isUnsignedWordDiv, zeroExt(op2_raw(31, 0), 32, xLen), signExt(op2_raw(31, 0), 32, xLen)), op2_raw)

  // ========== 2. 乘除法运算单元例化 ==========
  val mul = Module(new BoothMul3Stage(width = xLen))
  val div = Module(new SRT16Divider(width = xLen))
  val wbArbiter = Module(new Arbiter(new ExuOutBundle, 3))

  val is_zero = (op2_data === 0.U) && isDiv

  val div_flush = io.redirect.valid && uop.rob_ptr.needFlush(io.redirect)  

  // The divider input is a real Decoupled handshake.  In particular, do
  // not treat `in.valid` (or a completed output) as input capacity: the
  // divider cannot accept a new request while it is in sIter/sDone.
  val divReqValid = io.req.valid && isDiv && !is_zero && !div_flush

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
  // Input 0 of the local writeback arbiter is the multiply result.  Its
  // ready signal is allowed to stall the final multiply stage when another
  // result owns the single MGU writeback slot.
  mulReady4 := wbArbiter.io.in(0).ready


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
  val divInFire = divReqValid && div.io.in.ready
  val divUopReg = RegEnable(uop, divInFire) // 锁存除法指令

  div.io.in.valid := divReqValid
  div.io.in.bits.dividend := op1_data
  div.io.in.bits.divisor  := op2_data
  div.io.in.bits.isSigned := MuxLookup(uop.fcn_op, false.B) (Seq(
    FN_DIV  -> true.B,
    FN_REM  -> true.B,
    FN_DIVU -> false.B,
    FN_REMU -> false.B
  ))

  val div_result_flush = io.redirect.valid && divUopReg.rob_ptr.needFlush(io.redirect)
  // divUopReg describes the previous accepted division. If its redirect
  // arrives on the same cycle that an older DIV is accepted while the
  // divider is idle, the divider's flush branch would otherwise win over
  // io.in.fire and silently discard the new request.
  div.io.flush := div_result_flush && !divInFire

  // The arbiter priority is multiply > completed divide > divide-by-zero.
  // The zero-divide candidate is valid while the request is held, so its
  // payload remains stable when an older result wins the slot.
  val zeroReqReady = div_flush || wbArbiter.io.in(2).ready
  val divReqReady = div_flush || div.io.in.ready
  io.req.ready := Mux(isMul, mulReady1,
    Mux(isDiv, Mux(is_zero, zeroReqReady, divReqReady), true.B))

  val mulLow = mul.io.p(xLen - 1, 0)
  val mulHigh = mul.io.p(2 * xLen - 1, xLen)
  
  val mulRawOut = MuxLookup(mulUopStage3.fcn_op, mulLow)(Seq(
    FN_MUL    -> mulLow,
    FN_MULH   -> mulHigh,
    FN_MULHU  -> mulHigh,
    FN_MULHSU -> mulHigh
  ))
  val mulFinalData = wordResult(mulRawOut, mulUopStage3.fcn_dw === DW_32)

  val divQuotient  = div.io.out.bits.quotient
  val divRemainder = div.io.out.bits.remainder
  
  val divRawOut = MuxLookup(divUopReg.fcn_op, divQuotient)(Seq(
    FN_DIV  -> divQuotient,
    FN_DIVU -> divQuotient,
    FN_REM  -> divRemainder,
    FN_REMU -> divRemainder
  ))

  val divFinalData = wordResult(divRawOut, divUopReg.fcn_dw === DW_32)

  // ========== 6. 写回仲裁机制 (Writeback Arbiter) ==========
  val divZeroRawData = MuxLookup(uop.fcn_op, 0.U)(Seq(
    FN_DIV  -> -1.S(xLen.W).asUInt, // 除数为零时，商定义为 -1
    FN_DIVU -> -1.S(xLen.W).asUInt,
    FN_REM  -> op1_data, // 除数为零时，余数定义为被除数
    FN_REMU -> Mux(uop.fcn_dw === DW_32, op1_raw(31, 0), op1_data)
  ))
  val divZeroData = wordResult(divZeroRawData, uop.fcn_dw === DW_32)




  // Feed all three candidates through one Decoupled arbiter.  The divider
  // result is therefore held automatically when multiply wins, and the
  // zero-divide request is backpressured instead of being dropped.
  div.io.out.ready := wbArbiter.io.in(1).ready && !div_result_flush

  val mulWb = WireInit(0.U.asTypeOf(new ExuOutBundle))
  mulWb.uop := mulUopStage3
  mulWb.data := mulFinalData
  mulWb.redirect.valid := false.B
  mulWb.redirect.bits := 0.U.asTypeOf(mulWb.redirect.bits)
  mulWb.robPtr := mulUopStage3.rob_ptr
  mulWb.pdest := mulUopStage3.pdst
  mulWb.exception := false.B
  mulWb.rfWen := mulUopStage3.dst_rtype =/= RT_X
  mulWb.exceptionVec := 0.U
  mulWb.memAddr := 0.U
  mulWb.isMMIO := false.B
  mulWb.debug_pc := mulUopStage3.pc
  mulWb.sfence := 0.U.asTypeOf(mulWb.sfence)

  val divWb = WireInit(0.U.asTypeOf(new ExuOutBundle))
  divWb.uop := divUopReg
  divWb.data := divFinalData
  divWb.redirect.valid := false.B
  divWb.redirect.bits := 0.U.asTypeOf(divWb.redirect.bits)
  divWb.robPtr := divUopReg.rob_ptr
  divWb.pdest := divUopReg.pdst
  divWb.exception := false.B
  divWb.rfWen := divUopReg.dst_rtype =/= RT_X
  divWb.exceptionVec := 0.U
  divWb.memAddr := 0.U
  divWb.isMMIO := false.B
  divWb.debug_pc := divUopReg.pc
  divWb.sfence := 0.U.asTypeOf(divWb.sfence)

  val zeroWb = WireInit(0.U.asTypeOf(new ExuOutBundle))
  zeroWb.uop := io.req.bits.uop
  zeroWb.data := divZeroData
  zeroWb.redirect.valid := false.B
  zeroWb.redirect.bits := 0.U.asTypeOf(zeroWb.redirect.bits)
  zeroWb.robPtr := io.req.bits.uop.rob_ptr
  zeroWb.pdest := io.req.bits.uop.pdst
  zeroWb.exception := false.B
  zeroWb.rfWen := io.req.bits.uop.dst_rtype =/= RT_X
  zeroWb.exceptionVec := 0.U
  zeroWb.memAddr := 0.U
  zeroWb.isMMIO := false.B
  zeroWb.debug_pc := io.req.bits.uop.pc
  zeroWb.sfence := 0.U.asTypeOf(zeroWb.sfence)

  wbArbiter.io.in(0).valid := mulValid3 && !mul3_flush
  wbArbiter.io.in(0).bits := mulWb
  wbArbiter.io.in(1).valid := div.io.out.valid && !div_result_flush
  wbArbiter.io.in(1).bits := divWb
  wbArbiter.io.in(2).valid := io.req.valid && is_zero && !div_flush
  wbArbiter.io.in(2).bits := zeroWb
  wbArbiter.io.out.ready := true.B

  // Candidates are already filtered by the current redirect. DataPath and
  // Backend register the selected result at the final RF/completion boundary.
  io.writeBack.valid := wbArbiter.io.out.valid
  io.writeBack.bits := wbArbiter.io.out.bits

  debug.reqValid := io.req.valid
  debug.reqReady := io.req.ready
  debug.reqPc := io.req.bits.uop.pc
  debug.mulStageValid := Cat(mulValid3, mulValid2, mulValid1)
  debug.divReqReady := div.io.in.ready
  debug.divRespValid := div.io.out.valid
  debug.writebackValid := io.writeBack.valid
  debug.writebackPc := io.writeBack.bits.debug_pc
}
