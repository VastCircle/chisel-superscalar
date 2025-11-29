package superscalar.backend

import chisel3._
import chisel3.util._
import superscalar.{SuperscalarConfig, InstructionBundle, OpCode, AluOp, FUType}

// 译码模块
class DecodeStage(implicit val config: SuperscalarConfig) extends Module {
  val io = IO(new Bundle {
    val fetchIn = Flipped(Decoupled(Vec(config.decodeWidth, new InstructionBundle)))
    val decodeOut = Decoupled(Vec(config.decodeWidth, new InstructionBundle))
    val flush = Input(Bool())
  })

  // 简单的流水线寄存器
  val decodeReg = RegInit(VecInit(Seq.fill(config.decodeWidth)(0.U.asTypeOf(new InstructionBundle))))
  val validReg = RegInit(VecInit(Seq.fill(config.decodeWidth)(false.B)))
  
  io.fetchIn.ready := io.decodeOut.ready || !validReg.asUInt.orR
  io.decodeOut.valid := validReg.asUInt.orR
  io.decodeOut.bits := decodeReg

}

