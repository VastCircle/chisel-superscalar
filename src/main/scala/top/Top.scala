// package top

// import chisel3._
// import chisel3.util._
// import org.chipsalliance.cde.config.Parameters
// import superscalar.common._

// /**
//  * Top - 系统顶层模块
//  * 
//  * 包含：
//  * 1. CPU 核心 (Core)
//  * 2. 指令内存 (SimDRAM)
//  * 3. 数据内存 (SimDRAM) - TODO
//  * 4. UART 外设 (SimUART) - TODO
//  * 
//  * 用于 Verilator 仿真和测试
//  */
// class Top(implicit p: Parameters) extends SSModule {
//   val io = IO(new Bundle {
//     // ========== 初始化接口 ==========
//     val initPC = Input(UInt(ssParams.vaddrBitsExtended.W))
//     val start = Input(Bool())
    
//     // ========== UART 接口 ==========
//     // TODO: 添加 UART 接口
//     // val uart = new Bundle {
//     //   val tx = Output(Bool())
//     //   val rx = Input(Bool())
//     // }
    
//     // ========== 调试接口 ==========
//     val debug = new Bundle {
//       // Frontend 调试信息
//       val frontend = new Bundle {
//         val ftqStats = new Bundle {
//           val numValid = Output(UInt(log2Ceil(ssParams.ftqSize + 1).W))
//           val bpuPtr = Output(new superscalar.frontend.FtqPtr)
//           val ifuPtr = Output(new superscalar.frontend.FtqPtr)
//         }
//         val ifuStats = new Bundle {
//           val fetchCount = Output(UInt(32.W))
//           val cacheHits = Output(UInt(32.W))
//         }
//       }
      
//       // Backend 调试信息
//       val backend = new Bundle {
//         val robEmpty = Output(Bool())
//         val robFull = Output(Bool())
//       }
      
//       // 通用调试信息
//       val pc = Output(UInt(ssParams.vaddrBitsExtended.W))
//       val inst = Output(UInt(32.W))
//     }
//   })

//   // ========== 实例化 CPU 核心 ==========
//   val core = Module(new Core)
  
//   // 连接初始化信号
//   core.io.initPC := io.initPC
//   core.io.start := io.start

//   // ========== 实例化指令内存 (SimDRAM) ==========
//   // val imem = Module(new SimMemory(name = "imem", size = 64 * 1024))  // 64KB 指令内存
//   core.io.imem <> imem.io.mem

//   // ========== 实例化数据内存 (SimDRAM) ==========
//   // TODO: 当 LSU 实现后，连接数据内存
//   // val dmem = Module(new SimMemory(name = "dmem", size = 64 * 1024))  // 64KB 数据内存
//   // core.io.dmem <> dmem.io.mem

//   // ========== 实例化 UART 外设 ==========
//   // TODO: 添加 UART 外设
//   // val uart = Module(new SimpleUART)
//   // uart.io.write := false.B
//   // uart.io.wdata := 0.U
//   // io.uart.tx := true.B  // 默认高电平

//   // ========== 调试接口连接 ==========
// }

// /**
//  * SimMemory - 用于仿真的简单内存模块
//  * 
//  * 使用 DPI-C 接口连接到 C++ 侧的内存模型
//  * 支持字节、半字、字、双字访问
//  */
// // class SimMemory(name: String = "mem", size: Int = 64 * 1024)(implicit p: Parameters) extends SSModule {
// //   val io = IO(new Bundle {
// //     val mem = Flipped(new MemIO)
// //   })

// //   // 使用 SimDRAM 作为底层存储
// //   val dram = Module(new SimDRAM(size))
// //   dram.io.clock := clock
// //   dram.io.reset := reset

// //   // 状态机
// //   val sIdle :: sRead :: sWrite :: Nil = Enum(3)
// //   val state = RegInit(sIdle)

// //   // 保存的请求信息
// //   val savedAddr = RegInit(0.U(64.W))
// //   val savedData = RegInit(0.U(64.W))
// //   val savedSize = RegInit(0.U(3.W))
// //   val savedIsWrite = RegInit(false.B)

// //   // 默认输出
// //   io.mem.req.ready := false.B
// //   io.mem.resp.valid := false.B
// //   io.mem.resp.bits.data := 0.U

// //   // SimDRAM 默认输入
// //   dram.io.raddr := savedAddr
// //   dram.io.rvalid := false.B
// //   dram.io.waddr := savedAddr
// //   dram.io.wdata := savedData
// //   dram.io.wmask := 0.U
// //   dram.io.wvalid := false.B

// //   switch(state) {
// //     is(sIdle) {
// //       // 接收新请求
// //       io.mem.req.ready := true.B
      
// //       when(io.mem.req.valid) {
// //         savedAddr := io.mem.req.bits.addr
// //         savedData := io.mem.req.bits.writeData
// //         savedSize := io.mem.req.bits.size
// //         savedIsWrite := io.mem.req.bits.isWrite
        
// //         when(io.mem.req.bits.isWrite) {
// //           state := sWrite
// //         }.otherwise {
// //           state := sRead
// //         }
// //       }
// //     }

// //     is(sRead) {
// //       // 从 SimDRAM 读取数据
// //       dram.io.raddr := savedAddr
// //       dram.io.rvalid := true.B
      
// //       // 发送响应
// //       io.mem.resp.valid := true.B
// //       io.mem.resp.bits.data := dram.io.rdata
      
// //       when(io.mem.resp.ready) {
// //         state := sIdle
// //       }
// //     }

// //     is(sWrite) {
// //       // 写入 SimDRAM
// //       dram.io.waddr := savedAddr
// //       dram.io.wdata := io.mem.req.bits.writeData  // 使用 writeData 字段
// //       dram.io.wvalid := true.B
      
// //       // 根据 size 生成写掩码
// //       val wmask = MuxLookup(savedSize, 0xFF.U)(Seq(
// //         0.U -> 0x01.U,  // Byte
// //         1.U -> 0x03.U,  // Half-word
// //         2.U -> 0x0F.U,  // Word
// //         3.U -> 0xFF.U   // Double-word
// //       ))
// //       dram.io.wmask := wmask
      
// //       // 写操作完成，返回 Idle
// //       state := sIdle
// //     }
// //   }
// // }

// /**
//  * Top 工厂方法
//  */
// object Top {
//   def apply()(implicit p: Parameters): Top = new Top()
// }

// /**
//  * 生成 Verilog 的主程序
//  */
// object ElaborateTop extends App {
//   // 使用默认配置
//   implicit val p: Parameters = Parameters.empty.alterPartial({
//     case SSCoreParamsKey => SSCoreParams()
//   })

//   // 生成 Verilog
//   val verilog = chisel3.emitVerilog(new Top)
  
//   // 输出到文件
//   val outputFile = new java.io.PrintWriter("generated/Top.sv")
//   try {
//     outputFile.write(verilog)
//     println("Verilog generated successfully to generated/Top.sv")
//   } finally {
//     outputFile.close()
//   }
// }
