package superscalar.frontend

import chisel3._
import chisel3.util._
import superscalar._

// 前端输出的指令包
class FrontendPacket(implicit val config: SuperscalarConfig) extends Bundle {
  val valid = Bool()
  val pc = UInt(config.xlen.W)
  val inst = UInt(32.W)
  val predTaken = Bool()         // 预测是否跳转
  val predTarget = UInt(config.xlen.W)  // 预测的跳转目标
}

// 简单的分支历史表（BHT）- 用于分支预测
class BranchHistoryTable(numEntries: Int = 256)(implicit val config: SuperscalarConfig) extends Module {
  val io = IO(new Bundle {
    // 查询接口
    val queryPC = Input(UInt(config.xlen.W))
    val prediction = Output(Bool())
    
    // 更新接口
    val updateValid = Input(Bool())
    val updatePC = Input(UInt(config.xlen.W))
    val updateTaken = Input(Bool())
  })
  
  // 2-bit 饱和计数器
  val bht = RegInit(VecInit(Seq.fill(numEntries)(0.U(2.W))))
  
  // 查询
  val queryIdx = (io.queryPC >> 2.U)(log2Ceil(numEntries)-1, 0)
  io.prediction := bht(queryIdx)(1)  // 最高位表示预测结果
  
  // 更新
  when(io.updateValid) {
    val updateIdx = (io.updatePC >> 2.U)(log2Ceil(numEntries)-1, 0)
    val counter = bht(updateIdx)
    
    when(io.updateTaken) {
      // 分支跳转，增加计数器（饱和到3）
      bht(updateIdx) := Mux(counter === 3.U, 3.U, counter + 1.U)
    }.otherwise {
      // 分支不跳转，减少计数器（饱和到0）
      bht(updateIdx) := Mux(counter === 0.U, 0.U, counter - 1.U)
    }
  }
}

// 分支目标缓冲（BTB）- 简化版
class BranchTargetBuffer(numEntries: Int = 128)(implicit val config: SuperscalarConfig) extends Module {
  val io = IO(new Bundle {
    // 查询接口
    val queryPC = Input(UInt(config.xlen.W))
    val hit = Output(Bool())
    val target = Output(UInt(config.xlen.W))
    
    // 更新接口
    val updateValid = Input(Bool())
    val updatePC = Input(UInt(config.xlen.W))
    val updateTarget = Input(UInt(config.xlen.W))
  })
  
  val valid = RegInit(VecInit(Seq.fill(numEntries)(false.B)))
  val tags = Reg(Vec(numEntries, UInt((config.xlen - log2Ceil(numEntries) - 2).W)))
  val targets = Reg(Vec(numEntries, UInt(config.xlen.W)))
  
  val queryIdx = (io.queryPC >> 2.U)(log2Ceil(numEntries)-1, 0)
  val queryTag = io.queryPC(config.xlen-1, log2Ceil(numEntries)+2)
  
  io.hit := valid(queryIdx) && (tags(queryIdx) === queryTag)
  io.target := targets(queryIdx)
  
  // 更新
  when(io.updateValid) {
    val updateIdx = (io.updatePC >> 2.U)(log2Ceil(numEntries)-1, 0)
    val updateTag = io.updatePC(config.xlen-1, log2Ceil(numEntries)+2)
    
    valid(updateIdx) := true.B
    tags(updateIdx) := updateTag
    targets(updateIdx) := io.updateTarget
  }
}

// 前端模块：取指 + 分支预测
class Frontend(implicit val config: SuperscalarConfig) extends Module {
  val io = IO(new Bundle {
    // 指令内存接口
    val imem = new Bundle {
      val addr = Output(UInt(config.xlen.W))
      val inst = Input(Vec(config.fetchWidth, UInt(32.W)))
      val valid = Input(Vec(config.fetchWidth, Bool()))
    }
    
    // 输出到后端
    val toBackend = Decoupled(Vec(config.fetchWidth, new FrontendPacket))
    
    // 来自后端的反馈（分支错误预测等）
    val fromBackend = Input(new Bundle {
      val flush = Bool()
      val redirectPC = UInt(config.xlen.W)
      val branchUpdate = Valid(new Bundle {
        val pc = UInt(config.xlen.W)
        val taken = Bool()
        val target = UInt(config.xlen.W)
      })
    })
  })
  
  // PC 寄存器
  val pc = RegInit(0x80000000L.U(config.xlen.W))
  val nextPC = WireDefault(pc + (config.fetchWidth * 4).U)
  
  // // 分支预测器
  val bht = Module(new BranchHistoryTable())
  val btb = Module(new BranchTargetBuffer())
  
  // 查询分支预测
  bht.io.queryPC := pc
  btb.io.queryPC := pc
  
  val predTaken = bht.io.prediction && btb.io.hit
  val predTarget = btb.io.target
  
  // 更新分支预测器
  bht.io.updateValid := io.fromBackend.branchUpdate.valid
  bht.io.updatePC := io.fromBackend.branchUpdate.bits.pc
  bht.io.updateTaken := io.fromBackend.branchUpdate.bits.taken
  
  btb.io.updateValid := io.fromBackend.branchUpdate.valid && io.fromBackend.branchUpdate.bits.taken
  btb.io.updatePC := io.fromBackend.branchUpdate.bits.pc
  btb.io.updateTarget := io.fromBackend.branchUpdate.bits.target
  
  // PC 更新逻辑
  when(io.fromBackend.flush) {
    // 分支预测错误，使用后端提供的 PC
    nextPC := io.fromBackend.redirectPC
  }.elsewhen(predTaken && io.toBackend.ready) {
    // 预测跳转
    nextPC := predTarget
  }.elsewhen(io.toBackend.ready) {
    // 顺序取指
    nextPC := pc + (config.fetchWidth * 4).U
  }
  
  when(io.toBackend.ready || io.fromBackend.flush) {
    pc := nextPC
  }
  
  // 输出指令包
  io.imem.addr := pc
  
  val fetchPackets = Wire(Vec(config.fetchWidth, new FrontendPacket))
  for (i <- 0 until config.fetchWidth) {
    fetchPackets(i).valid := io.imem.valid(i) && !io.fromBackend.flush
    fetchPackets(i).pc := pc + (i * 4).U
    fetchPackets(i).inst := io.imem.inst(i)
    fetchPackets(i).predTaken := predTaken && (i.U === 0.U)  // 简化：只有第一条指令可能是分支
    fetchPackets(i).predTarget := predTarget
  }
  
  io.toBackend.valid := io.imem.valid.reduce(_ || _) && !io.fromBackend.flush
  io.toBackend.bits := fetchPackets


}

