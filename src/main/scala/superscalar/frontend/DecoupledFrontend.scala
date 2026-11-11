package superscalar.frontend

import chisel3._
import chisel3.util._
import superscalar._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.frontend.BPU._
import superscalar.frontend.icache._
import freechips.rocketchip.tilelink._
import bus.tilelink._
import superscalar.mmu._

import superscalar.BackendtoFrontendIO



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
  private val icacheConfig = ICacheConfig(nMSHRs = ssParams.icacheMSHRs)

  val io = IO(new Bundle {
    // 到后端的接口
    val toBackend = new FTQtoBackendIO
    val fromBackend = Flipped(new BackendtoFrontendIO)
    
    // ICache/内存接口
    val imem = new TLBundle(SSTileLink.imemBundleParams(icacheConfig.sourceBits))
    val itlb = new ITLBReq

    
    // 初始化接口
    val initPC = Input(UInt(ssParams.vaddrBitsExtended.W))
    val start = Input(Bool())
    val branchPredictionPerf = Output(new BranchPredictionPerfEvents)
    
  })
  
  // ========== 实例化模块 ==========
  
  val icache = Module(new ICache(icacheConfig))
  val bpu = Module(new BPU)
  val ftq = Module(new FTQ)
  val ifu = Module(new IFU)
  val ifuBuffer = Module(new IBuffer)
  
  // ========== 连接 BPU ==========
  
  bpu.io.initPC := io.initPC
  bpu.io.start := io.start
  bpu.io.fromFtq <> ftq.io.toBpu
  io.branchPredictionPerf := bpu.io.branchPredictionPerf

  // 目前就先直接传输了
  
  // ========== 连接 FTQ ==========
  
  ftq.io.fromBpu <> bpu.io.toFtq
  ftq.io.toIfu <> ifu.io.fromFtq
  ftq.io.fromIfu <> ifu.io.ftqResp
  ftq.io.toIcache.req.ready := true.B


  ftq.io.fromBackend <> io.fromBackend
  
  
  // ========== 连接 IFU ==========
  // IFU 到 ICache
  // icache.io <> DontCare


  io.imem <> icache.io.mem
  io.itlb <> icache.io.tlb
  dontTouch(io.imem.d.bits.data)

  icache.io.req <> ifu.io.toIcache
  icache.io.resp <> ifu.io.fromIcache
  icache.io.redirect := ftq.io.toIcache.redirect.valid
  icache.io.fencei := io.fromBackend.fencei

  ifu.io.holdFetch := io.fromBackend.holdFetch
  ifu.io.fencei := io.fromBackend.fencei
  ifuBuffer.io.flush := io.fromBackend.redirect.valid || io.fromBackend.fencei
  io.toBackend.frontendIdle := ifu.io.idle && ifuBuffer.io.empty && icache.io.idle

  // IFU 到 IFU Buffer
  ifu.io.toIBuffer <> ifuBuffer.io.in
  
  // ========== 连接 IFU Buffer ==========
  io.toBackend.ibuf <> ifuBuffer.io.out.ibuf

  // BPU corrections must be resolved at IFU F0, before instructions can
  // enter this FIFO. Keep the contract checked even while Decode is stalled.
  for (port <- ifuBuffer.io.out.ibuf) {
    when (port.valid) {
      assert(!ftq.io.toIfu.flushFromBpu.shouldFlushByStage2(port.bits.ftqPtr) &&
        !ftq.io.toIfu.flushFromBpu.shouldFlushByStage3(port.bits.ftqPtr),
        "BPU correction reached an instruction already in IBuffer")
    }
  }
  
  // ========== 调试输出 ==========
  
 

}
