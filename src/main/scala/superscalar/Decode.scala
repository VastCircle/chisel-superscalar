package superscalar

import chisel3._
import chisel3.util._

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
  
  when(io.flush) {
    validReg.foreach(_ := false.B)
  }.elsewhen(io.fetchIn.fire) {
    for (i <- 0 until config.decodeWidth) {
      val inst = io.fetchIn.bits(i)
      decodeReg(i) := inst
      validReg(i) := inst.valid
      
      // 译码逻辑
      when(inst.valid) {
        // I-type 立即数
        val immI = Cat(Fill(52, inst.inst(31)), inst.inst(31, 20))
        // S-type 立即数
        val immS = Cat(Fill(52, inst.inst(31)), inst.inst(31, 25), inst.inst(11, 7))
        // U-type 立即数
        val immU = Cat(Fill(32, inst.inst(31)), inst.inst(31, 12), 0.U(12.W))
        
        decodeReg(i).imm := immI // 默认
        
        switch(inst.opcode) {
          is(OpCode.OP_IMM) {
            decodeReg(i).useRs1 := true.B
            decodeReg(i).useRd := true.B
            decodeReg(i).fuType := FUType.ALU
            decodeReg(i).imm := immI
            
            switch(inst.funct3) {
              is(0.U) { decodeReg(i).aluOp := AluOp.ADD }
              is(4.U) { decodeReg(i).aluOp := AluOp.XOR }
              is(6.U) { decodeReg(i).aluOp := AluOp.OR }
              is(7.U) { decodeReg(i).aluOp := AluOp.AND }
            }
          }
          is(OpCode.OP) {
            decodeReg(i).useRs1 := true.B
            decodeReg(i).useRs2 := true.B
            decodeReg(i).useRd := true.B
            decodeReg(i).fuType := FUType.ALU
            
            when(inst.funct7 === 0.U) {
              switch(inst.funct3) {
                is(0.U) { decodeReg(i).aluOp := AluOp.ADD }
                is(4.U) { decodeReg(i).aluOp := AluOp.XOR }
                is(6.U) { decodeReg(i).aluOp := AluOp.OR }
                is(7.U) { decodeReg(i).aluOp := AluOp.AND }
              }
            }.elsewhen(inst.funct7 === 0x20.U) {
              decodeReg(i).aluOp := AluOp.SUB
            }
          }
          is(OpCode.LOAD) {
            decodeReg(i).useRs1 := true.B
            decodeReg(i).useRd := true.B
            decodeReg(i).fuType := FUType.LSU
            decodeReg(i).imm := immI
          }
          is(OpCode.STORE) {
            decodeReg(i).useRs1 := true.B
            decodeReg(i).useRs2 := true.B
            decodeReg(i).fuType := FUType.LSU
            decodeReg(i).imm := immS
          }
          is(OpCode.LUI) {
            decodeReg(i).useRd := true.B
            decodeReg(i).fuType := FUType.ALU
            decodeReg(i).imm := immU
          }
        }
      }
    }
  }
  
  io.fetchIn.ready := io.decodeOut.ready || !validReg.asUInt.orR
  io.decodeOut.valid := validReg.asUInt.orR
  io.decodeOut.bits := decodeReg
}

