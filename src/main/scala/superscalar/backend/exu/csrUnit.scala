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
class CsrExuIO(implicit p: Parameters) extends baseExuIO {
  // 输入：来自 DataPath 的寄存器读取响应
  val req = Flipped(Decoupled(new RegisterReadResp))

  // 输出：写回请求到 ROB/DataPath
  val writeBack = Valid(new ExuOutBundle)

  // ROB 在精确提交点注入 trap / return
  val trap           = Input(Valid(new TrapIO))
  val trapReturn     = Input(Bool())
  val trapReturnMode = Input(UInt(2.W))
  val commitCount    = Input(UInt(log2Ceil(ssParams.commitWidth + 1).W))
  val hartId         = Input(UInt(ssParams.xlen.W))
  val interrupts     = Input(new freechips.rocketchip.tile.TileInterrupts)
  val time           = Input(Valid(UInt(ssParams.xlen.W)))

  // 导出给后端其它模块的 CSR 状态
  val privMode         = Output(UInt(2.W))
  val trapTarget       = Output(UInt(ssParams.vaddrBitsExtended.W))
  val trapReturnTarget = Output(UInt(ssParams.vaddrBitsExtended.W))
  val interrupt        = Output(Valid(new CoreInterruptCause))
  val wfiWake           = Output(Bool())
  val mmuCsr           = Output(new MmuCsrContext)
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

  val csrFile = Module(new superscalar.backend.csr.CSRFile)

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
  val csrAddr = ImmGen(uop.imm_packed, uop.imm_sel)         // CSR 地址
  val zimm    = uop.lrs1(4,0)         // 立即数形式的 zimm

  // 区分立即数 CSR 指令：CSRRWI/CSRRSI/CSRRCI (funct3[2] = 1)

  // 源操作数：rs1 或 zimm（zimm 自动零扩展）
  val src     = Mux(uop.op2_sel === OP2_IMMC, zimm, rs1)
  val isCsrRW  = uop.csr_cmd === CSR.W
  val isCsrRS  = uop.csr_cmd === CSR.S
  val isCsrRC  = uop.csr_cmd === CSR.C
  val isCsrRead = uop.csr_cmd === CSR.R
  val isCsrOp  = isCsrRW || isCsrRS || isCsrRC
  val isCsrInst = isCsrOp || isCsrRead
  val csrWillWrite = isCsrRW || ((isCsrRS || isCsrRC) && src =/= 0.U)

  // CSRFile 下沉到 CsrUnit 内部，由 ROB 在提交点驱动异常/返回更新。
  csrFile.io.read(0).addr := Mux(isCsrInst, csrAddr, 0.U)
  csrFile.io.read(1).addr := 0.U
  csrFile.io.trap         := io.trap
  csrFile.io.trapReturn   := io.trapReturn
  csrFile.io.trapReturnMode := io.trapReturnMode
  csrFile.io.commitCount  := io.commitCount
  csrFile.io.hartId       := io.hartId
  csrFile.io.interrupts    := io.interrupts
  csrFile.io.time          := io.time

  io.privMode         := csrFile.io.privMode
  io.trapTarget       := csrFile.io.trapTarget
  io.trapReturnTarget := csrFile.io.trapReturnTarget
  io.interrupt        := csrFile.io.interrupt
  io.wfiWake          := csrFile.io.wfiWake
  io.mmuCsr           := csrFile.io.mmu

  val privMode = csrFile.io.privMode
  val csrOld   = csrFile.io.read(0).data

  val isEcall = inst === ECALL
  val isEbreak = inst === EBREAK
  val isSret = inst === SRET
  val isMret = inst === MRET
  val isDret = inst === DRET
  val isWfi = inst === WFI
  val isFence = inst === FENCE
  val isFenceI = inst === FENCE_I
  val isSfenceVma = inst === SFENCE_VMA
  val isTrapReturn = isSret || isMret
  val isSystemInsn = uop.csr_cmd === CSR.I || isSfenceVma || isFence || isFenceI

  val csrImplemented = CSRAddr.isImplemented(csrAddr(11, 0))



  val csrReadOnly = csrAddr(11, 10) === "b11".U
  val csrPriv = csrAddr(9, 8)
  val hasCsrAccess = privMode >= csrPriv
  val csrAccessException = valid && isCsrInst && !isSfenceVma && !uop.exception && !hasCsrAccess
  val csrImplementedException = valid && isCsrInst && !isSfenceVma && !uop.exception && !csrImplemented
  val csrReadOnlyException = valid && isCsrInst && !isSfenceVma && !uop.exception && csrImplemented && hasCsrAccess && csrWillWrite && csrReadOnly
  val difftestSkipCounterRead = valid && isCsrRead && CSRAddr.shouldSkipCounterRead(csrAddr(11, 0))

  val trapReturnIllegal = (isSret && privMode < PrivMode.S) || (isMret && privMode =/= PrivMode.M)
  val systemIllegal = isDret || trapReturnIllegal

  val ecallCause = MuxLookup(privMode, Causes.machine_ecall.U(16.W))(Seq(
    PrivMode.U -> Causes.user_ecall.U(16.W),
    PrivMode.S -> Causes.supervisor_ecall.U(16.W),
    PrivMode.M -> Causes.machine_ecall.U(16.W)
  ))

  val systemExceptionCause = MuxCase(0.U(16.W), Seq(
    uop.exception -> uop.exceptionVec,
    csrImplementedException -> Causes.illegal_instruction.U(16.W),
    csrAccessException -> Causes.illegal_instruction.U(16.W),
    csrReadOnlyException -> Causes.illegal_instruction.U(16.W),
    isEcall -> ecallCause,
    isEbreak -> Causes.breakpoint.U(16.W),
    systemIllegal -> Causes.illegal_instruction.U(16.W)
  ))
  val raisesException = valid && (
    uop.exception ||
    csrImplementedException ||
    csrAccessException ||
    csrReadOnlyException ||
    isEcall ||
    isEbreak ||
    systemIllegal
  )
  val commitsWithoutCsrAccess = valid && (isTrapReturn || isWfi || isSfenceVma || isFence || isFenceI)
  val responds = valid && (isCsrInst || isSystemInsn || uop.exception)

  // 计算写回 CSR 的新值
  val csrNew = Wire(UInt(xlen.W))
  csrNew := csrOld

  when (isCsrRW) {
    // CSRRW: 直接写 src
    csrNew := src
  } .elsewhen (isCsrRS) {
    // CSRRS: 置位
    csrNew := csrOld | src
  } .elsewhen (isCsrRC) {
    // CSRRC: 清零
    csrNew := csrOld & ~src
  }

  csrFile.io.write.valid     := valid && isCsrOp && csrWillWrite &&
    !csrImplementedException && !csrAccessException && !csrReadOnlyException && !uop.exception
  csrFile.io.write.bits.addr := csrAddr
  csrFile.io.write.bits.data := csrNew

  io.writeBack.valid            := responds || commitsWithoutCsrAccess
  io.writeBack.bits.uop         := uop
  io.writeBack.bits.data        := Mux(isCsrInst, csrOld, 0.U)
  io.writeBack.bits.robPtr      := uop.rob_ptr
  io.writeBack.bits.pdest       := uop.pdst
  io.writeBack.bits.exception   := raisesException
  io.writeBack.bits.exceptionVec:= Mux(raisesException, systemExceptionCause, 0.U)
  io.writeBack.bits.memAddr     := 0.U
  io.writeBack.bits.isMMIO      := !raisesException && difftestSkipCounterRead
  io.writeBack.bits.redirect    := 0.U.asTypeOf(io.writeBack.bits.redirect)
  io.writeBack.bits.rfWen       := !raisesException && isCsrInst && uop.dst_rtype =/= RT_X
  io.writeBack.bits.debug_pc    := uop.pc
  io.writeBack.bits.sfence.valid := valid && isSfenceVma && !raisesException
  io.writeBack.bits.sfence.bits.addr := rs1
  io.writeBack.bits.sfence.bits.asid := rs2(MmuConstants.asidBits - 1, 0)
  io.writeBack.bits.sfence.bits.rs1Zero := uop.lrs1 === 0.U
  io.writeBack.bits.sfence.bits.rs2Zero := uop.lrs2 === 0.U

  // 单周期执行：总是 ready（可以以后根据 CSRFile 写口 back‑pressure 再细化）
  io.req.ready := true.B
}
