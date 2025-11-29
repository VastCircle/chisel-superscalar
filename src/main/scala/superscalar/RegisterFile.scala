package superscalar

import chisel3._
import chisel3.util._
import superscalar.common._
import org.chipsalliance.cde.config.Parameters
// import superscalar.frontend.ICacheTest

// 寄存器文件
class RegisterFile(implicit p: Parameters) extends SSModule {
  val io = IO(new Bundle {
    // 读端口
    val rs1Addr = Input(Vec(ssParams.issueWidth, UInt(5.W)))
    val rs1Data = Output(Vec(ssParams.issueWidth, UInt(ssParams.xlen.W)))
    val rs2Addr = Input(Vec(ssParams.issueWidth, UInt(5.W)))
    val rs2Data = Output(Vec(ssParams.issueWidth, UInt(ssParams.xlen.W)))
    
    // 写端口
    val writeEn = Input(Vec(ssParams.commitWidth, Bool()))
    val writeAddr = Input(Vec(ssParams.commitWidth, UInt(5.W)))
    val writeData = Input(Vec(ssParams.commitWidth, UInt(ssParams.xlen.W)))
  })

  val regs = RegInit(VecInit(Seq.fill(32)(0.U(ssParams.xlen.W))))
  
  // 读端口
  for (i <- 0 until ssParams.issueWidth) {
    io.rs1Data(i) := Mux(io.rs1Addr(i) === 0.U, 0.U, regs(io.rs1Addr(i)))
    io.rs2Data(i) := Mux(io.rs2Addr(i) === 0.U, 0.U, regs(io.rs2Addr(i)))
  }
  
  // 写端口（x0 不可写）
  for (i <- 0 until ssParams.commitWidth) {
    when(io.writeEn(i) && io.writeAddr(i) =/= 0.U) {
      regs(io.writeAddr(i)) := io.writeData(i)
    }
  }
}

