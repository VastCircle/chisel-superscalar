package superscalar

import chisel3._
import chisel3.util._
import superscalar.frontend._

// 使用统一 AXI 内存接口的处理器核心
class SuperscalarCoreWithAXI(implicit val config: SuperscalarConfig) extends Module {
  val io = IO(new Bundle {
    // AXI 内存接口
    val mem = new AXI4LiteMaster(config.xlen, config.xlen)
    
    // 调试接口
    val debug = new Bundle {
      val pc = Output(UInt(config.xlen.W))
      val commitValid = Output(Vec(config.commitWidth, Bool()))
      val commitPC = Output(Vec(config.commitWidth, UInt(config.xlen.W)))
    }
  })

  // 实例化前端和后端
  val frontend = Module(new Frontend)
  val backend = Module(new Backend)
  val memArbiter = Module(new MemoryArbiter)
  
  // ========== 前端到内存仲裁器 ==========
  // 将前端的取指请求转换为内存请求
  val ifetchReq = Wire(Decoupled(new Bundle {
    val addr = UInt(config.xlen.W)
  }))
  
  ifetchReq.valid := true.B  // 前端总是准备好取指
  ifetchReq.bits.addr := frontend.io.imem.addr
  memArbiter.io.ireq <> ifetchReq
  
  // 将内存响应转换为前端需要的格式
  frontend.io.imem.inst := memArbiter.io.iresp.bits.data
  frontend.io.imem.valid := memArbiter.io.iresp.bits.valid
  memArbiter.io.iresp.ready := frontend.io.toBackend.ready
  
  // ========== 前端到后端 ==========
  frontend.io.toBackend <> backend.io.fromFrontend
  frontend.io.fromBackend <> backend.io.toFrontend
  
  // ========== 后端到内存仲裁器 ==========
  // 数据内存访问
  val dmemReq = Wire(Decoupled(new MemReq))
  dmemReq.valid := backend.io.dmem.readEn || backend.io.dmem.writeEn
  dmemReq.bits.valid := backend.io.dmem.readEn || backend.io.dmem.writeEn
  dmemReq.bits.addr := backend.io.dmem.addr
  dmemReq.bits.isWrite := backend.io.dmem.writeEn
  dmemReq.bits.writeData := backend.io.dmem.writeData
  dmemReq.bits.size := 3.U  // dword
  
  memArbiter.io.dreq <> dmemReq
  backend.io.dmem.readData := memArbiter.io.dresp.bits.data
  memArbiter.io.dresp.ready := true.B
  
  // ========== 内存仲裁器到 AXI ==========
  memArbiter.io.axi <> io.mem
  
  // ========== 调试接口 ==========
  io.debug.pc := frontend.io.imem.addr
  io.debug.commitValid := backend.io.debug.commitValid
  io.debug.commitPC := backend.io.debug.commitPC
}

// 顶层模块：处理器 + AXI 内存
class SuperscalarCoreTopWithAXI(implicit val config: SuperscalarConfig) extends Module {
  val io = IO(new Bundle {
    val debug = new Bundle {
      val pc = Output(UInt(config.xlen.W))
      val commitValid = Output(Vec(config.commitWidth, Bool()))
      val commitPC = Output(Vec(config.commitWidth, UInt(config.xlen.W)))
    }
  })

  // 实例化处理器核心
  val core = Module(new SuperscalarCoreWithAXI)
  
  // 实例化 AXI 内存
  val mem = Module(new AXI4LiteMemory(128 * 1024))
  
  // 连接 AXI 接口
  mem.io.axi <> core.io.mem
  
  // 调试输出
  io.debug <> core.io.debug
}

// 可选：仅引出 AXI 接口的顶层（用于连接外部内存）
class SuperscalarCoreTopAXIOnly(implicit val config: SuperscalarConfig) extends Module {
  val io = IO(new Bundle {
    // AXI 内存接口（引出到顶层）
    val mem = new AXI4LiteMaster(config.xlen, config.xlen)
    
    // 调试接口
    val debug = new Bundle {
      val pc = Output(UInt(config.xlen.W))
      val commitValid = Output(Vec(config.commitWidth, Bool()))
      val commitPC = Output(Vec(config.commitWidth, UInt(config.xlen.W)))
    }
  })

  // 实例化处理器核心
  val core = Module(new SuperscalarCoreWithAXI)
  
  // 直接引出 AXI 接口到顶层
  io.mem <> core.io.mem
  
  // 调试输出
  io.debug <> core.io.debug
}

