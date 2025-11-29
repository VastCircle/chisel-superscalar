package superscalar

import chisel3._
import chisel3.util._
import superscalar.common._
import org.chipsalliance.cde.config.Parameters

// 指令包
class InstructionBundle(implicit p: Parameters) extends SSBundle {
  val valid = Bool()
  val pc = UInt(ssParams.xlen.W)
  val inst = UInt(32.W)
  val rs1 = UInt(5.W)
  val rs2 = UInt(5.W)
  val rd = UInt(5.W)
  val imm = UInt(ssParams.xlen.W)
  val opcode = UInt(7.W)
  val funct3 = UInt(3.W)
  val funct7 = UInt(7.W)
  val aluOp = AluOp()
  val fuType = FUType()
  val useRs1 = Bool()
  val useRs2 = Bool()
  val useRd = Bool()
  val robIdx = UInt(log2Ceil(ssParams.robEntries).W)
}

// ROB 条目
class ROBEntry(implicit p: Parameters) extends SSBundle {
  val valid = Bool()
  val done = Bool()
  val pc = UInt(ssParams.xlen.W)
  val rd = UInt(5.W)
  val rdVal = UInt(ssParams.xlen.W)
  val exception = Bool()
  val exceptionCause = UInt(4.W)
}

// 重命名表条目
class RenameTableEntry(implicit p: Parameters) extends SSBundle {
  val valid = Bool()
  val physReg = UInt(log2Ceil(ssParams.numPhysRegs).W)
}

