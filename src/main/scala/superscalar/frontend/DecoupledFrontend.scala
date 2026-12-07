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

import superscalar.BackendToFrontendIO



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
  private val icacheConfig = ICacheConfig.fromCore(ssParams)

  val io = IO(new Bundle {
    // 到后端的接口
    val to_backend = new FtqToBackendIO
    val from_backend = Flipped(new BackendToFrontendIO)

    // ICache/内存接口
    val imem = new TLBundle(SSTileLink.imemBundleParams(icacheConfig.sourceBits))
    val itlb = new ITLBReq


    // 初始化接口
    val init_pc = Input(UInt(ssParams.vaddrBitsExtended.W))
    val start = Input(Bool())
    val branch_prediction_perf = Output(new BranchPredictionPerfEvents)

  })

  // ========== 实例化模块 ==========

  val icache = Module(new ICache(icacheConfig))
  val bpu = Module(new BPU)
  val ftq = Module(new FTQ)
  val ifu = Module(new IFU)
  val ifu_buffer = Module(new IBuffer)

  // ========== 连接 BPU ==========

  bpu.io.init_pc := io.init_pc
  bpu.io.start := io.start
  bpu.io.from_ftq <> ftq.io.to_bpu
  io.branch_prediction_perf := bpu.io.branch_prediction_perf

  // 目前就先直接传输了

  // ========== 连接 FTQ ==========

  ftq.io.from_bpu <> bpu.io.to_ftq
  ftq.io.to_ifu <> ifu.io.from_ftq
  ftq.io.from_ifu <> ifu.io.ftq_resp
  ftq.io.to_icache.req.ready := true.B


  ftq.io.from_backend <> io.from_backend


  // ========== 连接 IFU ==========
  // IFU 到 ICache
  // icache.io <> DontCare


  io.imem <> icache.io.mem
  io.itlb <> icache.io.tlb
  dontTouch(io.imem.d.bits.data)

  icache.io.req <> ifu.io.to_icache
  icache.io.resp <> ifu.io.from_icache
  icache.io.redirect := ftq.io.to_icache.redirect.valid
  icache.io.fencei := io.from_backend.fencei

  ifu.io.hold_fetch := io.from_backend.hold_fetch
  ifu.io.fencei := io.from_backend.fencei
  ifu_buffer.io.flush := io.from_backend.redirect.valid || io.from_backend.fencei
  io.to_backend.frontend_idle := ifu.io.idle && ifu_buffer.io.empty && icache.io.idle

  // IFU 到 IFU Buffer
  ifu.io.to_i_buffer <> ifu_buffer.io.in

  // ========== 连接 IFU Buffer ==========
  io.to_backend.ibuf <> ifu_buffer.io.out.ibuf

  // BPU corrections must be resolved at IFU F0, before instructions can
  // enter this FIFO. Keep the contract checked even while Decode is stalled.
  for (port <- ifu_buffer.io.out.ibuf) {
    when (port.valid) {
      assert(!ftq.io.to_ifu.flush_from_bpu.shouldFlushByStage2(port.bits.ftq_ptr) &&
        !ftq.io.to_ifu.flush_from_bpu.shouldFlushByStage3(port.bits.ftq_ptr),
        "BPU correction reached an instruction already in IBuffer")
    }
  }

  // ========== 调试输出 ==========



}
