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
  
  // ========== 分配仲裁器 ==========
  val alloc_arb = Module(new RRArbiter(UInt(2.W), nLoadPipes + 2))
  
  // ========== Load 分配逻辑 ==========
  // 为每个 Load pipe 创建分配请求信号
  val load_primary_fire = Wire(Vec(nLoadPipes, Bool()))
  val load_secondary_fire = Wire(Vec(nLoadPipes, Bool()))
  val load_alloc_idx = Wire(Vec(nLoadPipes, UInt(log2Ceil(nMSHRs).W)))
  
  for (i <- 0 until nLoadPipes) {
    val req = io.load_alloc(i)
    val paddr = req.bits.paddr
    val valid = req.valid
    
    // 有匹配的一定不是首次分配的
    val match_vec = VecInit(entries.map { e =>
      valid && e.io.req_addr.valid && getBlockAddr(e.io.req_addr.bits) === getBlockAddr(paddr)
    })
    val alias_match_vec = VecInit(entries.map(e => isAliasMatch(e.io.req_vaddr.bits, req.bits.vaddr)))

    val secondary_ready_vec = VecInit(entries.map(_.io.secondary_ready))
    val merge_vec = match_vec.zip(alias_match_vec).zip(secondary_ready_vec).map {
      case ((m, a), r) => m && a && r
    }
    val reject_vec = match_vec.zip(alias_match_vec).zip(secondary_ready_vec).map {
      case ((m, a), r) => m && (!a || !r)
    }
    val can_merge = Cat(merge_vec).orR
    val merge_idx = PriorityEncoder(merge_vec)

    dontTouch(can_merge)
    dontTouch(merge_idx)
    
    
    // 检查是否需要阻塞（与 WBQ 冲突）
    val wbq_conflict = io.wbq_block_addr.map(wb => 
      wb.valid && getBlockAddr(wb.bits) === getBlockAddr(paddr)
    ).reduce(_||_)
    
    // 检查是否需要阻塞（地址匹配但不能合并）
    val should_block = Cat(reject_vec).orR
    
    // 连接到仲裁器
    // 所有分配请求（Primary 和 Secondary）都需要通过仲裁器
    val need_alloc = valid && !wbq_conflict && !should_block && ((can_merge && !should_block) || (!can_merge && has_free))
    alloc_arb.io.in(i).valid := need_alloc
    alloc_arb.io.in(i).bits := 0.U  // 0 表示 Load
    
    // 只有仲裁成功才 ready
    val arb_grant = alloc_arb.io.in(i).ready
    req.ready := arb_grant
    
    // 记录分配信息
    load_primary_fire(i) := req.fire && !can_merge
    load_secondary_fire(i) := req.fire && can_merge
    load_alloc_idx(i) := Mux(can_merge, merge_idx, free_idx)
    
    when (req.fire) {
      when (can_merge) {
        // printf(p"[MissQueue] Load[$i] Secondary Miss merged to MSHR[$merge_idx]\n")
      } .otherwise {
        // printf(p"[MissQueue] Load[$i] Primary Miss allocated MSHR[$free_idx]\n")
      }
    }
  }

  io.toLoadUnit.mshr_id := VecInit((0 until nLoadPipes).map { i =>
    Mux(load_primary_fire(i) || load_secondary_fire(i), load_alloc_idx(i), 0.U)
  })
  
  // 统一处理 Load 分配
  for (i <- 0 until nMSHRs) {
    // Primary Miss 分配
    val primary_sel = VecInit(load_primary_fire.zipWithIndex.map { case (fire, idx) =>
      fire && load_alloc_idx(idx) === i.U
    })
    val has_primary = primary_sel.reduce(_||_)
    val primary_idx = PriorityEncoder(primary_sel)
    
    when (has_primary) {
      entries(i).io.primary_valid := true.B
      entries(i).io.primary_bits.paddr := io.load_alloc(primary_idx).bits.paddr
      entries(i).io.primary_bits.vaddr := io.load_alloc(primary_idx).bits.vaddr
      entries(i).io.primary_bits.cmd := 0.U
      entries(i).io.primary_bits.is_load := true.B
      entries(i).io.primary_bits.is_store := false.B
      entries(i).io.primary_bits.pipe_id := primary_idx
      entries(i).io.primary_bits.store_data := 0.U
      entries(i).io.primary_bits.store_mask := 0.U
      entries(i).io.primary_bits.store_id := 0.U
    } .otherwise {
      entries(i).io.primary_valid := false.B
      entries(i).io.primary_bits.paddr := 0.U
      entries(i).io.primary_bits.vaddr := 0.U
      entries(i).io.primary_bits.cmd := 0.U
      entries(i).io.primary_bits.is_load := false.B
      entries(i).io.primary_bits.is_store := false.B
      entries(i).io.primary_bits.pipe_id := 0.U
      entries(i).io.primary_bits.store_data := 0.U
      entries(i).io.primary_bits.store_mask := 0.U
      entries(i).io.primary_bits.store_id := 0.U
    }
    
    // Secondary Miss 合并
    // 由于仲裁器限制，每个 cycle 最多只有一个 Load 可以合并
    val secondary_sel = VecInit(load_secondary_fire.zipWithIndex.map { case (fire, idx) =>
      fire && load_alloc_idx(idx) === i.U
    })
    val has_secondary = secondary_sel.reduce(_||_)
    val secondary_idx = PriorityEncoder(secondary_sel)
    
    when (has_secondary) {
      entries(i).io.secondary_valid := true.B
      entries(i).io.secondary_bits.is_load := true.B
      entries(i).io.secondary_bits.is_store := false.B
      entries(i).io.secondary_bits.pipe_id := secondary_idx
      entries(i).io.secondary_bits.paddr := io.load_alloc(secondary_idx).bits.paddr
      entries(i).io.secondary_bits.vaddr := io.load_alloc(secondary_idx).bits.vaddr
      entries(i).io.secondary_bits.cmd := 0.U
      entries(i).io.secondary_bits.store_data := 0.U
      entries(i).io.secondary_bits.store_mask := 0.U
      entries(i).io.secondary_bits.store_id := 0.U
    } .otherwise {
      entries(i).io.secondary_valid := false.B
      entries(i).io.secondary_bits.is_load := false.B
      entries(i).io.secondary_bits.is_store := false.B
      entries(i).io.secondary_bits.pipe_id := 0.U
      entries(i).io.secondary_bits.paddr := 0.U
      entries(i).io.secondary_bits.vaddr := 0.U
      entries(i).io.secondary_bits.cmd := 0.U
      entries(i).io.secondary_bits.store_data := 0.U
      entries(i).io.secondary_bits.store_mask := 0.U
      entries(i).io.secondary_bits.store_id := 0.U
    }
  }
  
  // ========== Store 分配逻辑 ==========
  val store_req = io.store_alloc
  val store_paddr = store_req.bits.paddr
  
  // 为 Store 单独检查地址匹配
  val store_match_vec = VecInit(entries.map { e =>
    e.io.req_addr.valid && getBlockAddr(e.io.req_addr.bits) === getBlockAddr(store_paddr)
  })
  val store_alias_match_vec = VecInit(entries.map(e => isAliasMatch(e.io.req_vaddr.bits, store_req.bits.vaddr)))
  val store_secondary_ready_vec = VecInit(entries.map(_.io.secondary_ready))
  val store_merge_vec = store_match_vec.zip(store_alias_match_vec).zip(store_secondary_ready_vec).map {
    case ((m, a), r) => m && a && r
  }
  val store_reject_vec = store_match_vec.zip(store_alias_match_vec).zip(store_secondary_ready_vec).map {
    case ((m, a), r) => m && (!a || !r)
  }
  val store_can_merge = Cat(store_merge_vec).orR
  val store_merge_idx = PriorityEncoder(store_merge_vec)
  
  // 检查是否需要阻塞（与 WBQ 冲突）
  val store_wbq_conflict = io.wbq_block_addr.map(wb => 
    wb.valid && getBlockAddr(wb.bits) === getBlockAddr(store_paddr)
  ).reduce(_||_)
  
  // 检查是否需要阻塞（地址匹配但不能合并）
  val store_should_block = Cat(store_reject_vec).orR
  
  // 连接到仲裁器（使用最后一个端口）
  // 所有分配请求（Primary 和 Secondary）都需要通过仲裁器
  val store_need_alloc = store_req.valid && !store_wbq_conflict && !store_should_block && ((store_can_merge && !store_should_block) || has_free)
  alloc_arb.io.in(nLoadPipes).valid := store_need_alloc
  alloc_arb.io.in(nLoadPipes).bits := 1.U  // 1 表示 Store
  
  // 只有仲裁成功才 ready
  val store_arb_grant = alloc_arb.io.in(nLoadPipes).ready
  store_req.ready := store_arb_grant
  
  // Store 分配信号
  val store_primary_fire = store_req.fire && !store_can_merge
  val store_secondary_fire = store_req.fire && store_can_merge
  val store_alloc_idx = Mux(store_can_merge, store_merge_idx, free_idx)

  dontTouch(store_alloc_idx)
  dontTouch(store_primary_fire)
  dontTouch(store_secondary_fire)

  val atomic_req = io.atomic_alloc
  val atomic_paddr = atomic_req.bits.paddr
  val atomic_match_vec = VecInit(entries.map { e =>
    atomic_req.valid && e.io.req_addr.valid && getBlockAddr(e.io.req_addr.bits) === getBlockAddr(atomic_paddr)
  })
  val atomic_alias_match_vec = VecInit(entries.map(e => isAliasMatch(e.io.req_vaddr.bits, atomic_req.bits.vaddr)))
  val atomic_secondary_ready_vec = VecInit(entries.map(_.io.secondary_ready))
  val atomic_merge_vec = atomic_match_vec.zip(atomic_alias_match_vec).zip(atomic_secondary_ready_vec).map {
    case ((m, a), r) => m && a && r
  }
  val atomic_reject_vec = atomic_match_vec.zip(atomic_alias_match_vec).zip(atomic_secondary_ready_vec).map {
    case ((m, a), r) => m && (!a || !r)
  }
  val atomic_can_merge = Cat(atomic_merge_vec).orR
  val atomic_merge_idx = PriorityEncoder(atomic_merge_vec)
  val atomic_wbq_conflict = io.wbq_block_addr.map(wb =>
    wb.valid && getBlockAddr(wb.bits) === getBlockAddr(atomic_paddr)
  ).reduce(_||_)
  val atomic_should_block = Cat(atomic_reject_vec).orR
  val atomic_need_alloc = atomic_req.valid && !atomic_wbq_conflict && !atomic_should_block &&
    ((atomic_can_merge && !atomic_should_block) || (!atomic_can_merge && has_free))
  alloc_arb.io.in(nLoadPipes + 1).valid := atomic_need_alloc
  alloc_arb.io.in(nLoadPipes + 1).bits := 2.U
  atomic_req.ready := alloc_arb.io.in(nLoadPipes + 1).ready

  val atomic_primary_fire = atomic_req.fire && !atomic_can_merge
  val atomic_secondary_fire = atomic_req.fire && atomic_can_merge
  val atomic_alloc_idx = Mux(atomic_can_merge, atomic_merge_idx, free_idx)
  io.atomic_mshr_id := Mux(atomic_req.fire, atomic_alloc_idx, 0.U)

  
  // when (store_req.fire) {
  //   // when (store_can_merge) {
  //   //   printf(p"[MissQueue] store secondary merge mshr=${store_merge_idx} paddr=0x${Hexadecimal(store_paddr)} id=${store_req.bits.id}\n")
  //   // } .otherwise {
  //   //   printf(p"[MissQueue] store primary alloc mshr=${free_idx} paddr=0x${Hexadecimal(store_paddr)} id=${store_req.bits.id}\n")
  //   // }
  // }

  
  // 仲裁器输出（用于调试）
  alloc_arb.io.out.ready := true.B
    when (alloc_arb.io.out.fire) {
    when (alloc_arb.io.out.bits === 0.U) {
      // printf(p"[MissQueue] Arbiter granted Load allocation\n")
    } .elsewhen (alloc_arb.io.out.bits === 1.U) {
      // printf(p"[MissQueue] Arbiter granted Store allocation\n")
    } .otherwise {
      // printf(p"[MissQueue] Arbiter granted Atomic allocation\n")
    }
  }
  
  // 统一处理 Store 分配（与 Load 分配合并）
  for (i <- 0 until nMSHRs) {
    // 检查是否有 Store Primary Miss
    val store_primary_match = store_primary_fire && store_alloc_idx === i.U
    // 检查是否有 Store Secondary Miss
    val store_secondary_match = store_secondary_fire && store_alloc_idx === i.U
    
    // Primary Miss: Load 优先，如果没有 Load 则处理 Store
    val has_load_primary = load_primary_fire.zipWithIndex.map { case (fire, idx) =>
      fire && load_alloc_idx(idx) === i.U
    }.reduce(_||_)
    
    when (store_primary_match && !has_load_primary) {
      entries(i).io.primary_valid := true.B
      entries(i).io.primary_bits.paddr := store_paddr
      entries(i).io.primary_bits.vaddr := store_req.bits.vaddr
      entries(i).io.primary_bits.cmd := 1.U
      entries(i).io.primary_bits.is_load := false.B
      entries(i).io.primary_bits.is_store := true.B
      entries(i).io.primary_bits.pipe_id := 0.U
      entries(i).io.primary_bits.store_data := store_req.bits.data
      entries(i).io.primary_bits.store_mask := store_req.bits.mask
      entries(i).io.primary_bits.store_id := store_req.bits.id
    }
    
    // Secondary Miss: Load 和 Store 可以同时合并
    val has_load_secondary = load_secondary_fire.zipWithIndex.map { case (fire, idx) =>
      fire && load_alloc_idx(idx) === i.U
    }.reduce(_||_)
    
    when (store_secondary_match && !has_load_secondary) {
      entries(i).io.secondary_valid := true.B
      entries(i).io.secondary_bits.is_load := false.B
      entries(i).io.secondary_bits.is_store := true.B
      entries(i).io.secondary_bits.pipe_id := 0.U
      entries(i).io.secondary_bits.paddr := store_req.bits.paddr
      entries(i).io.secondary_bits.vaddr := store_req.bits.vaddr
      entries(i).io.secondary_bits.cmd := 1.U
      entries(i).io.secondary_bits.store_data := store_req.bits.data
      entries(i).io.secondary_bits.store_mask := store_req.bits.mask
      entries(i).io.secondary_bits.store_id := store_req.bits.id
    }

    val atomic_primary_match = atomic_primary_fire && atomic_alloc_idx === i.U
    val atomic_secondary_match = atomic_secondary_fire && atomic_alloc_idx === i.U

    when (atomic_primary_match && !has_load_primary && !store_primary_match) {
      entries(i).io.primary_valid := true.B
      entries(i).io.primary_bits.paddr := atomic_paddr
      entries(i).io.primary_bits.vaddr := atomic_req.bits.vaddr
      entries(i).io.primary_bits.cmd := 0.U
      entries(i).io.primary_bits.is_load := false.B
      entries(i).io.primary_bits.is_store := false.B
      entries(i).io.primary_bits.pipe_id := 0.U
      entries(i).io.primary_bits.store_data := 0.U
      entries(i).io.primary_bits.store_mask := 0.U
      entries(i).io.primary_bits.store_id := 0.U
    }

    when (atomic_secondary_match && !has_load_secondary && !store_secondary_match) {
      entries(i).io.secondary_valid := true.B
      entries(i).io.secondary_bits.is_load := false.B
      entries(i).io.secondary_bits.is_store := false.B
      entries(i).io.secondary_bits.pipe_id := 0.U
      entries(i).io.secondary_bits.paddr := atomic_paddr
      entries(i).io.secondary_bits.vaddr := atomic_req.bits.vaddr
      entries(i).io.secondary_bits.cmd := 0.U
      entries(i).io.secondary_bits.store_data := 0.U
      entries(i).io.secondary_bits.store_mask := 0.U
      entries(i).io.secondary_bits.store_id := 0.U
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
}

object MissQueue {
  def apply(params: NonBlockingDCacheParams)(implicit p: Parameters): MissQueue = {
    Module(new MissQueue(params))
  }
}
