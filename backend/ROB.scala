package superscalar.backend

import chisel3._
import chisel3.util._
import superscalar.SuperscalarConfig
import superscalar.InstructionBundle

// ROB 条目
class ROBEntry(implicit val config: SuperscalarConfig) extends Bundle {
  val valid = Bool()
  val done = Bool()
  val rd = UInt(5.W)
  val rdVal = UInt(config.xlen.W)
  val pc = UInt(config.xlen.W)
}

// 重排序缓冲区（ROB）
class ReorderBuffer(implicit val config: SuperscalarConfig) extends Module {
  val io = IO(new Bundle {
    // 分配接口
    val allocReq = Input(UInt(log2Ceil(config.decodeWidth + 1).W))
    val allocGrant = Output(Bool())
    val allocIdx = Output(UInt(log2Ceil(config.robEntries).W))
    
    // 写回接口
    val writebacks = Vec(config.numALUs, Flipped(Valid(new Bundle {
      val robIdx = UInt(log2Ceil(config.robEntries).W)
      val data = UInt(config.xlen.W)
      val rd = UInt(5.W)
    })))
    
    // 提交接口
    val commit = Output(Vec(config.commitWidth, Valid(new Bundle {
      val rd = UInt(5.W)
      val data = UInt(config.xlen.W)
      val pc = UInt(config.xlen.W)
    })))
    
    // 刷新
    val flush = Input(Bool())
  })

  val entries = RegInit(VecInit(Seq.fill(config.robEntries)(0.U.asTypeOf(new ROBEntry))))
  val head = RegInit(0.U(log2Ceil(config.robEntries).W))
  val tail = RegInit(0.U(log2Ceil(config.robEntries).W))
  val count = RegInit(0.U(log2Ceil(config.robEntries + 1).W))
  
  // 分配逻辑
  val freeEntries = config.robEntries.U - count
  io.allocGrant := freeEntries >= io.allocReq
  io.allocIdx := tail
  
  when(io.allocGrant && io.allocReq > 0.U) {
    tail := (tail + io.allocReq) % config.robEntries.U
    count := count + io.allocReq
    
    for (i <- 0 until config.decodeWidth) {
      val idx = (tail + i.U) % config.robEntries.U
      when(i.U < io.allocReq) {
        entries(idx).valid := true.B
        entries(idx).done := false.B
      }
    }
  }
  
  // 写回逻辑
  for (wb <- io.writebacks) {
    when(wb.valid) {
      entries(wb.bits.robIdx).done := true.B
      entries(wb.bits.robIdx).rdVal := wb.bits.data
      entries(wb.bits.robIdx).rd := wb.bits.rd
    }
  }
  
  // 提交逻辑
  for (i <- 0 until config.commitWidth) {
    val idx = (head + i.U) % config.robEntries.U
    val canCommit = entries(idx).valid && entries(idx).done && (i.U < count)
    
    io.commit(i).valid := canCommit
    io.commit(i).bits.rd := entries(idx).rd
    io.commit(i).bits.data := entries(idx).rdVal
    io.commit(i).bits.pc := entries(idx).pc
    
    when(canCommit) {
      entries(idx).valid := false.B
    }
  }
  
  val numCommits = PopCount(io.commit.map(_.valid))
  when(numCommits > 0.U) {
    head := (head + numCommits) % config.robEntries.U
    count := count - numCommits
  }
  
  // 刷新
  when(io.flush) {
    entries.foreach { e =>
      e.valid := false.B
      e.done := false.B
    }
    head := 0.U
    tail := 0.U
    count := 0.U
  }
}

