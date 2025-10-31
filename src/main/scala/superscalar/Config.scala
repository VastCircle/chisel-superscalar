package superscalar

import chisel3._
import chisel3.util._

// 配置参数
case class SuperscalarConfig(
  xlen: Int = 64,              // 数据位宽
  numWays: Int = 2,            // 发射宽度（2-way superscalar）
  numPhysRegs: Int = 64,       // 物理寄存器数量
  numArchRegs: Int = 32,       // 架构寄存器数量
  iqDepth: Int = 16,           // Issue Queue 深度
  robEntries: Int = 32,        // ROB 条目数
  loadQueueSize: Int = 8,      // Load Queue 大小
  storeQueueSize: Int = 8,     // Store Queue 大小
  numALUs: Int = 2,            // ALU 数量
  numLSUs: Int = 1,            // Load/Store Unit 数量
  fetchWidth: Int = 2,         // 取指宽度
  decodeWidth: Int = 2,        // 译码宽度
  issueWidth: Int = 2,         // 发射宽度
  commitWidth: Int = 2         // 提交宽度
)

// 指令操作码
object OpCode {
  val width = 7
  
  val LOAD   = "b0000011".U(width.W)
  val STORE  = "b0100011".U(width.W)
  val BRANCH = "b1100011".U(width.W)
  val JALR   = "b1100111".U(width.W)
  val JAL    = "b1101111".U(width.W)
  val OP_IMM = "b0010011".U(width.W)
  val OP     = "b0110011".U(width.W)
  val AUIPC  = "b0010111".U(width.W)
  val LUI    = "b0110111".U(width.W)
  val SYSTEM = "b1110011".U(width.W)
}

// ALU 操作
object AluOp extends ChiselEnum {
  val ADD, SUB, AND, OR, XOR, SLT, SLTU, SLL, SRL, SRA = Value
}

// 功能单元类型
object FUType extends ChiselEnum {
  val ALU, LSU, BRU = Value
}

