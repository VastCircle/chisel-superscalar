package superscalar.backend

import chisel3._
import chisel3.util._
import superscalar.{SuperscalarConfig, InstructionBundle, AluOp, FUType}

// ALU 执行单元
class ALU(implicit val config: SuperscalarConfig) extends Module {
  val io = IO(new Bundle {
    val in = Flipped(Decoupled(new InstructionBundle))
    val rs1Data = Input(UInt(config.xlen.W))
    val rs2Data = Input(UInt(config.xlen.W))
    val out = Decoupled(new InstructionBundle)
    val result = Output(UInt(config.xlen.W))
  })

  val instReg = RegInit(0.U.asTypeOf(new InstructionBundle))
  val validReg = RegInit(false.B)
  val resultReg = RegInit(0.U(config.xlen.W))
  
  when(io.in.fire) {
    instReg := io.in.bits
    validReg := true.B
    
    val src1 = io.rs1Data
    val src2 = Mux(io.in.bits.useRs2, io.rs2Data, io.in.bits.imm)
    
    // ALU 运算
    resultReg := MuxLookup(io.in.bits.aluOp.asUInt, 0.U)(Seq(
      AluOp.ADD.asUInt  -> (src1 + src2),
      AluOp.SUB.asUInt  -> (src1 - src2),
      AluOp.AND.asUInt  -> (src1 & src2),
      AluOp.OR.asUInt   -> (src1 | src2),
      AluOp.XOR.asUInt  -> (src1 ^ src2),
      AluOp.SLT.asUInt  -> (src1.asSInt < src2.asSInt).asUInt,
      AluOp.SLTU.asUInt -> (src1 < src2).asUInt,
      AluOp.SLL.asUInt  -> (src1 << src2(5, 0)),
      AluOp.SRL.asUInt  -> (src1 >> src2(5, 0)),
      AluOp.SRA.asUInt  -> (src1.asSInt >> src2(5, 0)).asUInt
    ))
  }.elsewhen(io.out.fire) {
    validReg := false.B
  }
  
  io.in.ready := !validReg || io.out.fire
  io.out.valid := validReg
  io.out.bits := instReg
  io.result := resultReg
}

// 执行阶段
class ExecuteStage(implicit val config: SuperscalarConfig) extends Module {
  val io = IO(new Bundle {
    val issueIn = Vec(config.issueWidth, Flipped(Decoupled(new InstructionBundle)))
    val executeOut = Vec(config.numALUs, Decoupled(new InstructionBundle))
    val results = Vec(config.numALUs, Output(UInt(config.xlen.W)))
    
    // 寄存器读接口
    val rs1Addr = Vec(config.issueWidth, Output(UInt(5.W)))
    val rs1Data = Vec(config.issueWidth, Input(UInt(config.xlen.W)))
    val rs2Addr = Vec(config.issueWidth, Output(UInt(5.W)))
    val rs2Data = Vec(config.issueWidth, Input(UInt(config.xlen.W)))
  })

  val alus = Seq.fill(config.numALUs)(Module(new ALU))
  
  // 简单的调度：将指令分配给空闲的 ALU
  for (i <- 0 until config.numALUs) {
    if (i < config.issueWidth) {
      alus(i).io.in <> io.issueIn(i)
      io.rs1Addr(i) := io.issueIn(i).bits.rs1
      io.rs2Addr(i) := io.issueIn(i).bits.rs2
      alus(i).io.rs1Data := io.rs1Data(i)
      alus(i).io.rs2Data := io.rs2Data(i)
    } else {
      alus(i).io.in.valid := false.B
      alus(i).io.in.bits := DontCare
      alus(i).io.rs1Data := 0.U
      alus(i).io.rs2Data := 0.U
    }
    
    io.executeOut(i) <> alus(i).io.out
    io.results(i) := alus(i).io.result
  }
  
  // 未使用的读端口
  for (i <- config.numALUs until config.issueWidth) {
    io.rs1Addr(i) := 0.U
    io.rs2Addr(i) := 0.U
  }
}

