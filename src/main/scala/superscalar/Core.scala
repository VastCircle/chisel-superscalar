package superscalar

import chisel3._
import chisel3.util._
import chisel3.util.experimental.BoringUtils
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.frontend._
import superscalar.frontend.icache._
import superscalar.backend._
import superscalar.mmu._
import freechips.rocketchip.tile.TileInterrupts
import freechips.rocketchip.tilelink._
import bus.tilelink._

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
  private val icacheConfig = ICacheConfig.fromCore(ssParams)

  val io = IO(new Bundle {
    // ========== 内存接口 ==========
    val imem = new TLBundle(SSTileLink.imemBundleParams(icacheConfig.sourceBits))  // 指令内存接口（TileLink-UL）
    val dmem = new TLBundle(SSTileLink.dmemBundleParams(ssParams.idBits))  // 数据内存接口（TileLink）
    val uncache_mem = new TLBundle(SSTileLink.uncacheBundleParams(1))
    val ptw_mem = new TLBundle(SSTileLink.ptwBundleParams(1))

    // ========== 初始化接口 ==========
    val hart_id = Input(UInt(ssParams.xlen.W))
    val init_pc = Input(UInt(ssParams.vaddrBitsExtended.W))
    val start = Input(Bool())
    val interrupts = Input(new TileInterrupts)
    val time = Input(Valid(UInt(ssParams.xlen.W)))
    val branch_prediction_perf = Output(new BranchPredictionPerfEvents)
    val debug = Output(new BackendDebugSignals)

  })

  val frontend = Module(new DecoupledFrontend)

  frontend.io.init_pc := io.init_pc
  frontend.io.start := io.start

  // 连接前端内存接口
  frontend.io.imem <> io.imem

  // ========== 实例化后端模块 ==========
  val backend = Module(new Backend)
  val mmu = MMU(BackendParams().numLsuExu * 2 + 1)

  backend.io.dmem <> io.dmem
  backend.io.uncache_mem <> io.uncache_mem
  backend.io.hart_id := io.hart_id
  backend.io.interrupts := io.interrupts
  backend.io.time := io.time
  mmu.io.ptw_mem <> io.ptw_mem

  dontTouch(io.dmem)
  dontTouch(backend.io.dmem)

  // ========== 连接前端到后端 ==========
  // Frontend 将取到的指令发送给 Backend
  backend.io.from_frontend <> frontend.io.to_backend

  // ========== 连接后端到前端 ==========
  // Backend 将重定向信号和提交信号发送给 Frontend
  frontend.io.from_backend <> backend.io.to_frontend
  frontend.io.itlb <> mmu.io.itlb

  backend.io.tlb <> mmu.io.dtlb
  mmu.io.csr := backend.io.mmu_csr
  mmu.io.sfence <> backend.io.sfence
  backend.io.tlb_wakeup := mmu.io.wakeup

  val branch_prediction_perf = WireInit(BranchPredictionPerfEvents.zero)
  branch_prediction_perf.prediction_requests := frontend.io.branch_prediction_perf.prediction_requests
  branch_prediction_perf.s1_taken_predictions := frontend.io.branch_prediction_perf.s1_taken_predictions
  branch_prediction_perf.s2_overrides := frontend.io.branch_prediction_perf.s2_overrides
  branch_prediction_perf.cfi_resolved := backend.io.branch_prediction_perf.cfi_resolved
  branch_prediction_perf.conditional_resolved := backend.io.branch_prediction_perf.conditional_resolved
  branch_prediction_perf.direction_mispredicts := backend.io.branch_prediction_perf.direction_mispredicts
  branch_prediction_perf.target_mispredicts := backend.io.branch_prediction_perf.target_mispredicts
  branch_prediction_perf.total_mispredicts := backend.io.branch_prediction_perf.total_mispredicts
  branch_prediction_perf.correct_predictions := backend.io.branch_prediction_perf.correct_predictions
  branch_prediction_perf.conditional_direction_correct :=
    backend.io.branch_prediction_perf.conditional_direction_correct
  io.branch_prediction_perf := branch_prediction_perf
  io.debug := backend.io.debug
  BoringUtils.addSource(io.debug, "superscalar_u280_debug", disableDedup = true)

}

/**
 * Core 工厂方法
 */
object Core {
  def apply()(implicit p: Parameters): Core = new Core()
}
