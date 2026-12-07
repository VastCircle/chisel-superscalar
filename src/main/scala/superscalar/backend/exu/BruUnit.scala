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

  def sext (x: UInt, length: Int): UInt = {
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
  val inst_len = Mux(uop.is_rvc, 2.U(ssParams.xlen.W), 4.U(ssParams.xlen.W))

  // ========== 立即数解码 ==========
  val imm = ImmGen(uop.imm_packed, uop.imm_sel)
  // Dedicated jump/AUIPC result paths, as in XiangShan's JumpDataModule.
  // Conditional branches already compare operands below and do not write a
  // destination register, so their unused result need not traverse an ALU.
  val pc_ext = Wire(SInt(ssParams.xlen.W))
  pc_ext := uop.pc.asSInt
  val link_address = pc_ext.asUInt + inst_len
  val auipc_result = pc_ext.asUInt + sext(imm, ssParams.xlen)
  val is_jump = uop.br_type === B_J || uop.br_type === B_JR
  // AUIPC is the only non-control-flow operation dispatched to FC_BRU.
  val result_data = Mux(uop.br_type === B_N, auipc_result,
    Mux(is_jump, link_address, 0.U(ssParams.xlen.W)))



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
  val align_mask = ~1.U.asTypeOf(target_pc)

  when (uop.br_type === B_JR) {
    target_pc := (target_base + target_offset).asUInt & align_mask
  } .elsewhen (uop.br_type === B_J || branch_taken.asBool) {
    // JAL or taken branch: PC + imm
    target_pc := (uop.pc.asSInt + imm.asSInt).asUInt
  } .otherwise {
    // Not taken: PC + instruction length
    target_pc := uop.pc + inst_len
  }

  // JAL/JALR 返回地址计算（PC + 4）

  // 实现预测结果与实际结果比较
  val is_conditional_branch = uop.br_type =/= B_N && uop.br_type =/= B_J && uop.br_type =/= B_JR
  val is_control_flow = uop.br_type =/= B_N
  val direction_mispredicted = branch_taken =/= uop.pred_taken
  val target_mispredicted = branch_taken && uop.pred_taken && (target_pc =/= uop.pred_target)
  val mispredicted = direction_mispredicted || (branch_taken && (target_pc =/= uop.pred_target))

  val raw_branch_prediction_perf = WireInit(BranchPredictionPerfEvents.zero)
  raw_branch_prediction_perf.cfi_resolved := (valid && is_control_flow).asUInt
  raw_branch_prediction_perf.conditional_resolved := (valid && is_conditional_branch).asUInt
  raw_branch_prediction_perf.direction_mispredicts := (valid && is_control_flow && direction_mispredicted).asUInt
  raw_branch_prediction_perf.target_mispredicts := (valid && is_control_flow && target_mispredicted).asUInt
  raw_branch_prediction_perf.total_mispredicts := (valid && is_control_flow && mispredicted).asUInt
  raw_branch_prediction_perf.correct_predictions := (valid && is_control_flow && !mispredicted).asUInt
  raw_branch_prediction_perf.conditional_direction_correct :=
    (valid && is_conditional_branch && !direction_mispredicted).asUInt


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
  val raw_write_back = Wire(Valid(new ExuOutBundle))
  raw_write_back.valid := io.req.valid
  raw_write_back.bits.uop := uop
  raw_write_back.bits.data := result_data

  // 填充完整的 RedirectBundle 信息
  raw_write_back.bits.redirect.valid := valid && (mispredicted || target_misaligned)
  raw_write_back.bits.redirect.bits.target := target_pc
  raw_write_back.bits.redirect.bits.ftq_ptr := uop.ftq_ptr
  raw_write_back.bits.redirect.bits.cfi_idx := cfi_idx
  raw_write_back.bits.redirect.bits.mispredict := mispredicted
  raw_write_back.bits.redirect.bits.taken := branch_taken
  raw_write_back.bits.redirect.bits.cfi_type := Mux(uop.br_type === B_JR, CFI_JALR,
                                               Mux(uop.br_type === B_J, CFI_JAL, CFI_BR))
  raw_write_back.bits.redirect.bits.uop := uop
  raw_write_back.bits.redirect.bits.rob_ptr := uop.rob_ptr
  raw_write_back.bits.redirect.bits.ldq_ptr := uop.ldq_ptr
  raw_write_back.bits.redirect.bits.stq_ptr := uop.stq_ptr
  raw_write_back.bits.redirect.bits.flush_itself := false.B

  raw_write_back.bits.rob_ptr := uop.rob_ptr

  raw_write_back.bits.pdest := uop.pdst
  raw_write_back.bits.exception := false.B  // ALU 不产生异常
  raw_write_back.bits.rf_wen := uop.dst_rtype =/= RT_X
  raw_write_back.bits.exception_vec := 0.U
  raw_write_back.bits.mem_addr := 0.U
  raw_write_back.bits.is_mmio := false.B
  raw_write_back.bits.sfence := 0.U.asTypeOf(raw_write_back.bits.sfence)

  // io.writeBack.bits.redirect := mispredicted
  // io.writeBack.bits.redirect_pc := target_pc // 先pc吧
  raw_write_back.bits.debug_pc := uop.pc

  val writeback_stage = Module(new BruWritebackStage)
  writeback_stage.io.in := raw_write_back
  writeback_stage.io.perf_in := raw_branch_prediction_perf
  writeback_stage.io.redirect := io.redirect

  io.write_back := writeback_stage.io.out
  io.redirect_candidate := writeback_stage.io.redirect_candidate
  io.branch_prediction_perf := writeback_stage.io.perf_out




  // 输入握手信号
  io.req.ready := true.B  // BRU 总是 ready（单周期执行）
}
