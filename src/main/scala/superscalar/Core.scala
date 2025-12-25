package superscalar

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.frontend._
import superscalar.backend._
import bus.simplebus._

/**
 * Core - 完整的 CPU 核心模块
 * 
 * 集成前端和后端，实现完整的乱序执行流水线：
 * 
 * Frontend (BPU → FTQ → IFU → ICache → IBuffer) 
 *    ↓
 * Backend (Decode → Rename → Dispatch → Issue → Execute → ROB → Commit)
 *    ↓
 * Frontend (Redirect)
 * 
 * 主要功能：
 * 1. 指令取指和分支预测 (Frontend)
 * 2. 指令译码和执行 (Backend)
 * 3. 分支预测错误恢复
 * 4. 异常处理
 */
class Core(implicit p: Parameters) extends SSModule {
  val io = IO(new Bundle {
    // ========== 内存接口 ==========
    val imem = new MemIO  // 指令内存接口
    // TODO: 添加数据内存接口
    // val dmem = new MemIO  // 数据内存接口
    
    // ========== 初始化接口 ==========
    val initPC = Input(UInt(ssParams.vaddrBitsExtended.W))
    val start = Input(Bool())
    
   
  })

  // ========== 实例化前端模块 ==========
  val frontend = Module(new DecoupledFrontend)
  
  // 连接前端初始化信号
  frontend.io.initPC := io.initPC
  frontend.io.start := io.start
  
  // 连接前端内存接口
  frontend.io.imem <> io.imem

  // ========== 实例化后端模块 ==========
  val backend = Module(new Backend)

  // ========== 连接前端到后端 ==========
  // Frontend 将取到的指令发送给 Backend
  backend.io.fromFrontend <> frontend.io.toBackend

  // ========== 连接后端到前端 ==========
  // Backend 将重定向信号和提交信号发送给 Frontend
  frontend.io.fromBackend <> backend.io.toFrontend

  // ========== 连接数据内存接口 ==========
  // TODO: 当 LSU 实现后，连接数据内存接口
  // backend.io.dmem <> io.dmem

  // ========== 调试接口连接 ==========
 
}

/**
 * Core 工厂方法
 */
object Core {
  def apply()(implicit p: Parameters): Core = new Core()
}
