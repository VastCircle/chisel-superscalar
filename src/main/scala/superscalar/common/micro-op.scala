//******************************************************************************
// Copyright (c) 2015 - 2018, The Regents of the University of California (Regents).
// All Rights Reserved. See LICENSE and LICENSE.SiFive for license details.
//------------------------------------------------------------------------------

//------------------------------------------------------------------------------
//------------------------------------------------------------------------------
// MicroOp
//------------------------------------------------------------------------------
//------------------------------------------------------------------------------

package superscalar.common  


import chisel3._
import chisel3.util._

import freechips.rocketchip.util._
import freechips.rocketchip.rocket.Causes
import org.chipsalliance.cde.config.Parameters
import superscalar.frontend.IBufEntry
import superscalar.backend.rob.RobPtr
import superscalar.lsu.stqPtr
import superscalar.lsu.lqPtr



abstract trait HasSSUOP extends SSBundle
{
  val uop = new MicroOp()
}

// chisel 的好处，没有用的micro_op 会被优化掉
class MicroOp(implicit p: Parameters) extends SSBundle
  with freechips.rocketchip.rocket.constants.MemoryOpConstants
  with freechips.rocketchip.rocket.constants.ScalarOpConstants
{
  // ========== 基本信息 ==========
  val valid = Bool()
  val pc = UInt(ssParams.vaddrBitsExtended.W)
  val inst = UInt(32.W)
  val isRVC = Bool()
  
  // // ========== ROB 和 FTQ 信息 ==========
  // val robIdx = UInt(log2Ceil(ssParams.robEntries).W)
  val ftqPtr = new superscalar.frontend.FtqPtr 

  val ftq_offset = UInt(log2Ceil(ssParams.fetchWidth).W)
  
  val cfi_idx = UInt(log2Ceil(ssParams.fetchWidth).W)
  
  // // ========== 功能单元信息 ==========
  // val fuType = FUType()
  // val fuOpType = UInt(7.W)
  
  // // ========== 源操作数 ==========
  // val psrc = Vec(3, UInt(log2Ceil(ssParams.numPhysRegs).W))
  // val srcType = Vec(3, UInt(2.W))  // SrcType enum
  
  // // ========== 目的操作数 ==========
  // val pdest = UInt(log2Ceil(ssParams.numPhysRegs).W)
  // val ldest = UInt(log2Ceil(ssParams.numArchRegs).W)
  // val rfWen = Bool()
  
  // // ========== 立即数 ==========
  // val imm = UInt(ssParams.xlen.W)
  
  // // ========== 分支预测信息 ==========
  val pred_taken = Bool()
  val pred_target = UInt(ssParams.vaddrBitsExtended.W)
  
  // ========== 异常信息 ==========
  val exception = Bool()
  val exceptionVec = UInt(16.W)
  val trapValue = UInt(ssParams.vaddrBitsExtended.W)
  
  // // ========== LSU 相关 ==========
  // val isLoad = Bool()
  // val isStore = Bool()
  // val memWidth = UInt(3.W)
  
  // val debug_inst       = UInt(32.W)
  // val is_rvc           = Bool()
  // val debug_pc         = UInt(coreMaxAddrBits.W)
  val iq_type          = Vec(IQ_SZ, Bool())       // which issue unit do we use?
  val fu_code          = Vec(FC_SZ, Bool()) // which functional unit do we use?

  // Issue bookkeeping:
  // For stores, we may issue address-generation (AGEN) and data-generation (DGEN) as two independent issues.
  // These bits are held inside the IQ entry (uop) to track partial issuance.
  val iw_issued_partial_agen = Bool()
  val iw_issued_partial_dgen = Bool()
  // val iw_p1_speculative_child = UInt(aluWidth.W)
  // val iw_p2_speculative_child = UInt(aluWidth.W)


  // // Get the operand off the bypass network, avoid a register read port allocation
  // val iw_p1_bypass_hint = Bool()
  // val iw_p2_bypass_hint = Bool()
  // val iw_p3_bypass_hint = Bool()

  // val dis_col_sel      = UInt(coreWidth.W) // If using column-issue ALUs with 1-wide dispatch, which column to issue to?

  // val br_mask          = UInt(maxBrCount.W)  // which branches are we being speculated under?
  // val br_tag           = UInt(brTagSz.W)


  val br_type          = UInt(4.W)
  val has_snapshot     = Bool()
  // val is_sfb           = Bool()                      // is this a sfb or in the shadow of a sfb
  // val is_fence         = Bool()
  // val is_fencei        = Bool()
  val is_sfence        = Bool()
  val isAtomic        = Bool()
  val aq              = Bool()
  val rl              = Bool()
  val is_eret          = Bool()
  val is_sys_pc2epc    = Bool()                      // Is a ECall or Breakpoint -- both set EPC to PC.
  // val is_rocc          = Bool()
  // val is_mov           = Bool()

  // // Index into FTQ to figure out our fetch PC.
  // val ftq_idx          = UInt(log2Ceil(ftqSz).W)
  // // This inst straddles two fetch packets
  // val edge_inst        = Bool()
  // // Low-order bits of our own PC. Combine with ftq[ftq_idx] to get PC.
  // // Aligned to a cache-line size, as that is the greater fetch granularity.
  // // TODO: Shouldn't this be aligned to fetch-width size?
  // val pc_lob           = UInt(log2Ceil(icBlockBytes).W)

  // // Was this a branch that was predicted taken?
  // val taken            = Bool()

  // val imm_rename       = Bool()
  val imm_sel          = UInt(IS_N.getWidth.W)
  // val pimm             = UInt(immPregSz.W)
  val imm_packed       = UInt(LONGEST_IMM_SZ.W) // densely pack the imm in decode

  val op1_sel          = UInt(OP1_X.getWidth.W)
  val op2_sel          = UInt(OP2_X.getWidth.W)

  // val fp_ctrl          = new freechips.rocketchip.tile.FPUCtrlSigs

  // val rob_idx          = UInt(log2Ceil(ssParams.robEntries).W)
  val rob_ptr         = new RobPtr
  // val rob_idx          = UInt(log2Ceil(ssParams.robEntries).W)
  // val lqIdx            = UInt(log2Ceil(ssParams.loadQueueSize).W)   // LoadQueue 索引
  // val sqIdx            = UInt(log2Ceil(ssParams.storeQueueSize).W)  // StoreQueue 索引
  val stq_ptr          = new stqPtr
  val ldq_ptr          = new lqPtr
  // val rxq_idx          = UInt(log2Ceil(numRxqEntries).W)
  val pdst             = UInt(log2Ceil(ssParams.numPregs).W)
  val prs1             = UInt(log2Ceil(ssParams.numPregs).W)
  val prs2             = UInt(log2Ceil(ssParams.numPregs).W)
  val prs3             = UInt(log2Ceil(ssParams.numPregs).W)
  val old_pdst         = UInt(log2Ceil(ssParams.numPregs).W)

  // val ppred            = UInt(log2Ceil(ftqSz).W)

  val prs1_ready        = Bool()
  val prs2_ready        = Bool()
  val prs3_ready        = Bool()

  // Issue-to-DataPath source provenance for fast wakeup/bypass. Level 0 keeps
  // the existing RF/WB behavior; levels 1 and 2 name the producer result
  // stage explicitly and require the matching producer identity below.
  val prs1_bypass_level = UInt(2.W)
  val prs2_bypass_level = UInt(2.W)
  val prs3_bypass_level = UInt(2.W)
  private val bypassProducerIdWidth = log2Ceil(ssParams.writebackWidth max 2)
  val prs1_producer_id = UInt(bypassProducerIdWidth.W)
  val prs2_producer_id = UInt(bypassProducerIdWidth.W)
  val prs3_producer_id = UInt(bypassProducerIdWidth.W)
  val prs1_producer_rob_ptr = new RobPtr
  val prs2_producer_rob_ptr = new RobPtr
  val prs3_producer_rob_ptr = new RobPtr
  // val ppred_busy       = Bool()

  // val stale_pdst       = UInt(maxPregSz.W)
  // val exception        = Bool()
  // val exc_cause        = UInt(xLen.W)          // TODO compress this down, xlen is insanity
  val mem_cmd          = UInt(freechips.rocketchip.rocket.M_SZ.W)          // sync primitives/cache flushes
  val mem_size         = UInt(2.W)
  val mem_signed       = Bool()

  val uses_ldq         = Bool()
  val uses_stq         = Bool()
  val is_unique        = Bool()                      // serialized instruction, only allow it into an empty pipeline
  val block_younger    = Bool()                      // block younger instructions from entering the backend window
  val flush_on_commit  = Bool()                      // flush younger speculative state when this instruction commits
  val csr_cmd          = UInt(freechips.rocketchip.rocket.CSR.SZ.W)


  // // Predication
  def is_br            = br_type.isOneOf(B_NE, B_EQ, B_GE, B_GEU, B_LT, B_LTU)
  def is_jal           = br_type === B_J
  def is_jalr          = br_type === B_JR


  // def is_sfb_br        = br_type =/= B_N && is_sfb && enableSFBOpt.B // Does this write a predicate
  // def is_sfb_shadow    = br_type === B_N && is_sfb && enableSFBOpt.B // Is this predicated
  // val ldst_is_rs1      = Bool() // If this is set and we are predicated off, copy rs1 to dst,
  //                               // else copy rs2 to dst

  // // logical specifiers (only used in Decode->Rename), except rollback (ldst)
  val ldst             = UInt(log2Ceil(ssParams.numLregs).W)
  val lrs1             = UInt(log2Ceil(ssParams.numLregs).W)
  val lrs2             = UInt(log2Ceil(ssParams.numLregs).W)
  val lrs3             = UInt(log2Ceil(ssParams.numLregs).W)

  val dst_rtype        = UInt(2.W)
  val lrs1_rtype       = UInt(2.W)
  val lrs2_rtype       = UInt(2.W)
  val frs3_en          = Bool()

  val fcn_dw           = Bool()
  val fcn_op           = UInt(freechips.rocketchip.rocket.ALU.SZ_ALU_FN.W)

  // // floating point information
  // val fp_val           = Bool()             // is a floating-point instruction (F- or D-extension)?
  //                                           // If it's non-ld/st it will write back exception bits to the fcsr.
  // val fp_rm            = UInt(3.W)
  // val fp_typ           = UInt(2.W)

  // // frontend exception information
  // val xcpt_pf_if       = Bool()             // I-TLB page fault.
  // val xcpt_ae_if       = Bool()             // I$ access exception.
  // val xcpt_ma_if       = Bool()             // Misaligned fetch (jal/brjumping to misaligned addr).
  // val bp_debug_if      = Bool()             // Breakpoint
  // val bp_xcpt_if       = Bool()             // Breakpoint




  // // What prediction structure provides the prediction FROM this op
  // val debug_fsrc       = UInt(BSRC_SZ.W)
  // // What prediction structure provides the prediction TO this op
  // val debug_tsrc       = UInt(BSRC_SZ.W)

  // // Do we allocate a branch tag for this?
  // // SFB branches don't get a mask, they get a predicate bit
  def allocate_snapshot   = is_br || is_jalr || is_jal // TODO:现在jal并没有在ifu 就解码出来


  // def starts_bsy       = !(is_fence || is_fencei)
  // // Is it possible for this uop to misspeculate, preventing the commit of subsequent uops?
  // def starts_unsafe    = uses_ldq || (uses_stq && !is_fence) || is_br || is_jalr


  def connect(ibuf: IBufEntry) = {
    this.valid := true.B
    this.pc := ibuf.pc
    this.inst := ibuf.inst
    this.isRVC := ibuf.isRVC
    this.ftqPtr := ibuf.ftqPtr
    this.ftq_offset := ibuf.ftqOffset
    this.pred_taken := ibuf.predTaken
    this.pred_target := ibuf.predTarget
    this.has_snapshot := false.B
    this.exception := ibuf.exception
    this.exceptionVec := Mux(ibuf.exception, ibuf.exceptionCause, 0.U(16.W))
    this.trapValue := ibuf.exceptionVaddr
  }
}
