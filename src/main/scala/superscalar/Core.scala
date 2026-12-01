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
    val uncacheMem = new TLBundle(SSTileLink.uncacheBundleParams(1))
    val ptwMem = new TLBundle(SSTileLink.ptwBundleParams(1))
    
    // ========== 初始化接口 ==========
    val hartId = Input(UInt(ssParams.xlen.W))
    val initPC = Input(UInt(ssParams.vaddrBitsExtended.W))
    val start = Input(Bool())
    val interrupts = Input(new TileInterrupts)
    val time = Input(Valid(UInt(ssParams.xlen.W)))
    val branchPredictionPerf = Output(new BranchPredictionPerfEvents)
    val debug = Output(new BackendDebugSignals)
   
  })

  val frontend = Module(new DecoupledFrontend)
  
  frontend.io.initPC := io.initPC
  frontend.io.start := io.start
  
  // 连接前端内存接口
  frontend.io.imem <> io.imem

  // ========== 实例化后端模块 ==========
  val backend = Module(new Backend)
  val mmu = MMU(BackendParams().numLsuExu * 2 + 1)

  backend.io.dmem <> io.dmem
  backend.io.uncacheMem <> io.uncacheMem
  backend.io.hartId := io.hartId
  backend.io.interrupts := io.interrupts
  backend.io.time := io.time
  mmu.io.ptwMem <> io.ptwMem

  dontTouch(io.dmem)
  dontTouch(backend.io.dmem)

  // ========== 连接前端到后端 ==========
  // Frontend 将取到的指令发送给 Backend
  backend.io.fromFrontend <> frontend.io.toBackend

  // ========== 连接后端到前端 ==========
  // Backend 将重定向信号和提交信号发送给 Frontend
  frontend.io.fromBackend <> backend.io.toFrontend
  frontend.io.itlb <> mmu.io.itlb

  backend.io.tlb <> mmu.io.dtlb
  mmu.io.csr := backend.io.mmuCsr
  mmu.io.sfence <> backend.io.sfence
  backend.io.tlbWakeup := mmu.io.wakeup

  val branchPredictionPerf = WireInit(BranchPredictionPerfEvents.zero)
  branchPredictionPerf.predictionRequests := frontend.io.branchPredictionPerf.predictionRequests
  branchPredictionPerf.s1TakenPredictions := frontend.io.branchPredictionPerf.s1TakenPredictions
  branchPredictionPerf.s2Overrides := frontend.io.branchPredictionPerf.s2Overrides
  branchPredictionPerf.cfiResolved := backend.io.branchPredictionPerf.cfiResolved
  branchPredictionPerf.conditionalResolved := backend.io.branchPredictionPerf.conditionalResolved
  branchPredictionPerf.directionMispredicts := backend.io.branchPredictionPerf.directionMispredicts
  branchPredictionPerf.targetMispredicts := backend.io.branchPredictionPerf.targetMispredicts
  branchPredictionPerf.totalMispredicts := backend.io.branchPredictionPerf.totalMispredicts
  branchPredictionPerf.correctPredictions := backend.io.branchPredictionPerf.correctPredictions
  branchPredictionPerf.conditionalDirectionCorrect :=
    backend.io.branchPredictionPerf.conditionalDirectionCorrect
  io.branchPredictionPerf := branchPredictionPerf
  io.debug := backend.io.debug
  BoringUtils.addSource(io.debug, "superscalar_u280_debug", disableDedup = true)

}

/**
 * Core 工厂方法
 */
object Core {
  def apply()(implicit p: Parameters): Core = new Core()
}
