package superscalar.lsu

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.backend.BackendParams
import superscalar.backend.exu.MemoryRequest
import superscalar.backend.BackendBundles._
import superscalar.lsu.dcache._
import freechips.rocketchip.tilelink._
import bus.tilelink._
import superscalar._
import superscalar.backend.rob._
import superscalar.mmu.TLBWakeup

object LoadReplayCauses {
  val none = 0
  val mshrRefill = 1
  val mshrBackpressure = 2
  val storeDataWait = 3
  val tlbMiss = 4
  val dataArrayConflict = 5
  val storeLoadConflict = 6
  val uncacheWait = 7
}

// Masks use the same unshifted encoding as StoreQueueAddrUpdateReq.
class StoreLoadQuery(implicit p: Parameters) extends SSBundle {
  val sqIdx = new stqPtr
  val paddr = UInt(PAddrBits.W)
  val mask = UInt((ssParams.xlen / 8).W)
}

class LoadRAWInFlight(implicit p: Parameters) extends SSBundle {
  val uop = new MicroOp
  val paddr = UInt(PAddrBits.W)
}

object LoadStoreConflict {
  def byteOverlap(storePaddr: UInt, storeMask: UInt, loadPaddr: UInt, loadSize: UInt): Bool = {
    val storeBytes = Wire(UInt(8.W))
    val loadBytes = Wire(UInt(8.W))
    val loadMask = MuxLookup(loadSize, 0.U(8.W))(Seq(
      0.U -> 1.U(8.W), 1.U -> 3.U(8.W),
      2.U -> 15.U(8.W), 3.U -> 255.U(8.W)
    ))
    storeBytes := storeMask << storePaddr(2, 0)
    loadBytes := loadMask << loadPaddr(2, 0)
    (storePaddr >> 3) === (loadPaddr >> 3) && (storeBytes & loadBytes).orR
  }
}

/**
 * LSU Bundles
 * 定义 LSU 相关的数据结构和接口
 * 
 */

/**
 * LoadQueueEntry - LoadQueue 条目
 * 保存已发射但未提交的 Load 指令信息
 * 
 */
class LoadQueueEntry(implicit p: Parameters) extends SSBundle {
  private val dcacheParams = dcache.NonBlockingDCacheParams()
  
  val valid = Bool()                                    // 该项是否有效
  val allocated = Bool()                                // 是否已分配
  val executed = Bool()                                 // 是否已执行
  val committed = Bool()                                // 是否已提交
  val need_replay = Bool()                              // 是否需要重发
  val mshr_can_replay = Bool()                          // 对应 MSHR 是否已完成 refill，可以 replay
  
  val uop = new MicroOp()                               // 微操作
  val paddr = Valid(UInt(PAddrBits.W))                // 物理地址)
  val vaddr = Valid(UInt(ssParams.vaddrBitsExtended.W))        // 虚拟地址
  val data = Valid(UInt(ssParams.xlen.W))                      // Load 数据

  val mshr_id = UInt(log2Ceil(dcacheParams.nMSHRs).W)
  val replay_case = UInt(4.W)
  val replay_stq_ptr = new stqPtr
  
  // RAW 违例检测
  val raw_check_valid = Bool()                          // 是否需要 RAW 检查
  val older_store_mask = UInt(BackendParams().storeQueueSize.W)  // 更老的 Store 掩码
}

/**
 * StoreQueueEntry - StoreQueue 条目
 * 保存已发射但未提交的 Store 指令信息
 * 
 */
class StoreQueueEntry(implicit p: Parameters) extends SSBundle {
  private val backendParams = BackendParams()
  
  val valid = Bool()                                    // 该项是否有效
  val committed = Bool()                                // 是否已提交
  val uncache = Bool()                                  // 是否走 uncached/MMIO 通路
  
  val uop = new MicroOp()                               // 微操作
  val paddr = Valid(UInt(PAddrBits.W))                // 物理地址
  val vaddr = Valid(UInt(ssParams.vaddrBitsExtended.W))        // 虚拟地址
  val data = Valid(UInt(ssParams.xlen.W))                      // Store 数据
  val mask = UInt((ssParams.xlen/8).W)                  // 字节掩码

}

/**
 * SBufferEnqReq - 送入 SBuffer 的基础 Store 请求
 * 不再在 StoreQueue 里预先组织成整个 cache line，只携带单条 64bit store 信息。
 */
class SBufferEnqReq(implicit p: Parameters) extends SSBundle {
  val vaddr = UInt(ssParams.vaddrBitsExtended.W) // store 的虚拟地址
  val paddr = UInt(PAddrBits.W)                // store 的物理地址
  val data  = UInt(ssParams.xlen.W)           // store 数据（64bit）
  val mask  = UInt((ssParams.xlen/8).W)       // 字节掩码（8bit）
}

/**
 * StoreForwardIO - Store-to-Load 前递接口
 * 用于 LoadUnit 查询 StoreQueue 和 SBuffer 中的数据
 * 
 * 注意：这个接口从 StoreQueue/SBuffer（响应者）的角度定义
 * - StoreQueue/SBuffer 直接使用 new StoreForwardIO（可以写入 Output 字段）
 * - LoadUnit 使用 Flipped(new StoreForwardIO)（反转所有方向）
 * 
 */
class StoreForwardIO(implicit p: Parameters) extends SSBundle {
  private val backendParams = BackendParams()
  
  // LoadUnit -> (StoreQueue/SBuffer)
  // High during the first S1 cycle of a new lookup, independently of req.valid.
  // Address tags remain stable after this cycle until the request leaves S1.
  // SRAM-backed responders use this cycle to register the line CAM result.
  val lookupStart = Input(Bool())
  // Passive probe for a load that is currently held in LoadUnit S1 while the
  // joined forwarding ready is being evaluated.  This is deliberately
  // separate from req.valid: req.valid is asserted only when the load is
  // allowed to leave S1, so it cannot explain why a held load did not fire.
  val probeValid = Input(Bool())
  val req = Flipped(Decoupled(new Bundle {
    val vaddr = UInt(ssParams.vaddrBitsExtended.W)
    val paddr = UInt(PAddrBits.W)
    val size = UInt(2.W)
    val stqIdx = new stqPtr
  }))
  
  // (StoreQueue/SBuffer) -> LoadUnit
  val resp = Decoupled(new Bundle {
    val hit = Bool()
    val data_ready = Vec(ssParams.xlen/8, Bool())      // Store 数据是否已就绪
    val data = UInt(ssParams.xlen.W)
    val mask = UInt((ssParams.xlen/8).W)
    val stq_idx = UInt(log2Ceil(backendParams.storeQueueSize).W)
  })

}

/**
 * LoadQueueRAWCheckIO - LoadQueue RAW 违例检查接口
 * 用于 StoreUnit 检查是否有更年轻的 Load 已执行
 * 
 * 注意：这个接口从 LoadQueue（响应者）的角度定义
 * - LoadQueue 直接使用 new LoadQueueRAWCheckIO（接收请求，发送响应）
 * - StoreUnit 使用 Flipped(new LoadQueueRAWCheckIO)（发送请求，接收响应）
 * 
 */
class LoadQueueRAWCheckIO(implicit p: Parameters) extends SSBundle {
  private val backendParams = BackendParams()
  
  val check = new Bundle {
    val valid = Input(Bool())
    val bits = Input(new StoreLoadQuery)
    val resp = Output(new Bundle {
      val violation = Bool()
      val ldIdx = new lqPtr
      val stIdx = new stqPtr
      val robPtr = new RobPtr
      val ftqPtr = new superscalar.frontend.FtqPtr
      val pc = UInt(ssParams.vaddrBitsExtended.W)
    })
  }
}

/**
 * LoadQueueAllocReq - LoadQueue 分配请求
 * 
 */
class LoadQueueAllocReq(implicit p: Parameters) extends SSBundle {
  val uop = new MicroOp()
  val vaddr = Valid(UInt(ssParams.vaddrBitsExtended.W))
}

/**
 * LoadQueueUpdateReq - LoadQueue 更新请求
 * 
 */
class LoadQueueUpdateReq(implicit p: Parameters) extends SSBundle {
  private val DcacheParams = dcache.NonBlockingDCacheParams()
  

  val lqIdx = UInt(log2Ceil(BackendParams().loadQueueSize).W)
  val vaddr = UInt(ssParams.vaddrBitsExtended.W)
  val paddr = Valid(UInt(PAddrBits.W))
  val data = Valid(UInt(ssParams.xlen.W))
  val need_replay = Bool()
  val success = Bool()
  val mshr_id = UInt(log2Ceil(DcacheParams.nMSHRs).W)
  val replay_case = UInt(4.W)
  val stq_ptr = new stqPtr
}

/**
 * LoadQueueCommitReq - LoadQueue 提交请求
 * 
 */
class LoadQueueCommitReq(implicit p: Parameters) extends SSBundle {
  private val backendParams = BackendParams()
  
  val lqIdx = UInt(log2Ceil(backendParams.loadQueueSize).W)


}

/**
 * LoadReplayReq - Load 重发请求
 * 
 */
class LoadReplayReq(implicit p: Parameters) extends SSBundle {
  private val backendParams = BackendParams()
  
  val lqIdx = UInt(log2Ceil(backendParams.loadQueueSize).W)
  val uop = new MicroOp()
  val vaddr = UInt(ssParams.vaddrBitsExtended.W)
  val paddr = UInt(PAddrBits.W)
  val paddr_valid = Bool()
}



class FromMissQueueIO(implicit p: Parameters) extends SSBundle {
  // 来自 DCache/MissQueue 的信息，用于控制 Load replay 等
  private val dcacheParams = dcache.NonBlockingDCacheParams()

  // 是否有任意 MSHR 在本周期完成 refill（可选调试/性能统计用途）
  val refill_valid = Bool()
  // 每个 MSHR 是否已经完成一整行 refill（即 MissEntry.refill_ready），用于 replay gating
  val mshr_ready = Vec(dcacheParams.nMSHRs, Bool())
}

/**
 * StoreQueueAllocReq - StoreQueue 分配请求
 * 
 */
class StoreQueueAllocReq(implicit p: Parameters) extends SSBundle {
  val uop = new MicroOp()
  val vaddr = Valid(UInt(ssParams.vaddrBitsExtended.W))
}

/**
 * StoreQueueAddrUpdateReq - StoreQueue 地址更新请求
 * 
 */
class StoreQueueAddrUpdateReq(implicit p: Parameters) extends SSBundle {
  private val backendParams = BackendParams()
  
  val sqIdx = UInt(log2Ceil(backendParams.storeQueueSize).W)
  val vaddr = UInt(ssParams.vaddrBitsExtended.W)
  val paddr = Valid(UInt(PAddrBits.W))
  val data = UInt(ssParams.xlen.W)
  val mask = UInt((ssParams.xlen/8).W)
  val uncache = Bool()
  val mmio = Bool()
}

/**
 * StoreQueueDataUpdateReq - StoreQueue 数据更新请求
 * 
 */
class StoreQueueDataUpdateReq(implicit p: Parameters) extends SSBundle {
  private val backendParams = BackendParams()
  
  val sqIdx = UInt(log2Ceil(backendParams.storeQueueSize).W)
  val data = UInt(ssParams.xlen.W)
}

/**
 * StoreQueueCommitReq - StoreQueue 提交请求
 * 
 */
class StoreQueueCommitReq(implicit p: Parameters) extends SSBundle {
  private val backendParams = BackendParams()
  
  val sqIdx = UInt(log2Ceil(backendParams.storeQueueSize).W)
}

/**
 * TLBReq - TLB 请求接口
 * 
 */
class TLBReq(implicit p: Parameters) extends SSBundle {
  val req = Decoupled(new Bundle {
    val vaddr = UInt(ssParams.vaddrBitsExtended.W)
    val cmd = UInt(freechips.rocketchip.rocket.M_SZ.W)
    val size = UInt(superscalar.mmu.MmuConstants.accessSizeWidth.W)
    val is_paddr = Bool()
  })
  
  val resp = Input(new Bundle {
    val paddr = UInt(PAddrBits.W)
    val miss = Bool()
    // Translation/page exceptions are available in the TLB response stage.
    val exception = Bool()
    val exc_cause = UInt(ssParams.xlen.W)
    val cacheable = Bool()
    val mmio = Bool()
    // DTLB PMP/PMA response is aligned with the consumer's S2 stage.
    val pmp_valid = Bool()
    val pmp_exception = Bool()
    val pmp_cacheable = Bool()
    val pmp_mmio = Bool()
  })
}

/**
 * DCacheLoadIO - DCache Load 接口
 * 
 */
class DCacheLoadIO(params:NonBlockingDCacheParams)(implicit p: Parameters) extends SSBundle {

  val toDcache = new Bundle {
    val s0_valid = Output(Bool())
    val s0_vaddr = Output(UInt(ssParams.vaddrBitsExtended.W))
    val s1_paddr = Output(UInt(PAddrBits.W))
    val s1_kill = Output(Bool())
    // The requester may need to hold S1 while a coupled resource (for
    // example SBuffer store-forwarding SRAM) is unavailable.  DCache must
    // not advance its own S1 state until this permission is asserted.
    val s1_allow = Output(Bool())
    // Passive reason tags for S1 hold attribution. These do not feed control.
    val s1_block_store_forward = Output(Bool())
    val s1_block_store_forward_head = Output(Bool())
    val s1_block_flush = Output(Bool())
    val s2_kill = Output(Bool())

  }

  val fromDcache = new Bundle {
    val s0_ready = Input(Bool())
    // Hold the matching LoadUnit S1 request while the data port is busy.
    val s1_ready = Input(Bool())
    val s2_hit = Input(Bool())
    val s2_data = Input(UInt(ssParams.xlen.W))
    val s2_miss = Input(Bool())
    val s2_mshr_id = Input(UInt(log2Ceil(params.nMSHRs).W))
    val s2_replay = Input(Bool())
    val s2_data_array_conflict = Input(Bool())
  }


}

/**
 * DCacheStoreReq - DCache Store 请求
 * 
 */
class DCacheStoreReq(implicit p: Parameters) extends SSBundle {
  val cacheLineBytes = 64  // 假设 cache line 为 64 字节
  private val backendParams = BackendParams()
  
  val vaddr = UInt(ssParams.vaddrBitsExtended.W)
  val paddr = UInt(PAddrBits.W)
  val data = UInt((cacheLineBytes * 8).W)
  val mask = UInt(cacheLineBytes.W)
  val id = UInt(log2Ceil(backendParams.sbufferSize).W)
}

class DCacheAtomicReq(implicit p: Parameters) extends SSBundle {
  val vaddr = UInt(ssParams.vaddrBitsExtended.W)
  val paddr = UInt(PAddrBits.W)
  val robPtr = new RobPtr
  val cmd = UInt(freechips.rocketchip.rocket.M_SZ.W)
  val size = UInt(2.W)
  val data = UInt(ssParams.xlen.W)
}

class DCacheAtomicResp(params: dcache.NonBlockingDCacheParams)(implicit p: Parameters) extends SSBundle {
  val data = UInt(ssParams.xlen.W)
  val scFail = Bool()
  val replay = Bool()
  val mshrIdValid = Bool()
  val mshrId = UInt(log2Ceil(params.nMSHRs).W)
}

class DCacheReadReq(implicit p: Parameters) extends SSBundle {
  val paddr = UInt(PAddrBits.W)
}

class DCacheReadResp(params: dcache.NonBlockingDCacheParams)(implicit p: Parameters) extends SSBundle {
  val hit = Bool()
  val miss = Bool()
  val data = UInt(params.wordBits.W)
  val mshr_id = UInt(log2Ceil(params.nMSHRs).W)
  val replay = Bool()
}

class DCacheMaintenanceReq(implicit p: Parameters) extends SSBundle {
  val cleanInvalidate = Bool()
}

class UncacheWordReq(implicit p: Parameters) extends SSBundle {
  val cmd = UInt(freechips.rocketchip.rocket.M_SZ.W)
  val paddr = UInt(PAddrBits.W)
  val size = UInt(2.W)
  val data = UInt(ssParams.xlen.W)
  val mask = UInt((ssParams.xlen / 8).W)
}

class UncacheWordResp(implicit p: Parameters) extends SSBundle {
  val data = UInt(ssParams.xlen.W)
}

class LoadUncacheReq(implicit p: Parameters) extends SSBundle {
  val uop = new MicroOp()
  val addr = UInt(ssParams.vaddrBitsExtended.W)
  val paddr = UInt(PAddrBits.W)
  val mmio = Bool()
}

/**
 * RedirectReq - 重定向请求
 * 用于 RAW 违例恢复
 * 
 */
class RedirectReq(implicit p: Parameters) extends SSBundle {
  private val backendParams = BackendParams()
  
  val valid = Bool()
  val robIdx = UInt(backendParams.robIdxWidth.W)
  val ftqPtr = new superscalar.frontend.FtqPtr
  val ftqOffset = UInt(log2Ceil(ssParams.decodeWidth).W)
}


// These bundles support the LSU refactoring to use unified interfaces

/**
 * CommitReq - Unified commit request for both loads and stores
 * Replaces separate LoadQueueCommitReq and StoreQueueCommitReq
 * 
 * The LSU will internally route to LoadQueue or StoreQueue based on
 * uop.uses_ldq and uop.uses_stq flags
 * 
 */
class CommitReq(implicit p: Parameters) extends SSBundle {
  val robIdx = UInt(log2Ceil(ssParams.robEntries).W)
  val uop = new MicroOp  // Contains uses_ldq/uses_stq to determine queue
}

/**
 * LSUAllocateResp - Response from LSU allocation
 * Indicates how many LoadQueue and StoreQueue entries are available
 * 
 */
class LSUAllocateResp(implicit p: Parameters) extends SSBundle {
  val ldqReady = UInt((log2Ceil(ssParams.dispatchWidth) + 1).W)  // How many LDQ entries available
  val stqReady = UInt((log2Ceil(ssParams.dispatchWidth) + 1).W)  // How many STQ entries available
}

/**
 * LoadQueueAllocateResp - Response from LoadQueue multi-entry allocation
 * 
 */
class LoadQueueAllocateResp(implicit p: Parameters) extends SSBundle {
  val ldq_num = UInt((log2Ceil(ssParams.loadQueueSize) + 1).W)
  val ldq_idx = new lqPtr
}

/**
 * StoreQueueAllocateResp - Response from StoreQueue multi-entry allocation
 * 
 */
class StoreQueueAllocateResp(implicit p: Parameters) extends SSBundle {
  val stq_num = UInt((log2Ceil(ssParams.loadQueueSize) + 1).W)
  val stq_idx = new stqPtr
}

/**
 * LoadQueueIORefactored - Refactored LoadQueue interface with multi-entry allocation
 * 
 * This replaces LoadQueueIO to support multi-entry allocation per cycle
 * 
 */
class LoadQueueIO(implicit p: Parameters) extends SSBundle {
  private val backendParams = BackendParams()
  private val dcacheParams = dcache.NonBlockingDCacheParams()
  
  // Multi-entry allocation (from Dispatch via LSU)
  val allocate = Vec(ssParams.dispatchWidth, Flipped(Valid(new MicroOp)))
  val allocateResp = Output(new LoadQueueAllocateResp)
  
  // Update interface (from LoadUnit) - support multiple updates per cycle with backpressure
  val update = Vec(backendParams.numLsuExu, Flipped(Decoupled(new LoadQueueUpdateReq)))
  val uncacheReq = Vec(backendParams.numLsuExu, Flipped(Decoupled(new LoadUncacheReq)))
  val uncacheWriteBack = Vec(backendParams.numLsuExu, Decoupled(new ExuOutBundle))
  val uncache = new Bundle {
    val req = Decoupled(new UncacheWordReq)
    val resp = Flipped(Decoupled(new UncacheWordResp))
  }
  
  // RAW check interface - support multiple checks per cycle
  val raw_check = Vec(backendParams.numLsuExu, new LoadQueueRAWCheckIO)
  // S3 remains visible here until its completion update is registered.
  val rawInFlight = Input(Vec(backendParams.numLoadPipe, Valid(new LoadRAWInFlight)))
  
  // Commit interface (from ROB via LSU) - support multiple commits per cycle
  val commit = Vec(ssParams.commitWidth, Flipped(Valid(new LoadQueueCommitReq)))
  
  // Replay interface
  val replay = Decoupled(new LoadReplayReq)
  // 来自 MissQueue 的 MSHR ready 信息，用于控制哪些 load 可以真正 replay
  val mshr_ready = Input(Vec(dcacheParams.nMSHRs, Bool()))
  val tlbWakeup = Input(Valid(new TLBWakeup))
  // ROB 当前 head 指针。对 !cacheable load，只有到 head 才允许真正发出外部请求。
  val robHead = Input(new RobPtr)

  val redirect = Flipped(Valid(new RedirectBundle))

  val fromStoreQueue = new Bundle {
    val data_ready = Input(Vec(backendParams.storeQueueSize, Bool()))
    // SQ 当前 drain 指针。只有当它追上 load 看到的 stq_ptr，才说明更老的 store 都已出队。
    val drain_ptr = Input(new stqPtr)
  }

  val debugSnapshot = Input(Bool())


}

/**
 * StoreQueueIORefactored - Refactored StoreQueue interface with multi-entry allocation
 * 
 * This replaces StoreQueueIO to support multi-entry allocation per cycle
 * 
 */
class StoreQueueIO(implicit p: Parameters) extends SSBundle {
  private val backendParams = BackendParams()
  
  // Multi-entry allocation (from Dispatch via LSU)
  val allocate = Vec(ssParams.dispatchWidth,Flipped(Valid(new MicroOp)))
  val allocateResp = Output(new StoreQueueAllocateResp)
  val empty = Output(Bool())
  
  // Update interfaces (from StoreUnit) - support multiple updates per cycle with backpressure
  val update_addr = Vec(backendParams.numLsuExu, Flipped(Decoupled(new StoreQueueAddrUpdateReq)))
  val update_data = Vec(backendParams.numLsuExu, Flipped(Decoupled(new StoreQueueDataUpdateReq)))
  // Replay enqueue from StoreUnit and replay dequeue back to StoreUnit
  val replay = Decoupled(new MemoryRequest)
  val tlbWakeup = Input(Valid(new TLBWakeup))
  
  // Store-to-Load forwarding interface - support multiple queries per cycle
  val forward = Vec(backendParams.numLsuExu, new StoreForwardIO)
  
  // Commit interface (from ROB via LSU) - support multiple commits per cycle
  val commit = Vec(ssParams.commitWidth, Flipped(Valid(new StoreQueueCommitReq)))
  
  // SBuffer write interface（每周期 1 条 store enq 请求）
  val sbuffer = Decoupled(new SBufferEnqReq)
  val uncache = Decoupled(new UncacheWordReq)

  val redirect = Flipped(Valid(new RedirectBundle))

  val toLoadQueue = new Bundle {
               val data_ready = Vec(backendParams.storeQueueSize, Bool())
               val drain_ptr = Output(new stqPtr)
  }

  val debugSnapshot = Input(Bool())
  val debug = Output(new StoreQueueDebugSignals(backendParams.storeQueueSize))
  
}

/**
 * LSUIORefactored - Refactored LSU top-level interface with unified memory operations
 * 
 * This replaces the old LSUIO with separate load/store interfaces
 * Key changes:
 * - Unified memReq instead of separate loadReq/storeReq
 * - Unified writeBack instead of separate loadWriteBack/storeWriteBack
 * - Unified commit instead of separate loadCommit/storeCommit
 * - Added allocate interface from Dispatch for multi-entry queue allocation
 * 
 */
class LSUIO(implicit p: Parameters) extends SSBundle {
  private val backendParams = BackendParams()
  private val dcacheParams = dcache.NonBlockingDCacheParams()
  
  // ========== From Dispatch (NEW) ==========
  // Multi-entry allocation interface
  val allocate = Vec(ssParams.dispatchWidth, Flipped(Valid(new MicroOp)))
  val todispatch = Flipped(new superscalar.backend.dispatch.FromLSUIO)
  
  // ========== From Execution Units ==========
  val memReq = Vec(backendParams.numLsuExu, Flipped(Decoupled(new superscalar.backend.exu.MemoryRequest)))
  
  val writeBack = Vec(backendParams.numLsuExu, Valid(new ExuOutBundle))
  
  // ========== From ROB ==========
  val commit = Vec(ssParams.commitWidth, Flipped(new CommitSignal))
  val robHead = Input(new RobPtr)
  
  // ========== Control Signals ==========
  val redirect = Flipped(Valid(new RedirectBundle))
  val lsu_redirect = Output(Vec(backendParams.numStorePipe, Valid(new RedirectBundle)))

  
  // ========== External Interfaces ==========
  val tlb = Vec(backendParams.numLsuExu * 2 + 1, new TLBReq)

  val dmem = new TLBundle(SSTileLink.dmemBundleParams(ssParams.idBits))
  val uncacheMem = new TLBundle(SSTileLink.uncacheBundleParams(1))
  val storeDrainEmpty = Output(Bool())

  // 来自 DCache/MissQueue 的状态信息（例如 MSHR ready），用于 LSU 内部控制
  val fromMissQueue = Output(new FromMissQueueIO)
  val tlbWakeup = Input(Valid(new TLBWakeup))

  val flushSb = Input(Bool())
  val sbEmpty = Output(Bool())
  val maintenance = new Bundle {
    val req = Flipped(Valid(new DCacheMaintenanceReq))
    val done = Output(Bool())
  }

}
