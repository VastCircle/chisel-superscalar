package superscalar.backend.decode


import freechips.rocketchip.tile.FPConstants
import org.chipsalliance.cde.config.Parameters
import freechips.rocketchip.rocket.Instructions._
import freechips.rocketchip.rocket.Instructions32
import freechips.rocketchip.rocket.CustomInstructions._
import freechips.rocketchip.rocket.RVCExpander
import freechips.rocketchip.rocket.ALU._
import freechips.rocketchip.rocket.{CSR, Causes, DecodeLogic}
import freechips.rocketchip.util._




import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.frontend._
import superscalar.backend.BackendBundles._

import superscalar.{FtqToBackendIO}
import superscalar.frontend

trait HasFPUCtrlSigs {
  val ldst = Bool()
  val wen = Bool()
  val ren1 = Bool()
  val ren2 = Bool()
  val ren3 = Bool()
  val swap12 = Bool()
  val swap23 = Bool()
  val type_tag_in = UInt(2.W)
  val type_tag_out = UInt(2.W)
  val fromint = Bool()
  val toint = Bool()
  val fastpipe = Bool()
  val fma = Bool()
  val div = Bool()
  val sqrt = Bool()
  val wflags = Bool()
  val vec = Bool()
}

class FPUCtrlSigs extends Bundle with HasFPUCtrlSigs


/**
 * 指令译码模块 (Decode)
 * 参照香山的译码器，将前端传来的指令译码为后端可以处理的微操作
 */
class Decode(implicit p: Parameters) extends SSModule {
//   val backendParams = BackendParams()

  val io = IO(new Bundle {
    // 前端接口
    val from_frontend = Flipped(new FtqToBackendIO) // 前端输入的指令

    // 到重命名模块
    val to_rename = Vec(ssParams.decodeWidth, Decoupled(new MicroOp))

  })

  val (from_ifu, to_rename) = (io.from_frontend.ibuf ,io.to_rename)

  // 握手信号
  val harazd = io.to_rename.map (i => i.valid && !i.ready)

  // 可以把ibuffer 和 decode 当成同一个阶段，
  // valid 信号都是直连的
  // valid 信号已经是打了一拍的valid 信号了
  // ibuffer整体的ready信号
  from_ifu.zip(to_rename).map { case (ifu, rename) =>
    ifu.ready := rename.ready
  }

  // 局部的ready信号

  // 译码单元
  // decoder 不要什么ready 信号吧，应该是一直ready的
  val decoders = Seq.fill(ssParams.decodeWidth)(Module(new DecodeUnit))

  val ifu_valids = from_ifu.map(_.valid)
  val ifu_bits = from_ifu.map(_.bits)

  // decoder 模块输入
  decoders.zip(ifu_valids).zip(ifu_bits).map { case ((decoder, valid), ifu_bit) =>
    decoder.io.enq := ifu_bit
  }

  io.to_rename.zip(decoders).zipWithIndex.map { case ((rename, decoder),i) =>

    rename.valid := ifu_valids(i)
    rename.bits := decoder.io.deq

  }
}



class CtrlSigs(implicit p: Parameters) extends Bundle
{
  val legal           = Bool() // 指令是否合法
  val fp_val          = Bool() // 是否为浮点指令
  val fu_code         = UInt(FC_SZ.W)  // 功能单元代码
  val dst_type        = UInt(2.W) // 目标寄存器类型
  val rs1_type        = UInt(2.W) // 源寄存器1类型
  val rs2_type        = UInt(2.W) // 源寄存器2类型
  val frs3_en         = Bool()    // 是否使用第三个源寄存器
  val imm_sel         = UInt(IS_N.getWidth.W) // 立即数选择
  val uses_ldq        = Bool() // 是否使用load queue
  val uses_stq        = Bool() // 是否使用Store Queue
  val is_amo          = Bool() // 是否是原子操作
  val mem_cmd         = UInt(freechips.rocketchip.rocket.M_SZ.W) // 内存命令
  val inst_unique     = Bool() // 是否为唯一指令
  val block_younger   = Bool() // 是否阻塞后续更年轻指令进入后端窗口
  val flush_on_commit = Bool() // 在commit时是否需要刷新流水线
  val csr_cmd         = UInt(freechips.rocketchip.rocket.CSR.SZ.W) // csr命令
  val fcn_dw          = Bool() // 操作数宽度 （32位/64位）
  val fcn_op          = UInt(SZ_ALU_FN.W) // ALU操作码
  val fp              = new FPUCtrlSigs()  // 浮点控制信号

  def decode(inst: UInt, table: Iterable[(BitPat, List[BitPat])]) = {
    val decoder = freechips.rocketchip.rocket.DecodeLogic(inst, DecodeTables.decodeDefault, table)
    val sigs = Seq(
      legal, fp_val, fu_code, dst_type, rs1_type,
      rs2_type, frs3_en, imm_sel, uses_ldq, uses_stq, is_amo,
      mem_cmd,
      inst_unique, block_younger, flush_on_commit, csr_cmd,
      fcn_dw, fcn_op,
      fp.ldst, fp.wen, fp.ren1, fp.ren2, fp.ren3, fp.swap12,
      fp.swap23, fp.type_tag_in, fp.type_tag_out, fp.fromint, fp.toint, fp.fastpipe, fp.fma,
      fp.div, fp.sqrt, fp.wflags
    )
    sigs zip decoder map {case(s,d) => s := d}
    fp.vec := false.B
    this
  }
}



/**
 * Decode unit that takes in a single instruction and generates a MicroOp.
 */
class DecodeUnit(implicit p: Parameters) extends SSModule
  with freechips.rocketchip.rocket.constants.MemoryOpConstants
  with freechips.rocketchip.rocket.constants.ScalarOpConstants
{
  val io = IO(
    new Bundle{
      val enq = Input(new IBufEntry())  // 输入应该是 IBufEntry
      val deq = Output(new MicroOp())
  })

  // 创建一个新的 MicroOp 并从 IBufEntry 初始化基本信息
  val uop = WireInit(0.U.asTypeOf(new MicroOp()))
  uop.connect(io.enq)  // 使用 MicroOp 的 connect 方法从 IBufEntry 初始化


  val decodeTable = (
    DecodeTables.xTable ++
    DecodeTables.fTable ++
    DecodeTables.fDivSqrtTable ++
    DecodeTables.x64Table ++
    DecodeTables.bTable
    // (if (usingRoCC) DecodeTables.RoCC_table else Nil)
  )


  // 获取指令uop
  val inst = uop.inst
  // 截取寄存器号
  val LDST = inst(RD_MSB,RD_LSB)
  val LRS1 = inst(RS1_MSB,RS1_LSB)
  val LRS2 = inst(RS2_MSB,RS2_LSB)
  val LRS3 = inst(RS3_MSB,RS3_LSB)


  val cs = Wire(new CtrlSigs()).decode(inst, decodeTable)

  // Exception Handling
  // 先不处理异常
  // io.csr_decode.inst := inst
  // val csr_en = cs.csr_cmd.isOneOf(CSR.S, CSR.C, CSR.W)
  // val csr_ren = cs.csr_cmd.isOneOf(CSR.S, CSR.C) && uop.lrs1 === 0.U
  val system_insn = cs.csr_cmd === CSR.I
  // val sfence = inst === SFENCE_VMA

  val cs_legal = cs.legal // 是否是正常的指令
  val frontend_exception = io.enq.exception
  val id_illegal_insn = !cs_legal
  val decode_exception = frontend_exception || id_illegal_insn
  val decode_exception_cause = Mux(
    frontend_exception,
    io.enq.exception_cause,
    Causes.illegal_instruction.U(16.W)
  )
//   dontTouch(cs_legal)

//   require (fLen >= 64)
//   val illegal_rm = inst(14,12).isOneOf(5.U,6.U) || (inst(14,12) === 7.U && io.fcsr_rm >= 5.U)
//   val id_illegal_insn = (!cs_legal ||
//     (cs.fp_val && (io.csr_decode.fp_illegal || illegal_rm)) ||
//     (uop.is_rocc && io.csr_decode.rocc_illegal) ||
//     (cs.is_amo && !io.status.isa('a'-'a'))  ||
//     (csr_en && (io.csr_decode.read_illegal || !csr_ren && io.csr_decode.write_illegal)) ||
//     ((sfence || system_insn) && io.csr_decode.system_illegal))
// //     cs.div && !csr.io.status.isa('m'-'a') || TODO check for illegal div instructions

  // def checkExceptions(x: Seq[(Bool, UInt)]) =
  //   (x.map(_._1).reduce(_||_), PriorityMux(x))

  // val (xcpt_valid, xcpt_cause) = checkExceptions(List(
  //   (io.interrupt && !io.enq.uop.is_sfb, io.interrupt_cause),  // Disallow interrupts while we are handling a SFB
  //   (uop.bp_debug_if,                    (CSR.debugTriggerCause).U),
  //   (uop.bp_xcpt_if,                     (Causes.breakpoint).U),
  //   (uop.xcpt_pf_if,                     (Causes.fetch_page_fault).U),
  //   (uop.xcpt_ae_if,                     (Causes.fetch_access).U),
  //   (id_illegal_insn,                    (Causes.illegal_instruction).U)))

  // uop.exception := xcpt_valid
  // uop.exc_cause := xcpt_cause

  //-------------------------------------------------------------

  // uop.is_mov     := inst === ADD && LRS1 === 0.U

  uop.iq_type(IQ_UNQ) := Seq(         FC_I2F).map { c => cs.fu_code(c) }.reduce(_||_)
  uop.iq_type(IQ_INT) := Seq(FC_ALU,  FC_BRU,  FC_MUL, FC_DIV, FC_CSR).map { c => cs.fu_code(c) }.reduce(_||_)
  uop.iq_type(IQ_MEM) := Seq(FC_AGEN, FC_DGEN               ).map { c => cs.fu_code(c) }.reduce(_||_)
  uop.iq_type(IQ_FP ) := Seq(FC_FPU , FC_FDV, FC_F2I        ).map { c => cs.fu_code(c) }.reduce(_||_)

  uop.fu_code    := cs.fu_code.asBools

  uop.ldst       := LDST
  uop.lrs1       := LRS1
  uop.lrs2       := LRS2
  uop.lrs3       := LRS3

  // RT_FIX 是整形寄存器
  uop.dst_rtype  := cs.dst_type
  uop.lrs1_rtype := Mux(cs.rs1_type === RT_FIX && LRS1 === 0.U, RT_ZERO, cs.rs1_type)
  uop.lrs2_rtype := Mux(cs.rs2_type === RT_FIX && LRS2 === 0.U, RT_ZERO, cs.rs2_type)
  uop.frs3_en    := cs.frs3_en

  // uop.ldst_is_rs1 := uop.is_sfb_shadow
  // // SFB optimization
  // when (uop.is_sfb_shadow && cs.rs2_type === RT_X) {
  //   uop.lrs2_rtype  := Mux(LDST === 0.U, RT_ZERO, RT_FIX)
  //   uop.lrs2        := LDST
  //   uop.ldst_is_rs1 := false.B
  // } .elsewhen (uop.is_sfb_shadow && uop.is_mov) {
  //   uop.lrs1        := LDST
  //   uop.lrs1_rtype  := Mux(LDST === 0.U, RT_ZERO, RT_FIX)
  //   uop.ldst_is_rs1 := true.B
  // }

  // uop.fp_val     := cs.fp_val
  // uop.fp_ctrl    := cs.fp


  uop.mem_cmd    := cs.mem_cmd
  uop.mem_size   := Mux(cs.mem_cmd.isOneOf(M_SFENCE, M_FLUSH_ALL), Cat(LRS2 =/= 0.U, LRS1 =/= 0.U), inst(13,12))
  uop.mem_signed := !inst(14)
  uop.uses_ldq   := cs.uses_ldq
  uop.uses_stq   := cs.uses_stq
  uop.is_atomic   := cs.is_amo
  uop.block_younger := cs.block_younger
  uop.aq         := inst(26)
  uop.rl         := inst(25)
  uop.exception  := decode_exception
  when (decode_exception) {
    uop.exception_vec := decode_exception_cause
  }

  // uop.is_fence   := inst === FENCE
  // uop.is_fencei  := inst === FENCE_I
  // uop.is_sfence  := inst === SFENCE_VMA
  uop.is_sys_pc2epc := inst === EBREAK || inst === ECALL
  uop.is_eret    := inst === ECALL || inst === EBREAK || inst === SRET || inst === MRET || inst === DRET
  uop.is_unique  := cs.inst_unique
  // uop.is_rocc    := inst(6,0).isOneOf("b0001011".U, "b0101011".U, "b1111011".U) && inst(14,12).isOneOf(0.U, 2.U, 3.U, 4.U, 6.U, 7.U)
  uop.flush_on_commit := cs.flush_on_commit


  //-------------------------------------------------------------
  // immediates

  // repackage the immediate, and then pass the fewest number of bits around
  val di24_20 = Mux(cs.imm_sel === IS_B || cs.imm_sel === IS_S, inst(11,7), inst(24,20))
  val imm_packed = Cat(inst(31,25), di24_20, inst(19,12))
  val imm = ImmGen(imm_packed, cs.imm_sel)

  // val imm_hi = imm >> (immPregSz-1)
  // val imm_lo = imm(immPregSz-1, 0)
  // val short_imm = imm_hi === 0.U || ~imm_hi === 0.U || cs.imm_sel === IS_F3

  // uop.imm_rename := cs.imm_sel =/= IS_N && cs.imm_sel =/= IS_F3
  uop.imm_packed := imm_packed
  uop.imm_sel    := cs.imm_sel
  // when (short_imm) {
  //   uop.imm_rename := false.B
  //   uop.imm_sel := IS_SH
  //   uop.pimm := Mux(cs.imm_sel === IS_F3, inst(14,12), imm_lo)
  // }

  // uop.fp_rm   := Mux(inst(14,12) === 7.U, io.fcsr_rm, inst(14,12))
  // uop.fp_typ  := inst(21,20)

  //-------------------------------------------------------------



  uop.csr_cmd := cs.csr_cmd
  when ((cs.csr_cmd === CSR.S || cs.csr_cmd === CSR.C) && LRS1 === 0.U) {
    uop.csr_cmd := CSR.R
  }

  val csr_will_write = uop.csr_cmd.isOneOf(CSR.W, CSR.S, CSR.C)
  when (csr_will_write) {
    uop.flush_on_commit := true.B
  }


  when (decode_exception) {
    uop.iq_type.foreach(_ := false.B)
    uop.fu_code.foreach(_ := false.B)
    uop.iq_type(IQ_INT) := true.B
    uop.fu_code(FC_CSR) := true.B
    uop.csr_cmd := CSR.I
  }

  uop.fcn_dw := cs.fcn_dw
  uop.fcn_op := cs.fcn_op


  uop.op1_sel := OP1_RS1
  when (inst === LUI || inst === CSRRWI || inst === CSRRSI || inst === CSRRCI ||
    inst === WFI || inst === SRET || inst === MRET || inst === DRET) {
    uop.op1_sel := OP1_ZERO
  } .elsewhen (inst === JAL || inst === JALR || inst === AUIPC) {
    uop.op1_sel := OP1_PC
  } .elsewhen (Seq(SH1ADD, SH2ADD, SH3ADD, SH1ADD_UW, SH2ADD_UW, SH3ADD_UW, ADD_UW, SLLI_UW).map(_ === inst).orR) {
    uop.op1_sel := OP1_RS1SHL
  }

  uop.op2_sel := OP2_RS2
  when (cs.is_amo || inst === CSRRW || inst === CSRRS || inst === CSRRC) {
    uop.op2_sel := OP2_ZERO
  } .elsewhen (inst === CSRRWI || inst === CSRRSI || inst === CSRRCI ||
    inst === WFI || inst === SRET || inst === DRET || inst === MRET) {
    uop.op2_sel := OP2_IMMC
  } .elsewhen (inst === JAL || inst === JALR) {
    uop.op2_sel := OP2_NEXT
  } .elsewhen (Seq(BCLR, BCLRI, BINV, BINVI, BSET, BSETI).map(_ === inst).orR) {
    uop.op2_sel := Mux(uop.lrs2_rtype === RT_FIX, OP2_RS2OH, OP2_IMMOH)
  } .elsewhen (cs.imm_sel === IS_U || cs.imm_sel === IS_I || cs.imm_sel === IS_S) {
    uop.op2_sel := OP2_IMM
  }


  uop.br_type := Seq(
    (BEQ  , B_EQ ),
    (BNE  , B_NE ),
    (BGE  , B_GE ),
    (BGEU , B_GEU),
    (BLT  , B_LT ),
    (BLTU , B_LTU),
    (JAL  , B_J  ),
    (JALR , B_JR )
  ) .map { case (c, b) => Mux(inst === c, b, 0.U) } .reduce(_|_)

  io.deq <> DontCare


  io.deq := uop



}
