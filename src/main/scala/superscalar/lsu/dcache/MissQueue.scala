package superscalar.lsu.dcache

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._

import superscalar.lsu._
import superscalar.backend.BackendParams
import bus.tilelink.SSTileLink

/**
 * MissQueue IO 定义
 *
 * 单独抽成 Bundle，便于在其他模块中复用和阅读
 */
class MissQueueIO(params: NonBlockingDCacheParams)(implicit p: Parameters) extends SSBundle {
  import params._
  private val backendParams = BackendParams()

    // 分配接口（来自 LoadPipe 和 MainPipe）
    val load_alloc = Vec(params.nLoadPipes, Flipped(Decoupled(new Bundle {
      val paddr = UInt(PAddrBits.W)
      val vaddr = UInt(ssParams.vaddrBitsExtended.W)
    })))
    
    val store_alloc = Flipped(Decoupled(new Bundle {
      val paddr = UInt(PAddrBits.W)
      val vaddr = UInt(ssParams.vaddrBitsExtended.W)
      val data = UInt((params.blockBytes * 8).W)
      val mask = UInt(params.blockBytes.W)
      val id = UInt(log2Ceil(backendParams.sbufferSize).W)
    }))
    
    val atomic_alloc = Flipped(Decoupled(new Bundle {
      val paddr = UInt(PAddrBits.W)
      val vaddr = UInt(ssParams.vaddrBitsExtended.W)
    }))
    val atomic_mshr_id = Output(UInt(log2Ceil(params.nMSHRs).W))
    
    // Refill 接口（到 MainPipe）
    val refill_req = Decoupled(new Bundle {
      val paddr = UInt(PAddrBits.W)
      val vaddr = UInt(ssParams.vaddrBitsExtended.W)
      val mshr_id = UInt(log2Ceil(params.nMSHRs).W)
      val is_store = Bool()
      val store_id = UInt(log2Ceil(backendParams.sbufferSize).W)
    })

    val refill_data = Output(UInt((params.blockBytes * 8).W))


    val fromMainPipe = Input(new Bundle {
      val s2_valid = Bool()
      val s2_mshr_id  = UInt(log2Ceil(params.nMSHRs).W)
    })
    
    val refill_resp = Flipped(Valid(new Bundle {
      val mshr_id = UInt(log2Ceil(params.nMSHRs).W)
      val is_store = Bool()
      val store_id = UInt(log2Ceil(backendParams.sbufferSize).W)
    }))
    
    // 数据前递接口（到 LoadUnit）
    val forward = Vec(params.nLoadPipes, new Bundle {
      val paddr = Input(UInt(PAddrBits.W))
      val valid = Output(Bool())
      val data = Output(UInt(params.wordBits.W))
    })
    
    val toLoadUnit = Output(new Bundle {
      val mshr_id = Vec(params.nLoadPipes, UInt(log2Ceil(params.nMSHRs).W))
    })
    
    val mem_acquire = Decoupled(new Bundle {
      val paddr = UInt(PAddrBits.W)
      val cmd = UInt(3.W)
      val id = UInt(ssParams.idBits.W)  // Transaction ID，用于乱序响应
    })
    
    val mem_grant = Flipped(Decoupled(new Bundle {
      val data = UInt(params.wordBits.W)  // 单个 beat 的数据
      val id = UInt(ssParams.idBits.W)  // Transaction ID
      val sink = UInt(SSTileLink.corkSinkBits.W)
      val is_first = Bool()  // Burst 第一个 beat
      val is_last = Bool()   // Burst 最后一个 beat
    }))
    
    val mem_finish = Decoupled(new Bundle {
      val sink = UInt(SSTileLink.corkSinkBits.W)
    })
    
    // L2 hint 信号
    val l2_hint = Flipped(Valid(new Bundle {
      val mshr_id = UInt(log2Ceil(params.nMSHRs).W)
    }))
    
    // WritebackQueue 地址冲突检查
    val wbq_block_addr = Input(Vec(params.nWBQEntries, Valid(UInt(PAddrBits.W))))
    
    // Flush 信号
    val flush = Input(Bool())

    // 每个 MSHR 是否已经完成一整行 refill，可用于 LoadQueue replay gating
    val mshr_ready = Output(Vec(params.nMSHRs, Bool()))

    val debugSnapshot = Input(Bool())
}
 
/**
 * MissQueue - 分布式 MSHR 管理器
 * 
 * 架构设计：
 * - 每个 MissEntry 是独立的 Module
 * - MissQueue 负责协调和仲裁
 * - 支持 Primary/Secondary Miss
 * 
 */
class MissQueue(params: NonBlockingDCacheParams)(implicit p: Parameters) extends SSModule {
  val io = IO(new MissQueueIO(params))
  
  import params._
  private val backendParams = BackendParams()
  
  // ========== 创建独立的 MissEntry 模块 ==========
  val entries = (0 until nMSHRs).map(i => Module(new MissEntry(params)))

  
  // ========== 辅助函数 ==========
  def getBlockAddr(paddr: UInt): UInt = {
    paddr(PAddrBits-1, params.offsetBits)
  }

  def isAliasMatch(vaddr0: UInt, vaddr1: UInt): Bool = params.isAliasMatch(vaddr0, vaddr1)

  def addr_align_block(paddr:UInt): UInt = {
    getBlockAddr(paddr) << params.offsetBits
  }
  
  entries.foreach(_.io.flush := io.flush)

  io.mshr_ready := VecInit(entries.map(_.io.refill_ready))
  
  // ========== 空闲 MSHR 查找 ==========
  val primary_ready_vec = VecInit(entries.map(_.io.primary_ready))
  val has_free = primary_ready_vec.reduce(_||_)
  val free_idx = PriorityEncoder(primary_ready_vec)
  dontTouch(free_idx)
  
  class AllocReqInfo extends Bundle {
    val req = new DcacheMissReq(params)
    val allocIdx = UInt(log2Ceil(nMSHRs).W)
    val merge = Bool()
  }

  def analyzeReq(valid: Bool, paddr: UInt, vaddr: UInt, isLoad: Bool, isStore: Bool): (Bool, UInt, Bool) = {
    val matchVec = VecInit(entries.map { e =>
      valid && e.io.req_addr.valid && getBlockAddr(e.io.req_addr.bits) === getBlockAddr(paddr)
    })
    val aliasMatchVec = VecInit(entries.map(e => isAliasMatch(e.io.req_vaddr.bits, vaddr)))
    val secondaryReadyVec = VecInit(entries.map { e =>
      Mux(isLoad, e.io.secondary_load_ready, Mux(isStore, e.io.secondary_store_ready, false.B))
    })
    val mergeVec = matchVec.zip(aliasMatchVec).zip(secondaryReadyVec).map {
      case ((m, a), r) => m && a && r
    }
    val rejectVec = matchVec.zip(aliasMatchVec).zip(secondaryReadyVec).map {
      case ((m, a), r) => m && (!a || !r)
    }
    val canMerge = Cat(mergeVec).orR
    val mergeIdx = PriorityEncoder(mergeVec)
    val wbqConflict = io.wbq_block_addr.map(wb =>
      wb.valid && getBlockAddr(wb.bits) === getBlockAddr(paddr)
    ).reduce(_||_)
    val shouldBlock = Cat(rejectVec).orR
    val canIssue = valid && !wbqConflict && !shouldBlock && (canMerge || (!canMerge && has_free))
    val allocIdx = Mux(canMerge, mergeIdx, free_idx)
    (canIssue, allocIdx, canMerge)
  }

  // ========== 分配仲裁器 ==========
  val alloc_arb = Module(new RRArbiter(new AllocReqInfo, nLoadPipes + 2))

  val loadAllocIdx = Wire(Vec(nLoadPipes, UInt(log2Ceil(nMSHRs).W)))
  val loadFire = Wire(Vec(nLoadPipes, Bool()))

  for (i <- 0 until nLoadPipes) {
    val req = io.load_alloc(i)
    val (canIssue, allocIdx, canMerge) = analyzeReq(
      req.valid,
      req.bits.paddr,
      req.bits.vaddr,
      isLoad = true.B,
      isStore = false.B
    )

    alloc_arb.io.in(i).valid := canIssue
    alloc_arb.io.in(i).bits.req.paddr := req.bits.paddr
    alloc_arb.io.in(i).bits.req.vaddr := req.bits.vaddr
    alloc_arb.io.in(i).bits.req.cmd := 0.U
    alloc_arb.io.in(i).bits.req.is_load := true.B
    alloc_arb.io.in(i).bits.req.is_store := false.B
    alloc_arb.io.in(i).bits.req.pipe_id := i.U
    alloc_arb.io.in(i).bits.req.store_data := 0.U
    alloc_arb.io.in(i).bits.req.store_mask := 0.U
    alloc_arb.io.in(i).bits.req.store_id := 0.U
    alloc_arb.io.in(i).bits.allocIdx := allocIdx
    alloc_arb.io.in(i).bits.merge := canMerge

    req.ready := canIssue && alloc_arb.io.in(i).ready
    loadAllocIdx(i) := allocIdx
    loadFire(i) := alloc_arb.io.in(i).fire
  }

  io.toLoadUnit.mshr_id := VecInit((0 until nLoadPipes).map { i =>
    Mux(loadFire(i), loadAllocIdx(i), 0.U)
  })

  val store_req = io.store_alloc
  val (storeCanIssue, storeAllocIdx, storeCanMerge) =
    analyzeReq(
      store_req.valid,
      store_req.bits.paddr,
      store_req.bits.vaddr,
      isLoad = false.B,
      isStore = true.B
    )
  alloc_arb.io.in(nLoadPipes).valid := storeCanIssue
  alloc_arb.io.in(nLoadPipes).bits.req.paddr := store_req.bits.paddr
  alloc_arb.io.in(nLoadPipes).bits.req.vaddr := store_req.bits.vaddr
  alloc_arb.io.in(nLoadPipes).bits.req.cmd := 1.U
  alloc_arb.io.in(nLoadPipes).bits.req.is_load := false.B
  alloc_arb.io.in(nLoadPipes).bits.req.is_store := true.B
  alloc_arb.io.in(nLoadPipes).bits.req.pipe_id := 0.U
  alloc_arb.io.in(nLoadPipes).bits.req.store_data := store_req.bits.data
  alloc_arb.io.in(nLoadPipes).bits.req.store_mask := store_req.bits.mask
  alloc_arb.io.in(nLoadPipes).bits.req.store_id := store_req.bits.id
  alloc_arb.io.in(nLoadPipes).bits.allocIdx := storeAllocIdx
  alloc_arb.io.in(nLoadPipes).bits.merge := storeCanMerge
  store_req.ready := storeCanIssue && alloc_arb.io.in(nLoadPipes).ready

  val atomic_req = io.atomic_alloc
  val (atomicCanIssue, atomicAllocIdx, atomicCanMerge) =
    analyzeReq(
      atomic_req.valid,
      atomic_req.bits.paddr,
      atomic_req.bits.vaddr,
      isLoad = false.B,
      isStore = false.B
    )
  alloc_arb.io.in(nLoadPipes + 1).valid := atomicCanIssue
  alloc_arb.io.in(nLoadPipes + 1).bits.req.paddr := atomic_req.bits.paddr
  alloc_arb.io.in(nLoadPipes + 1).bits.req.vaddr := atomic_req.bits.vaddr
  alloc_arb.io.in(nLoadPipes + 1).bits.req.cmd := 0.U
  alloc_arb.io.in(nLoadPipes + 1).bits.req.is_load := false.B
  alloc_arb.io.in(nLoadPipes + 1).bits.req.is_store := false.B
  alloc_arb.io.in(nLoadPipes + 1).bits.req.pipe_id := 0.U
  alloc_arb.io.in(nLoadPipes + 1).bits.req.store_data := 0.U
  alloc_arb.io.in(nLoadPipes + 1).bits.req.store_mask := 0.U
  alloc_arb.io.in(nLoadPipes + 1).bits.req.store_id := 0.U
  alloc_arb.io.in(nLoadPipes + 1).bits.allocIdx := atomicAllocIdx
  alloc_arb.io.in(nLoadPipes + 1).bits.merge := atomicCanMerge
  atomic_req.ready := atomicCanIssue && alloc_arb.io.in(nLoadPipes + 1).ready

  val atomicFire = alloc_arb.io.in(nLoadPipes + 1).fire
  io.atomic_mshr_id := Mux(atomicFire, atomicAllocIdx, 0.U)

  alloc_arb.io.out.ready := true.B
  val grantedReq = alloc_arb.io.out.bits.req
  val grantedIdx = alloc_arb.io.out.bits.allocIdx
  val grantedMerge = alloc_arb.io.out.bits.merge
  val grantedFire = alloc_arb.io.out.fire

  val emptyMissReq = 0.U.asTypeOf(new DcacheMissReq(params))
  for (i <- 0 until nMSHRs) {
    entries(i).io.primary_valid := false.B
    entries(i).io.primary_bits := emptyMissReq
    entries(i).io.secondary_valid := false.B
    entries(i).io.secondary_bits := emptyMissReq

    when (grantedFire && grantedIdx === i.U) {
      when (grantedMerge) {
        entries(i).io.secondary_valid := true.B
        entries(i).io.secondary_bits := grantedReq
      } .otherwise {
        entries(i).io.primary_valid := true.B
        entries(i).io.primary_bits := grantedReq
      }
    }
  }
  
  // ========== 内存接口仲裁 ==========
  // Acquire 仲裁
  val acquire_arb = Module(new Arbiter(new Bundle {
    val paddr = UInt(PAddrBits.W)
    val cmd = UInt(3.W)
  }, nMSHRs))
  
  for (i <- 0 until nMSHRs) {
    acquire_arb.io.in(i) <> entries(i).io.mem_acquire
  }
  
  // 连接 Acquire 并添加 transaction ID
  io.mem_acquire.valid := acquire_arb.io.out.valid
  io.mem_acquire.bits.paddr := addr_align_block(acquire_arb.io.out.bits.paddr)
  io.mem_acquire.bits.cmd := acquire_arb.io.out.bits.cmd
  io.mem_acquire.bits.id := acquire_arb.io.chosen  // 使用 MSHR ID 作为 transaction ID
  acquire_arb.io.out.ready := io.mem_acquire.ready

  dontTouch(io.mem_acquire)

  // when (io.mem_acquire.fire) {
  //   printf(p"[MissQueue] mem_acquire fire mshr=${io.mem_acquire.bits.id} cmd=${io.mem_acquire.bits.cmd} paddr=0x${Hexadecimal(io.mem_acquire.bits.paddr)}\n")
  // }
  
  // GrantAck 仲裁
  val grantack_arb = Module(new Arbiter(new Bundle {
    val sink = UInt(SSTileLink.corkSinkBits.W)
  }, nMSHRs))
  
  for (i <- 0 until nMSHRs) {
    grantack_arb.io.in(i) <> entries(i).io.mem_finish
  }
  io.mem_finish <> grantack_arb.io.out
  
  // Refill 请求仲裁
  val refill_arb = Module(new Arbiter(new Bundle {
    val paddr = UInt(PAddrBits.W)
    val vaddr = UInt(ssParams.vaddrBitsExtended.W)
    val is_store = Bool()
    val store_id = UInt(log2Ceil(backendParams.sbufferSize).W)
  }, nMSHRs))
  
  for (i <- 0 until nMSHRs) {
    refill_arb.io.in(i) <> entries(i).io.refill_req
  }
  
  // 连接 refill 请求，添加 MSHR ID
  io.refill_req.valid := refill_arb.io.out.valid
  io.refill_req.bits.paddr := refill_arb.io.out.bits.paddr
  io.refill_req.bits.vaddr := refill_arb.io.out.bits.vaddr
  io.refill_req.bits.mshr_id := refill_arb.io.chosen
  io.refill_req.bits.is_store := refill_arb.io.out.bits.is_store
  io.refill_req.bits.store_id := refill_arb.io.out.bits.store_id
  refill_arb.io.out.ready := io.refill_req.ready

  io.refill_data := Mux1H(entries.zipWithIndex.map{ case(e,i) => ((io.fromMainPipe.s2_mshr_id === i.U) , e.io.refill_data) })

  dontTouch(io.refill_data)
  
  // Grant 分发（支持乱序响应和 burst 传输）
  // 根据 transaction ID 将 Grant 路由到对应的 MSHR
  for (i <- 0 until nMSHRs) {
    // 默认所有 entry 的 Grant 输入无效
    entries(i).io.mem_grant.valid := false.B
    entries(i).io.mem_grant.bits.data := 0.U
    entries(i).io.mem_grant.bits.sink := 0.U
    entries(i).io.mem_grant.bits.is_first := false.B
    entries(i).io.mem_grant.bits.is_last := false.B
    
    // 根据 ID 分发 Grant（支持乱序）
    when (io.mem_grant.fire && io.mem_grant.bits.id === i.U) {
      entries(i).io.mem_grant.valid := true.B
      entries(i).io.mem_grant.bits.data := io.mem_grant.bits.data
      entries(i).io.mem_grant.bits.sink := io.mem_grant.bits.sink
      entries(i).io.mem_grant.bits.is_first := io.mem_grant.bits.is_first
      entries(i).io.mem_grant.bits.is_last := io.mem_grant.bits.is_last
    }
    
    // L2 hint 分发
    entries(i).io.l2_hint := io.l2_hint.valid && io.l2_hint.bits.mshr_id === i.U
    
    // Refill 响应分发
    entries(i).io.refill_resp.valid := io.refill_resp.valid && io.refill_resp.bits.mshr_id === i.U
    entries(i).io.refill_resp.bits.is_store := io.refill_resp.bits.is_store
    entries(i).io.refill_resp.bits.store_id := io.refill_resp.bits.store_id
  }
  
  // Grant 总是 ready（每个 MSHR 都有自己的 buffer）
  io.mem_grant.ready := true.B

  // when (io.mem_grant.fire) {
  //   printf(p"[MissQueue] mem_grant fire mshr=${io.mem_grant.bits.id} first=${io.mem_grant.bits.is_first} last=${io.mem_grant.bits.is_last} data=0x${Hexadecimal(io.mem_grant.bits.data)} sink=${io.mem_grant.bits.sink}\n")
  // }
  
  // ========== 数据前递逻辑 ==========
  for (i <- 0 until nLoadPipes) {
    val fwd_paddr = io.forward(i).paddr
    
    // 连接每个 entry 的前递接口
    entries.foreach { e =>
      e.io.forward(i).paddr := fwd_paddr
    }
    
    // 收集所有 entry 的前递结果
    val fwd_valid_vec = VecInit(entries.map(_.io.forward(i).valid))
    val fwd_data_vec = VecInit(entries.map(_.io.forward(i).data))
    
    val has_fwd = fwd_valid_vec.reduce(_||_)
    val fwd_idx = PriorityEncoder(fwd_valid_vec)
    
    io.forward(i).valid := has_fwd
    io.forward(i).data := Mux(has_fwd, fwd_data_vec(fwd_idx), 0.U)
  }

  when (io.debugSnapshot) {
    printf(
      p"  MissQ has_free=$has_free mshr_ready=0x${Hexadecimal(io.mshr_ready.asUInt)} " +
      p"primary_ready=0x${Hexadecimal(primary_ready_vec.asUInt)}\n"
    )
    for (i <- 0 until nMSHRs) {
      val entry = entries(i)
      when (entry.io.debug.valid) {
        printf(
          p"  MSHR[$i] state=${entry.io.debug.state} paddr=0x${Hexadecimal(entry.io.debug.paddr)} " +
          p"isStore=${entry.io.debug.isPrimaryStore} mergedLoad=0x${Hexadecimal(entry.io.debug.mergedLoad)} " +
          p"mergedStore=${entry.io.debug.mergedStore} refillValid=${entry.io.debug.refillValid} " +
          p"releaseDelay=${entry.io.debug.refillReleaseDelay}\n"
        )
      }
    }
  }
}

object MissQueue {
  def apply(params: NonBlockingDCacheParams)(implicit p: Parameters): MissQueue = {
    Module(new MissQueue(params))
  }
}
