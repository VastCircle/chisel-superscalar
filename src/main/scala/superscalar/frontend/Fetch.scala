package superscalar.frontend

import chisel3._
import chisel3.util._
import superscalar._

// 取指模块
class FetchStage(implicit val config: SuperscalarConfig) extends Module {
  val io = IO(new Bundle {
    val pc = Output(UInt(config.xlen.W))
    val inst = Input(Vec(config.fetchWidth, UInt(32.W)))
    val instValid = Input(Vec(config.fetchWidth, Bool()))
    
    val fetchOut = Decoupled(Vec(config.fetchWidth, new InstructionBundle))
    
    // 分支预测接口
    val branchTarget = Input(UInt(config.xlen.W))
    val branchTaken = Input(Bool())
    val flush = Input(Bool())
  })

  val pcReg = RegInit(0x80000000L.U(config.xlen.W))
  
  // PC 更新逻辑
  when(io.flush) {
    pcReg := io.branchTarget
  }.elsewhen(io.fetchOut.fire) {
    pcReg := pcReg + (config.fetchWidth * 4).U
  }
  
  io.pc := pcReg
  
  // 生成取指输出
  val fetchedInsts = Wire(Vec(config.fetchWidth, new InstructionBundle))
  
  for (i <- 0 until config.fetchWidth) {
    fetchedInsts(i).valid := io.instValid(i)
    fetchedInsts(i).pc := pcReg + (i * 4).U
    fetchedInsts(i).inst := io.inst(i)
    
    // 解析指令字段
    fetchedInsts(i).opcode := io.inst(i)(6, 0)
    fetchedInsts(i).rd := io.inst(i)(11, 7)
    fetchedInsts(i).funct3 := io.inst(i)(14, 12)
    fetchedInsts(i).rs1 := io.inst(i)(19, 15)
    fetchedInsts(i).rs2 := io.inst(i)(24, 20)
    fetchedInsts(i).funct7 := io.inst(i)(31, 25)
    
    // 默认值
    fetchedInsts(i).imm := 0.U
    fetchedInsts(i).aluOp := AluOp.ADD
    fetchedInsts(i).fuType := FUType.ALU
    fetchedInsts(i).useRs1 := false.B
    fetchedInsts(i).useRs2 := false.B
    fetchedInsts(i).useRd := false.B
    fetchedInsts(i).robIdx := 0.U
  }
  
  io.fetchOut.valid := io.instValid.asUInt.orR
  io.fetchOut.bits := fetchedInsts
}

