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
    val rs1_addr = Input(Vec(ssParams.issueWidth, UInt(5.W)))
    val rs1_data = Output(Vec(ssParams.issueWidth, UInt(ssParams.xlen.W)))
    val rs2_addr = Input(Vec(ssParams.issueWidth, UInt(5.W)))
    val rs2_data = Output(Vec(ssParams.issueWidth, UInt(ssParams.xlen.W)))

    // 写端口
    val write_en = Input(Vec(ssParams.commitWidth, Bool()))
    val write_addr = Input(Vec(ssParams.commitWidth, UInt(5.W)))
    val write_data = Input(Vec(ssParams.commitWidth, UInt(ssParams.xlen.W)))
  })

  val regs = RegInit(VecInit(Seq.fill(32)(0.U(ssParams.xlen.W))))

  // 读端口
  for (i <- 0 until ssParams.issueWidth) {
    io.rs1_data(i) := Mux(io.rs1_addr(i) === 0.U, 0.U, regs(io.rs1_addr(i)))
    io.rs2_data(i) := Mux(io.rs2_addr(i) === 0.U, 0.U, regs(io.rs2_addr(i)))
  }

  // 写端口（x0 不可写）
  for (i <- 0 until ssParams.commitWidth) {
    when(io.write_en(i) && io.write_addr(i) =/= 0.U) {
      regs(io.write_addr(i)) := io.write_data(i)
    }
  }
}

