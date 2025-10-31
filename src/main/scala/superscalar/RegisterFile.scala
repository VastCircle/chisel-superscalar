package superscalar

import chisel3._
import chisel3.util._

// 寄存器文件
class RegisterFile(implicit val config: SuperscalarConfig) extends Module {
  val io = IO(new Bundle {
    // 读端口
    val rs1Addr = Input(Vec(config.issueWidth, UInt(5.W)))
    val rs1Data = Output(Vec(config.issueWidth, UInt(config.xlen.W)))
    val rs2Addr = Input(Vec(config.issueWidth, UInt(5.W)))
    val rs2Data = Output(Vec(config.issueWidth, UInt(config.xlen.W)))
    
    // 写端口
    val writeEn = Input(Vec(config.commitWidth, Bool()))
    val writeAddr = Input(Vec(config.commitWidth, UInt(5.W)))
    val writeData = Input(Vec(config.commitWidth, UInt(config.xlen.W)))
  })

  val regs = RegInit(VecInit(Seq.fill(32)(0.U(config.xlen.W))))
  
  // 读端口
  for (i <- 0 until config.issueWidth) {
    io.rs1Data(i) := Mux(io.rs1Addr(i) === 0.U, 0.U, regs(io.rs1Addr(i)))
    io.rs2Data(i) := Mux(io.rs2Addr(i) === 0.U, 0.U, regs(io.rs2Addr(i)))
  }
  
  // 写端口（x0 不可写）
  for (i <- 0 until config.commitWidth) {
    when(io.writeEn(i) && io.writeAddr(i) =/= 0.U) {
      regs(io.writeAddr(i)) := io.writeData(i)
    }
  }
}

