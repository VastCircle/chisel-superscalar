package superscalar.frontend

import chisel3._
import chisel3.util._
import superscalar._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._

import superscalar.{BackendtoFrontendIO,MemIO}



/**
 * 解耦式前端
 * 
 * 架构：BPU → FTQ → IFU → Fetch Buffer → Backend
 * 
 * 优势：
 * 1. BPU 可以提前多个周期预测，提高预测覆盖率
 * 2. FTQ 作为缓冲，解耦 BPU 和 IFU
 * 3. 更容易实现高级分支预测器
 * 4. 更灵活的流水线设计
 */
class DecoupledFrontend(implicit p: Parameters) extends SSModule {
  val io = IO(new Bundle {
    // 到后端的接口
    val toBackend = new FTQtoBackendIO
    val fromBackend = Flipped(new BackendtoFrontendIO)
    
    // ICache/内存接口
    val imem = new MemIO()

    
    // 初始化接口
    val initPC = Input(UInt(ssParams.vaddrBitsExtended.W))
    val start = Input(Bool())
    
    // 调试接口
    val debug = Output(new Bundle {
      val ftqStats = new Bundle {
        val numValid = UInt(log2Ceil(ssParams.ftqSize + 1).W)
        val bpuPtr = new FtqPtr
        val ifuPtr = new FtqPtr
      }
      val ifuStats = new Bundle {
        val fetchCount = UInt(32.W)
        val cacheHits = UInt(32.W)
      }
    })
  })
  
  // ========== 实例化模块 ==========
  
  val icache = Module(new ICache)
  val bpu = Module(new BPU)
  val ftq = Module(new FTQ)
  val ifu = Module(new IFU)
  val ifuBuffer = Module(new IBuffer)
  
  // ========== 连接 BPU ==========
  
  bpu.io.initPC := io.initPC
  bpu.io.start := io.start
  bpu.io.fromFtq <> ftq.io.toBpu




  // 目前就先直接传输了
  
  // ========== 连接 FTQ ==========
  
  ftq.io.fromBpu <> bpu.io.toFtq
  ftq.io.toIfu <> ifu.io.fromFtq
  ftq.io.fromIfu <> ifu.io.ftqResp


  ftq.io.fromBackend <> io.fromBackend
  
  
  // ========== 连接 IFU ==========
  // IFU 到 ICache
  // icache.io <> DontCare
  icache.io.ftqReq <> ftq.io.toIcache
  io.imem.req <> icache.io.mem.req
  icache.io.mem.resp <> io.imem.resp
  dontTouch(io.imem.resp.bits.data)

  // io.imem.resp.ready := true.B

  // 目前就先不清空icache了
  // icache.io.invalidate := false.B
  icache.io.icacheStop := ifu.io.icacheStop

  
  // IFU 到 IFU Buffer
  ifu.io.toIBuffer <> ifuBuffer.io.in
  ifu.io.fromIcache <> icache.io.toIfu
  
  // ========== 连接 IFU Buffer ==========

  ifuBuffer.io.out <> io.toBackend
  
  // ========== 调试输出 ==========
  
  
  io.debug.ftqStats.numValid := ftq.io.debug.numValid
  io.debug.ftqStats.bpuPtr := ftq.io.debug.bpuPtr
  io.debug.ftqStats.ifuPtr := ftq.io.debug.ifuPtr
  
  io.debug.ifuStats.fetchCount := ifu.io.debug.fetchCount
  io.debug.ifuStats.cacheHits := ifu.io.debug.cacheHits

}


