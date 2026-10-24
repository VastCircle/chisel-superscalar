package superscalar.backend.exu

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.BranchPredictionPerfEvents
import superscalar.backend.BackendBundles.ExuOutBundle
import superscalar.backend.decode.ImmGen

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
  // Dedicated jump/AUIPC result paths, as in XiangShan's JumpDataModule.
  // Conditional branches already compare operands below and do not write a
  // destination register, so their unused result need not traverse an ALU.
  val pc_ext = Wire(SInt(ssParams.xlen.W))
  pc_ext := uop.pc.asSInt
  val linkAddress = pc_ext.asUInt + instLen
  val auipcResult = pc_ext.asUInt + Sext(imm, ssParams.xlen)
  val isJump = uop.br_type === B_J || uop.br_type === B_JR
  // AUIPC is the only non-control-flow operation dispatched to FC_BRU.
  val resultData = Mux(uop.br_type === B_N, auipcResult,
    Mux(isJump, linkAddress, 0.U(ssParams.xlen.W)))

  
  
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

  val rawBranchPredictionPerf = WireInit(BranchPredictionPerfEvents.zero)
  rawBranchPredictionPerf.cfiResolved := (valid && isControlFlow).asUInt
  rawBranchPredictionPerf.conditionalResolved := (valid && isConditionalBranch).asUInt
  rawBranchPredictionPerf.directionMispredicts := (valid && isControlFlow && directionMispredicted).asUInt
  rawBranchPredictionPerf.targetMispredicts := (valid && isControlFlow && targetMispredicted).asUInt
  rawBranchPredictionPerf.totalMispredicts := (valid && isControlFlow && mispredicted).asUInt
  rawBranchPredictionPerf.correctPredictions := (valid && isControlFlow && !mispredicted).asUInt
  rawBranchPredictionPerf.conditionalDirectionCorrect :=
    (valid && isConditionalBranch && !directionMispredicted).asUInt
  
  
  // 跳转目标对齐检查 
  // With C enabled, instruction addresses are two-byte aligned.
  val target_misaligned = target_pc(0)

  val cfi_idx = uop.pc(
    log2Ceil(ssParams.fetchWidth) + log2Ceil(ssParams.coreInstBytes) - 1,
    log2Ceil(ssParams.coreInstBytes)
  )

  
  
  // Keep the combinational execution result private to BruUnit. The
  // writeback/recovery register is part of the unit so Backend only sees the
  // already aligned result.
  val rawWriteBack = Wire(Valid(new ExuOutBundle))
  rawWriteBack.valid := io.req.valid
  rawWriteBack.bits.uop := uop
  rawWriteBack.bits.data := resultData
  
  // 填充完整的 RedirectBundle 信息
  rawWriteBack.bits.redirect.valid := valid && (mispredicted || target_misaligned)
  rawWriteBack.bits.redirect.bits.target := target_pc
  rawWriteBack.bits.redirect.bits.ftqPtr := uop.ftqPtr
  rawWriteBack.bits.redirect.bits.cfi_idx := cfi_idx
  rawWriteBack.bits.redirect.bits.mispredict := mispredicted
  rawWriteBack.bits.redirect.bits.taken := branch_taken
  rawWriteBack.bits.redirect.bits.cfi_type := Mux(uop.br_type === B_JR, CFI_JALR,
                                               Mux(uop.br_type === B_J, CFI_JAL, CFI_BR))
  rawWriteBack.bits.redirect.bits.uop := uop
  rawWriteBack.bits.redirect.bits.robPtr := uop.rob_ptr
  rawWriteBack.bits.redirect.bits.ldqPtr := uop.ldq_ptr
  rawWriteBack.bits.redirect.bits.stqPtr := uop.stq_ptr
  rawWriteBack.bits.redirect.bits.flushItself := false.B

  rawWriteBack.bits.robPtr := uop.rob_ptr

  rawWriteBack.bits.pdest := uop.pdst
  rawWriteBack.bits.exception := false.B  // ALU 不产生异常
  rawWriteBack.bits.rfWen := uop.dst_rtype =/= RT_X
  rawWriteBack.bits.exceptionVec := 0.U
  rawWriteBack.bits.memAddr := 0.U
  rawWriteBack.bits.isMMIO := false.B
  rawWriteBack.bits.sfence := 0.U.asTypeOf(rawWriteBack.bits.sfence)

  // io.writeBack.bits.redirect := mispredicted
  // io.writeBack.bits.redirect_pc := target_pc // 先pc吧
  rawWriteBack.bits.debug_pc := uop.pc

  val writebackStage = Module(new BruWritebackStage)
  writebackStage.io.in := rawWriteBack
  writebackStage.io.perfIn := rawBranchPredictionPerf
  writebackStage.io.redirect := io.redirect

  io.writeBack := writebackStage.io.out
  io.redirectCandidate := writebackStage.io.redirectCandidate
  io.branchPredictionPerf := writebackStage.io.perfOut

  

  
  // 输入握手信号
  io.req.ready := true.B  // BRU 总是 ready（单周期执行）
}
