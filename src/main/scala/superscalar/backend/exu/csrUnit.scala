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
import superscalar.backend.decode.ImmGen

/**
 * CsrExuIO - CSR 执行单元接口
 * - 接收来自 DataPath 的寄存器读结果 (RegisterReadResp)
 * - 产生普通写回 (rd) 到寄存器文件
 * - 通过 CSRReadIO / CSRWriteIO 驱动 CSRFile
 * - trap / trapReturn 先留接口，暂不真正使用
 */
class CsrExuIO(implicit p: Parameters) extends baseExuIO {
  // 输入：来自 DataPath 的寄存器读取响应
  val req = Flipped(Decoupled(new RegisterReadResp))

  // 输出：写回请求到 ROB/DataPath
  val writeBack = Valid(new ExuOutBundle)

  // 与 CSRFile 的连接
  val csrRead  = Flipped(new CSRReadIO)     // 驱动 csrFile.io.read(0)
  val csrWrite = Valid(new CSRWriteIO) // 驱动 csrFile.io.write

  // 例外 / 返回接口（先占坑）
  val trap          = Output(Valid(new TrapIO))
  val trapReturn    = Output(Bool())
  val trapReturnMode = Output(UInt(2.W))
}

/**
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

  // 标记功能单元类型
  val fu_type = WireInit(0.U.asTypeOf(io.fu_type))
  fu_type(FC_CSR) := true.B
  io.fu_type := fu_type

  // 基本信号
  val valid = io.req.valid
  val uop   = io.req.bits.uop
  val rs1   = io.req.bits.prs1_data
  val inst  = uop.inst

  // 指令字段
  val csrAddr = ImmGen(uop.imm_packed, uop.imm_sel)         // CSR 地址
  val zimm    = uop.lrs1(4,0)         // 立即数形式的 zimm

  // 区分立即数 CSR 指令：CSRRWI/CSRRSI/CSRRCI (funct3[2] = 1)

  // 源操作数：rs1 或 zimm（zimm 自动零扩展）
  val src     = Mux(uop.op2_sel === OP2_IMMC, zimm, rs1)


  // 连接 CSR 读端口
  io.csrRead.addr := csrAddr
  val csrOld  = io.csrRead.data

  val isCsrRW  = uop.csr_cmd === CSR.W
  val isCsrRS  = uop.csr_cmd === CSR.S
  val isCsrRC  = uop.csr_cmd === CSR.C
  val isCsrOp  = isCsrRW || isCsrRS || isCsrRC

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

  // 写端口: 只有是合法 CSR 操作时才写
  io.csrWrite.valid       := valid && isCsrOp
  io.csrWrite.bits.addr   := csrAddr
  io.csrWrite.bits.data   := csrNew

  // rd 写回：统一返回旧值 csrOld（rd=x0 时，uop.dst_rtype 应该是 RT_X，会屏蔽写回）
  io.writeBack.valid            := valid && isCsrOp
  io.writeBack.bits.uop         := uop
  io.writeBack.bits.data        := csrOld
  io.writeBack.bits.robPtr      := uop.rob_ptr
  io.writeBack.bits.pdest       := uop.pdst
  io.writeBack.bits.exception   := false.B
  io.writeBack.bits.exceptionVec:= 0.U
  io.writeBack.bits.memAddr     := 0.U
  io.writeBack.bits.redirect    := 0.U.asTypeOf(io.writeBack.bits.redirect)
  io.writeBack.bits.rfWen       := uop.dst_rtype =/= RT_X
  io.writeBack.bits.debug_pc    := uop.pc

  // 暂时不实现 trap / mret / sret
  io.trap.valid        := false.B
  io.trap.bits         := 0.U.asTypeOf(io.trap.bits)
  io.trapReturn        := false.B
  io.trapReturnMode    := 0.U

  // 单周期执行：总是 ready（可以以后根据 CSRFile 写口 back‑pressure 再细化）
  io.req.ready := true.B
}