package superscalar.backend

import chisel3._
import chisel3.util._
import superscalar._
import superscalar.frontend._


/**
 * 后端测试顶层：绕过前端，直接提供指令给后端测试
 * 
 * 这个模块用于单独测试后端功能，无需前端的取指、分支预测等复杂逻辑
 */
class BackendTestHarness(implicit val config: SuperscalarConfig) extends Module {
  val io = IO(new Bundle {
    // 指令注入接口
    val injectEn = Input(Bool())
    val injectInsts = Input(Vec(config.fetchWidth, UInt(32.W)))
    val injectPCs = Input(Vec(config.fetchWidth, UInt(config.xlen.W)))
    val injectValid = Input(Vec(config.fetchWidth, Bool()))
    
    // 数据内存接口
    val dmem = new Bundle {
      val addr = Output(UInt(config.xlen.W))
      val writeData = Output(UInt(config.xlen.W))
      val writeEn = Output(Bool())
      val readEn = Output(Bool())
      val readData = Input(UInt(config.xlen.W))
    }
    
    // 调试接口
    val debug = new Bundle {
      val commitValid = Output(Vec(config.commitWidth, Bool()))
      val commitPC = Output(Vec(config.commitWidth, UInt(config.xlen.W)))
      val commitInst = Output(Vec(config.commitWidth, UInt(32.W)))
      val regWriteEn = Output(Vec(config.commitWidth, Bool()))
      val regWriteAddr = Output(Vec(config.commitWidth, UInt(5.W)))
      val regWriteData = Output(Vec(config.commitWidth, UInt(config.xlen.W)))
    }
    
    // 状态接口
    val busy = Output(Bool())  // 后端是否忙碌
  })
  
  // 实例化后端
  val backend = Module(new Backend)
  
  // ========== 指令注入逻辑 ==========
  val injectQueue = Module(new Queue(Vec(config.fetchWidth, new FrontendPacket), entries = 8))
  
  // 注入指令到队列
  injectQueue.io.enq.valid := io.injectEn
  for (i <- 0 until config.fetchWidth) {
    injectQueue.io.enq.bits(i).valid := io.injectValid(i)
    injectQueue.io.enq.bits(i).pc := io.injectPCs(i)
    injectQueue.io.enq.bits(i).inst := io.injectInsts(i)
    injectQueue.io.enq.bits(i).predTaken := false.B
    injectQueue.io.enq.bits(i).predTarget := 0.U
  }
  
  // 连接队列输出到后端
  backend.io.fromFrontend <> injectQueue.io.deq
  
  // ========== 后端反馈（忽略刷新信号） ==========
  // 在测试环境中，我们不需要处理分支预测错误的刷新
  // 所以忽略 backend.io.toFrontend 的信号
  
  // ========== 数据内存接口 ==========
  io.dmem <> backend.io.dmem
  
  // ========== 调试接口 ==========
  io.debug.commitValid := backend.io.debug.commitValid
  io.debug.commitPC := backend.io.debug.commitPC
  
  // 从 ROB 获取更多调试信息（需要访问内部状态）
  // 这里简化处理，只输出基本信息
  for (i <- 0 until config.commitWidth) {
    io.debug.commitInst(i) := 0.U  // 需要从 ROB 获取
    io.debug.regWriteEn(i) := backend.io.debug.commitValid(i)
    io.debug.regWriteAddr(i) := 0.U  // 需要从 ROB 获取
    io.debug.regWriteData(i) := 0.U  // 需要从 ROB 获取
  }
  
  // ========== 状态指示 ==========
  io.busy := !injectQueue.io.enq.ready || backend.io.fromFrontend.valid
}

/**
 * 简单的指令提供器：用于生成测试指令序列
 * 
 * 这个模块可以自动生成一系列指令来测试后端
 */
class SimpleInstructionProvider(implicit val config: SuperscalarConfig) extends Module {
  val io = IO(new Bundle {
    val start = Input(Bool())
    val done = Output(Bool())
    
    // 连接到 BackendTestHarness
    val injectEn = Output(Bool())
    val injectInsts = Output(Vec(config.fetchWidth, UInt(32.W)))
    val injectPCs = Output(Vec(config.fetchWidth, UInt(config.xlen.W)))
    val injectValid = Output(Vec(config.fetchWidth, Bool()))
  })
  
  // 状态机
  val sIdle :: sRunning :: sDone :: Nil = Enum(3)
  val state = RegInit(sIdle)
  
  // 程序计数器和指令计数器
  val pc = RegInit(0x80000000L.U(config.xlen.W))
  val instCnt = RegInit(0.U(8.W))
  val maxInsts = 16.U  // 最多发射 16 条指令
  
  // 默认输出
  io.injectEn := false.B
  io.done := (state === sDone)
  
  for (i <- 0 until config.fetchWidth) {
    io.injectInsts(i) := 0.U
    io.injectPCs(i) := 0.U
    io.injectValid(i) := false.B
  }
  
  switch(state) {
    is(sIdle) {
      when(io.start) {
        state := sRunning
        instCnt := 0.U
        pc := 0x80000000L.U
      }
    }
    
    is(sRunning) {
      when(instCnt < maxInsts) {
        io.injectEn := true.B
        
        // 生成测试指令
        for (i <- 0 until config.fetchWidth) {
          when(instCnt + i.U < maxInsts) {
            io.injectValid(i) := true.B
            io.injectPCs(i) := pc + (i * 4).U
            
            // 根据指令计数生成不同的指令
            val idx = instCnt + i.U
            io.injectInsts(i) := MuxLookup(idx, 0x00000013.U)(Seq(
              // addi x1, x0, 10    (x1 = 10)
              0.U -> 0x00A00093.U,
              // addi x2, x0, 20    (x2 = 20)
              1.U -> 0x01400113.U,
              // add x3, x1, x2     (x3 = x1 + x2 = 30)
              2.U -> 0x002081B3.U,
              // sub x4, x3, x1     (x4 = x3 - x1 = 20)
              3.U -> 0x40118233.U,
              // xor x5, x1, x2     (x5 = x1 ^ x2)
              4.U -> 0x0020C2B3.U,
              // or  x6, x1, x2     (x6 = x1 | x2)
              5.U -> 0x0020E333.U,
              // and x7, x1, x2     (x7 = x1 & x2)
              6.U -> 0x0020F3B3.U,
              // addi x8, x0, 1     (x8 = 1)
              7.U -> 0x00100413.U,
              // addi x9, x0, 2     (x9 = 2)
              8.U -> 0x00200493.U,
              // add x10, x8, x9    (x10 = 3)
              9.U -> 0x00940533.U,
              // addi x11, x10, 5   (x11 = 8)
              10.U -> 0x00550593.U,
              // sub x12, x11, x8   (x12 = 7)
              11.U -> 0x40858633.U,
              // xor x13, x12, x11  (x13 = 7 ^ 8 = 15)
              12.U -> 0x00B646B3.U,
              // or  x14, x13, x10  (x14 = 15 | 3 = 15)
              13.U -> 0x00A6E733.U,
              // and x15, x14, x11  (x15 = 15 & 8 = 8)
              14.U -> 0x00B777B3.U,
              // addi x16, x0, 100  (x16 = 100)
              15.U -> 0x06400813.U
            ))
          }
        }
        
        instCnt := instCnt + config.fetchWidth.U
        pc := pc + (config.fetchWidth * 4).U
      }.otherwise {
        state := sDone
      }
    }
    
    is(sDone) {
      // 保持 done 状态
    }
  }
}

/**
 * 完整的后端测试顶层：包含指令提供器和后端测试模块
 */
class BackendTestTop(implicit val config: SuperscalarConfig) extends Module {
  val io = IO(new Bundle {
    val start = Input(Bool())
    val done = Output(Bool())
    
    // 数据内存接口
    val dmem = new Bundle {
      val addr = Output(UInt(config.xlen.W))
      val writeData = Output(UInt(config.xlen.W))
      val writeEn = Output(Bool())
      val readEn = Output(Bool())
      val readData = Input(UInt(config.xlen.W))
    }
    
    // 调试接口
    val debug = new Bundle {
      val commitValid = Output(Vec(config.commitWidth, Bool()))
      val commitPC = Output(Vec(config.commitWidth, UInt(config.xlen.W)))
      val commitInst = Output(Vec(config.commitWidth, UInt(32.W)))
    }
  })
  
  // 实例化模块
  val provider = Module(new SimpleInstructionProvider)
  val harness = Module(new BackendTestHarness)
  
  // 连接指令提供器到测试模块
  provider.io.start := io.start
  io.done := provider.io.done
  
  harness.io.injectEn := provider.io.injectEn
  harness.io.injectInsts := provider.io.injectInsts
  harness.io.injectPCs := provider.io.injectPCs
  harness.io.injectValid := provider.io.injectValid
  
  // 连接数据内存
  io.dmem <> harness.io.dmem
  
  // 连接调试接口
  io.debug.commitValid := harness.io.debug.commitValid
  io.debug.commitPC := harness.io.debug.commitPC
  io.debug.commitInst := harness.io.debug.commitInst
}

/**
 * 使用说明：
 * 
 * 1. 基本用法：
 *    val testHarness = Module(new BackendTestHarness)
 *    // 手动注入指令
 *    testHarness.io.injectEn := true.B
 *    testHarness.io.injectInsts(0) := 0x00A00093.U  // addi x1, x0, 10
 *    testHarness.io.injectValid(0) := true.B
 *    testHarness.io.injectPCs(0) := 0x80000000.U
 * 
 * 2. 使用自动测试：
 *    val testTop = Module(new BackendTestTop)
 *    testTop.io.start := true.B
 *    // 等待 testTop.io.done
 * 
 * 3. 生成 Verilog：
 *    mill superscalar.compile
 *    // 在你的 GenerateVerilog 中使用 BackendTestTop
 * 
 * 4. 调试：
 *    - 观察 io.debug.commitValid 查看指令提交
 *    - 观察 io.debug.commitPC 查看提交的 PC
 *    - 观察 io.debug.regWriteEn/Addr/Data 查看寄存器写入
 */

