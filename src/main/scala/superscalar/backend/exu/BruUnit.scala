package superscalar.backend.exu

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.BranchPredictionPerfEvents
import superscalar.backend.BackendParams
import superscalar.backend.decode.ImmGen
import freechips.rocketchip.rocket.ALU._

/**
 * BruExu - 分支执行单元
 * 
 * 执行所有分支和跳转指令，包括：
 * - 条件分支：BEQ, BNE, BLT, BGE, BLTU, BGEU
 * - 无条件跳转：JAL, JALR
 * 
 */
class BruUnit(implicit p: Parameters) extends SSModule
  with freechips.rocketchip.rocket.constants.ScalarOpConstants
{
  val io = IO(new BruExuIO)

  def Sext (x: UInt, length: Int): UInt = {
    if (x.getWidth == length) return x
    else return Cat(Fill(length-x.getWidth, x(x.getWidth-1)), x)
  }

  val fu_type = WireInit(0.U.asTypeOf(io.fu_type))

  fu_type(FC_BRU) := true.B

  io.fu_type := fu_type 
  
  // ========== 输入信号 ==========
  val valid = io.req.valid 
  val uop = io.req.bits.uop
  val rs1_data = io.req.bits.prs1_data
  val rs2_data = io.req.bits.prs2_data
  val instLen = Mux(uop.isRVC, 2.U(ssParams.xlen.W), 4.U(ssParams.xlen.W))
  
  // ========== 立即数解码 ==========
  val imm = ImmGen(uop.imm_packed, uop.imm_sel)
  val alu = Module(new ALU())
  
  // ========== 操作数选择 ==========
// 1. 对 PC 进行有符号扩展（防止高位虚拟地址如 0xffff... 被补 0 破坏）
  val pc_ext = Wire(SInt(ssParams.xlen.W))
  pc_ext := uop.pc.asSInt

  val op1_data = MuxLookup(uop.op1_sel, 0.U)(Seq(
    OP1_RS1  -> rs1_data,
    OP1_PC   -> pc_ext.asUInt,
    OP1_ZERO -> 0.U
  ))
  

  val op2_data = MuxLookup(uop.op2_sel, 0.U)(Seq(
    OP2_RS2  -> rs2_data,
    OP2_IMM  -> Sext(imm, ssParams.xlen),
    OP2_NEXT -> instLen, // JAL/JALR link address follows the original instruction length.
    OP2_ZERO -> 0.U
  ))

  alu.io.in1 := op1_data.asUInt
  alu.io.in2 := op2_data.asUInt
  alu.io.fn  := uop.fcn_op //具体使用了什么算法操作
  alu.io.dw  := uop.fcn_dw

  
  
  // ========== 分支比较逻辑 ==========
  val branch_taken = MuxLookup(uop.br_type, false.B)(Seq(
    B_N   -> false.B,
    B_EQ  -> (rs1_data === rs2_data),                    // BEQ: equal
    B_NE  -> (rs1_data =/= rs2_data),                    // BNE: not equal
    B_LT  -> (rs1_data.asSInt < rs2_data.asSInt),        // BLT: less than (signed)
    B_GE  -> (rs1_data.asSInt >= rs2_data.asSInt),       // BGE: greater or equal (signed)
    B_LTU -> (rs1_data < rs2_data),                      // BLTU: less than (unsigned)
    B_GEU -> (rs1_data >= rs2_data),                     // BGEU: greater or equal (unsigned)
    B_J   -> true.B,                                     // JAL: always taken
    B_JR  -> true.B                                      // JALR: always taken
  ))
  
  // ========== :目标地址计算 ==========
  val target_offset = imm(20,0).asSInt
  val target_base = rs1_data.asSInt
  val target_pc = Wire(UInt(ssParams.vaddrBitsExtended.W))
  dontTouch(target_offset)
  dontTouch(target_pc)
  val alignMask = ~1.U.asTypeOf(target_pc)

  when (uop.br_type === B_JR) {
    target_pc := (target_base + target_offset).asUInt & alignMask
  } .elsewhen (uop.br_type === B_J || branch_taken.asBool) {
    // JAL or taken branch: PC + imm
    target_pc := (uop.pc.asSInt + imm.asSInt).asUInt
  } .otherwise {
    // Not taken: PC + instruction length
    target_pc := uop.pc + instLen
  }
  
  // JAL/JALR 返回地址计算（PC + 4）
  
  // 实现预测结果与实际结果比较
  val isConditionalBranch = uop.br_type =/= B_N && uop.br_type =/= B_J && uop.br_type =/= B_JR
  val isControlFlow = uop.br_type =/= B_N
  val directionMispredicted = branch_taken =/= uop.pred_taken
  val targetMispredicted = branch_taken && uop.pred_taken && (target_pc =/= uop.pred_target)
  val mispredicted = directionMispredicted || (branch_taken && (target_pc =/= uop.pred_target))

  val branchPredictionPerf = WireInit(BranchPredictionPerfEvents.zero)
  branchPredictionPerf.cfiResolved := (valid && isControlFlow).asUInt
  branchPredictionPerf.conditionalResolved := (valid && isConditionalBranch).asUInt
  branchPredictionPerf.directionMispredicts := (valid && isControlFlow && directionMispredicted).asUInt
  branchPredictionPerf.targetMispredicts := (valid && isControlFlow && targetMispredicted).asUInt
  branchPredictionPerf.totalMispredicts := (valid && isControlFlow && mispredicted).asUInt
  branchPredictionPerf.correctPredictions := (valid && isControlFlow && !mispredicted).asUInt
  branchPredictionPerf.conditionalDirectionCorrect :=
    (valid && isConditionalBranch && !directionMispredicted).asUInt
  io.branchPredictionPerf := branchPredictionPerf
  
  
  // 跳转目标对齐检查 
  // With C enabled, instruction addresses are two-byte aligned.
  val target_misaligned = target_pc(0)

  val cfi_idx = uop.pc(
    log2Ceil(ssParams.fetchWidth) + log2Ceil(ssParams.coreInstBytes) - 1,
    log2Ceil(ssParams.coreInstBytes)
  )

  
  
  // TODO: 如果有多个bru , 理论上要去判断一下是否writeback 
  io.writeBack.valid := io.req.valid 
  io.writeBack.bits.uop := uop
  io.writeBack.bits.data := alu.io.out   // 返回地址（PC + 4）
  
  // 填充完整的 RedirectBundle 信息
  io.writeBack.bits.redirect.valid := valid && (mispredicted || target_misaligned)
  io.writeBack.bits.redirect.bits.target := target_pc
  io.writeBack.bits.redirect.bits.ftqPtr := uop.ftqPtr
  io.writeBack.bits.redirect.bits.cfi_idx := cfi_idx 
  io.writeBack.bits.redirect.bits.mispredict := mispredicted
  io.writeBack.bits.redirect.bits.taken := branch_taken
  io.writeBack.bits.redirect.bits.cfi_type := Mux(uop.br_type === B_JR, CFI_JALR,
                                               Mux(uop.br_type === B_J, CFI_JAL, CFI_BR))
  io.writeBack.bits.redirect.bits.uop := uop
  io.writeBack.bits.redirect.bits.robPtr := uop.rob_ptr
  io.writeBack.bits.redirect.bits.ldqPtr := uop.ldq_ptr
  io.writeBack.bits.redirect.bits.stqPtr := uop.stq_ptr
  io.writeBack.bits.redirect.bits.flushItself := false.B

  io.writeBack.bits.robPtr := uop.rob_ptr

  io.writeBack.bits.pdest := uop.pdst
  io.writeBack.bits.exception := false.B  // ALU 不产生异常
  io.writeBack.bits.rfWen := uop.dst_rtype =/= RT_X
  io.writeBack.bits.exceptionVec := 0.U
  io.writeBack.bits.memAddr := 0.U
  io.writeBack.bits.isMMIO := false.B
  io.writeBack.bits.sfence := 0.U.asTypeOf(io.writeBack.bits.sfence)

  // io.writeBack.bits.redirect := mispredicted
  // io.writeBack.bits.redirect_pc := target_pc // 先pc吧
  io.writeBack.bits.debug_pc := uop.pc

  

  
  // 输入握手信号
  io.req.ready := true.B  // BRU 总是 ready（单周期执行）
}
