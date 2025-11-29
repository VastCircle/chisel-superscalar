package superscalar.backend

import chisel3._
import chisel3.util._
import superscalar.SuperscalarConfig
import superscalar.InstructionBundle

// 发射队列（简化版）
class IssueQueue(implicit val config: SuperscalarConfig) extends Module {
  val io = IO(new Bundle {
    val enq = Flipped(Decoupled(Vec(config.issueWidth, new InstructionBundle)))
    val deq = Vec(config.issueWidth, Decoupled(new InstructionBundle))
    val flush = Input(Bool())
    
    // 寄存器状态
    val regReady = Input(Vec(config.numPhysRegs, Bool()))
  })

  // 简化：使用 Queue 实现
  val queue = Module(new Queue(Vec(config.issueWidth, new InstructionBundle), config.iqDepth))
  
  queue.io.enq <> io.enq
  
  // 将队列输出连接到各个发射端口
  for (i <- 0 until config.issueWidth) {
    when(queue.io.deq.valid && i.U < config.issueWidth.U) {
      io.deq(i).valid := queue.io.deq.bits(i).valid
      io.deq(i).bits := queue.io.deq.bits(i)
    }.otherwise {
      io.deq(i).valid := false.B
      io.deq(i).bits := DontCare
    }
  }
  
  // Queue 的 dequeue ready 信号：当至少有一个发射端口 ready 时
  queue.io.deq.ready := io.deq.map(_.ready).reduce(_ || _)
  
  when(io.flush) {
    queue.reset := true.B
  }
}

// 发射阶段
class IssueStage(implicit val config: SuperscalarConfig) extends Module {
  val io = IO(new Bundle {
    val decodeIn = Flipped(Decoupled(Vec(config.decodeWidth, new InstructionBundle)))
    val issueOut = Vec(config.issueWidth, Decoupled(new InstructionBundle))
    val flush = Input(Bool())
    
    // ROB 分配接口
    val robAllocReq = Output(UInt(log2Ceil(config.decodeWidth + 1).W))
    val robAllocGrant = Input(Bool())
    val robIdxBase = Input(UInt(log2Ceil(config.robEntries).W))
  })

  val issueQueue = Module(new IssueQueue)
  
  // 为指令分配 ROB 条目
  val allocatedInsts = Wire(Vec(config.decodeWidth, new InstructionBundle))
  for (i <- 0 until config.decodeWidth) {
    allocatedInsts(i) := io.decodeIn.bits(i)
    when(io.decodeIn.bits(i).valid && io.robAllocGrant) {
      allocatedInsts(i).robIdx := io.robIdxBase + i.U
    }
  }
  
  io.robAllocReq := PopCount(io.decodeIn.bits.map(_.valid))
  
  issueQueue.io.enq.valid := io.decodeIn.valid && io.robAllocGrant
  issueQueue.io.enq.bits := allocatedInsts
  issueQueue.io.flush := io.flush
  issueQueue.io.regReady := VecInit(Seq.fill(config.numPhysRegs)(true.B))
  
  io.decodeIn.ready := issueQueue.io.enq.ready && io.robAllocGrant
  io.issueOut <> issueQueue.io.deq
}
