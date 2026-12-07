package superscalar.backend.exu


import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.backend.BackendParams
import superscalar.backend.csr._
import superscalar.backend.BackendBundles.ExuOutBundle
import freechips.rocketchip.rocket.{CSR => RocketCSR}
import freechips.rocketchip.rocket._
import freechips.rocketchip.rocket.Instructions._
import superscalar.backend.decode.ImmGen
import superscalar.mmu.{MmuConstants, MmuCsrContext}

/**
 * CsrExuIO - CSR 执行单元接口
 * - 接收来自 DataPath 的寄存器读结果 (RegisterReadResp)
 * - 产生普通写回 (rd) 到寄存器文件
 * - 内部持有 CSRFile，并接收 ROB 提交点上的 trap / trapReturn 事件
 */
class CsrExuIO(implicit p: Parameters) extends BaseExuIO {
  // 输入：来自 DataPath 的寄存器读取响应
  val req = Flipped(Decoupled(new RegisterReadResp))

  // 输出：写回请求到 ROB/DataPath
  val write_back = Valid(new ExuOutBundle)

  // ROB 在精确提交点注入 trap / return
  val trap           = Input(Valid(new TrapIO))
  val trap_return     = Input(Bool())
  val trap_return_mode = Input(UInt(2.W))
  val commit_count    = Input(UInt(log2Ceil(ssParams.commitWidth + 1).W))
  val hart_id         = Input(UInt(ssParams.xlen.W))
  val interrupts     = Input(new freechips.rocketchip.tile.TileInterrupts)
  val time           = Input(Valid(UInt(ssParams.xlen.W)))

  // 导出给后端其它模块的 CSR 状态
  val priv_mode         = Output(UInt(2.W))
  val trap_target       = Output(UInt(ssParams.vaddrBitsExtended.W))
  val trap_return_target = Output(UInt(ssParams.vaddrBitsExtended.W))
  val interrupt        = Output(Valid(new CoreInterruptCause))
  val wfi_wake           = Output(Bool())
  val mmu_csr           = Output(new MmuCsrContext)
}

/*u*
 * CsrUnit - CSR 执行单元
 *
 * 支持指令：CSRRW/CSRRS/CSRRC 及它们的 immediate 变体
 * 功能：
 * - 从 inst[31:20] 取 CSR 地址
 * - 用 rs1 或 zimm 形成写入值
 * - 根据 funct3 实现 W/S/C 三种操作
 * - rd 返回原 CSR 值（和 RISC‑V 规范一致）
 */
class CsrUnit(implicit p: Parameters) extends SSModule {
  val io = IO(new CsrExuIO)

  import ssParams._

  val csr_file = Module(new superscalar.backend.csr.CSRFile)

  // 标记功能单元类型
  val fu_type = WireInit(0.U.asTypeOf(io.fu_type))
  fu_type(FC_CSR) := true.B
  io.fu_type := fu_type

  // 基本信号
  val valid = io.req.valid
  val uop   = io.req.bits.uop
  val rs1   = io.req.bits.prs1_data
  val rs2   = io.req.bits.prs2_data
  val inst  = uop.inst

  // 指令字段
  val csr_addr = ImmGen(uop.imm_packed, uop.imm_sel)         // CSR 地址
  val zimm    = uop.lrs1(4,0)         // 立即数形式的 zimm

  // 区分立即数 CSR 指令：CSRRWI/CSRRSI/CSRRCI (funct3[2] = 1)

  // 源操作数：rs1 或 zimm（zimm 自动零扩展）
  val src     = Mux(uop.op2_sel === OP2_IMMC, zimm, rs1)
  val is_csr_rw  = uop.csr_cmd === CSR.W
  val is_csr_rs  = uop.csr_cmd === CSR.S
  val is_csr_rc  = uop.csr_cmd === CSR.C
  val is_csr_read = uop.csr_cmd === CSR.R
  val is_csr_op  = is_csr_rw || is_csr_rs || is_csr_rc
  val is_csr_inst = is_csr_op || is_csr_read
  val csr_will_write = is_csr_rw || ((is_csr_rs || is_csr_rc) && src =/= 0.U)

  // CSRFile 下沉到 CsrUnit 内部，由 ROB 在提交点驱动异常/返回更新。
  csr_file.io.read(0).addr := Mux(is_csr_inst, csr_addr, 0.U)
  csr_file.io.read(1).addr := 0.U
  csr_file.io.trap         := io.trap
  csr_file.io.trap_return   := io.trap_return
  csr_file.io.trap_return_mode := io.trap_return_mode
  csr_file.io.commit_count  := io.commit_count
  csr_file.io.hart_id       := io.hart_id
  csr_file.io.interrupts    := io.interrupts
  csr_file.io.time          := io.time

  io.priv_mode         := csr_file.io.priv_mode
  io.trap_target       := csr_file.io.trap_target
  io.trap_return_target := csr_file.io.trap_return_target
  io.interrupt        := csr_file.io.interrupt
  io.wfi_wake          := csr_file.io.wfi_wake
  io.mmu_csr           := csr_file.io.mmu

  val priv_mode = csr_file.io.priv_mode
  val csr_old   = csr_file.io.read(0).data

  val is_ecall = inst === ECALL
  val is_ebreak = inst === EBREAK
  val is_sret = inst === SRET
  val is_mret = inst === MRET
  val is_dret = inst === DRET
  val is_wfi = inst === WFI
  val is_fence = inst === FENCE
  val is_fence_i = inst === FENCE_I
  val is_sfence_vma = inst === SFENCE_VMA
  val is_trap_return = is_sret || is_mret
  val is_system_insn = uop.csr_cmd === CSR.I || is_sfence_vma || is_fence || is_fence_i

  val csr_implemented = CSRAddr.isImplemented(csr_addr(11, 0))



  val csr_read_only = csr_addr(11, 10) === "b11".U
  val csr_priv = csr_addr(9, 8)
  val has_csr_access = priv_mode >= csr_priv
  val csr_access_exception = valid && is_csr_inst && !is_sfence_vma && !uop.exception && !has_csr_access
  val csr_implemented_exception = valid && is_csr_inst && !is_sfence_vma && !uop.exception && !csr_implemented
  val csr_read_only_exception = valid && is_csr_inst && !is_sfence_vma && !uop.exception && csr_implemented && has_csr_access && csr_will_write && csr_read_only
  val difftest_skip_counter_read = valid && is_csr_read && CSRAddr.shouldSkipCounterRead(csr_addr(11, 0))

  val trap_return_illegal = (is_sret && priv_mode < PrivMode.S) || (is_mret && priv_mode =/= PrivMode.M)
  val system_illegal = is_dret || trap_return_illegal

  val ecall_cause = MuxLookup(priv_mode, Causes.machine_ecall.U(16.W))(Seq(
    PrivMode.U -> Causes.user_ecall.U(16.W),
    PrivMode.S -> Causes.supervisor_ecall.U(16.W),
    PrivMode.M -> Causes.machine_ecall.U(16.W)
  ))

  val system_exception_cause = MuxCase(0.U(16.W), Seq(
    uop.exception -> uop.exception_vec,
    csr_implemented_exception -> Causes.illegal_instruction.U(16.W),
    csr_access_exception -> Causes.illegal_instruction.U(16.W),
    csr_read_only_exception -> Causes.illegal_instruction.U(16.W),
    is_ecall -> ecall_cause,
    is_ebreak -> Causes.breakpoint.U(16.W),
    system_illegal -> Causes.illegal_instruction.U(16.W)
  ))
  val raises_exception = valid && (
    uop.exception ||
    csr_implemented_exception ||
    csr_access_exception ||
    csr_read_only_exception ||
    is_ecall ||
    is_ebreak ||
    system_illegal
  )
  val commits_without_csr_access = valid && (is_trap_return || is_wfi || is_sfence_vma || is_fence || is_fence_i)
  val responds = valid && (is_csr_inst || is_system_insn || uop.exception)

  // 计算写回 CSR 的新值
  val csr_new = Wire(UInt(xlen.W))
  csr_new := csr_old

  when (is_csr_rw) {
    // CSRRW: 直接写 src
    csr_new := src
  } .elsewhen (is_csr_rs) {
    // CSRRS: 置位
    csr_new := csr_old | src
  } .elsewhen (is_csr_rc) {
    // CSRRC: 清零
    csr_new := csr_old & ~src
  }

  csr_file.io.write.valid     := valid && is_csr_op && csr_will_write &&
    !csr_implemented_exception && !csr_access_exception && !csr_read_only_exception && !uop.exception
  csr_file.io.write.bits.addr := csr_addr
  csr_file.io.write.bits.data := csr_new

  io.write_back.valid            := responds || commits_without_csr_access
  io.write_back.bits.uop         := uop
  io.write_back.bits.data        := Mux(is_csr_inst, csr_old, 0.U)
  io.write_back.bits.rob_ptr      := uop.rob_ptr
  io.write_back.bits.pdest       := uop.pdst
  io.write_back.bits.exception   := raises_exception
  io.write_back.bits.exception_vec:= Mux(raises_exception, system_exception_cause, 0.U)
  io.write_back.bits.mem_addr     := 0.U
  io.write_back.bits.is_mmio      := !raises_exception && difftest_skip_counter_read
  io.write_back.bits.redirect    := 0.U.asTypeOf(io.write_back.bits.redirect)
  io.write_back.bits.rf_wen       := !raises_exception && is_csr_inst && uop.dst_rtype =/= RT_X
  io.write_back.bits.debug_pc    := uop.pc
  io.write_back.bits.sfence.valid := valid && is_sfence_vma && !raises_exception
  io.write_back.bits.sfence.bits.addr := rs1
  io.write_back.bits.sfence.bits.asid := rs2(MmuConstants.asidBits - 1, 0)
  io.write_back.bits.sfence.bits.rs1_zero := uop.lrs1 === 0.U
  io.write_back.bits.sfence.bits.rs2_zero := uop.lrs2 === 0.U

  // 单周期执行：总是 ready（可以以后根据 CSRFile 写口 back‑pressure 再细化）
  io.req.ready := true.B
}
