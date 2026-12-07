package superscalar.lsu

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.backend.BackendParams
import superscalar.backend.exu.{MemoryRequest}
import superscalar.backend.BackendBundles.ExuOutBundle
import superscalar.backend.rob.RobPtr
import superscalar.lsu.dcache._
import superscalar._
import utility._

/**
 * LoadUnit - Load 指令执行单元
 * 
 * LoadUnit 是一个 4 级握手型流水线，负责执行 Load 指令：
 * - s0：接收访存请求，访问 TLB 和 DCache tag
 * - s1：接收 TLB 响应，访问 DCache data，查询 Store 前递
 * - s2：RAW 违例检查，决定是否需要重发, 获取Dcache data
 * - s3：写回数据到寄存器文件
 * 
 */

class LoadUnit(params: NonBlockingDCacheParams = NonBlockingDCacheParams())(implicit p: Parameters) extends SSModule {
  val io = IO(new Bundle {
    // 输入：来自 AguExu 的访存请求
    val memReq = Flipped(Decoupled(new MemoryRequest))
    
    // 输出：写回请求
    val writeBack = Decoupled(new ExuOutBundle)
    
    // TLB 接口
    val tlb = new TLBReq
    
    // DCache 接口
    val dcache = new DCacheLoadIO(params)

    // Uncache/MMIO 接口
    val uncache = Decoupled(new LoadUncacheReq)
    
    // Store 前递接口
    // StoreForwardIO.req 是 Flipped(Decoupled)：LoadUnit 作为 requester，整体需要 Flipped
    val storeForward = Flipped(new StoreForwardIO)
    
    // LoadQueue 接口
    val lq = new Bundle {
      val update = Decoupled(new LoadQueueUpdateReq)
      // val raw_check = new Bundle {
      //   val valid = Output(Bool())
      //   val bits = Output(new Bundle {
      //     val lqIdx = UInt(log2Ceil(ssParams.loadQueueSize).W)
      //     val paddr = UInt(PAddrBits.W)
      //   })
      //   val resp = Input(new Bundle {
      //     val violation = Bool()
      //   })
      // }
    }
    
    // 控制信号
    val redirect = Flipped(Valid(new RedirectBundle))
    val robHead = Input(new RobPtr)
    
    // 重发接口
    val replay = Flipped(Decoupled(new LoadReplayReq))
    val storeConflict = Input(Vec(BackendParams().numStorePipe, Valid(new StoreLoadQuery)))
    val rawInFlight = Output(Valid(new LoadRAWInFlight))
    val debug = Output(new LoadUnitDebugSignals)
  })
  
  private val backendParams = BackendParams()
  
  // ========== 流水线控制信号 ==========
  
  // 各阶段的valid和ready信号
  val s0_valid,s1_valid,s2_valid,s3_valid = Wire(Bool())
  val s0_ready,s1_ready,s2_ready,s3_ready = Wire(Bool())
  val s0_flush,s1_flush,s2_flush,s3_flush = Wire(Bool())

  val s0_fire,s1_fire,s2_fire,s3_fire = Wire(Bool())

  

  dontTouch(s0_fire)
  dontTouch(s1_fire)
  dontTouch(s2_fire)

  dontTouch(s0_ready)
  dontTouch(s1_ready)
  dontTouch(s2_ready)
  
  // ========== Stage 0: TLB and DCache Tag Access ==========
  // 选择请求来源：重发请求优先于新请求
  s0_valid := io.replay.valid || io.memReq.valid
  
  // 从重发请求构造 MemoryRequest
  val s0_replay_req = Wire(new MemoryRequest)
  s0_replay_req.uop := io.replay.bits.uop
  s0_replay_req.vaddr := io.replay.bits.vaddr
  s0_replay_req.paddr_valid := io.replay.bits.paddr_valid
  s0_replay_req.paddr := io.replay.bits.paddr
  s0_replay_req.data := 0.U

  
  val s0_req = Mux(io.replay.valid, s0_replay_req, io.memReq.bits)

  s0_flush := s0_req.uop.rob_ptr.needFlush(io.redirect)
  
  // 地址对齐检查
  val s0_misaligned = MuxLookup(s0_req.uop.mem_size, false.B)(Seq(
    0.U -> false.B,                    // Byte: 总是对齐
    1.U -> (s0_req.vaddr(0) =/= 0.U),   // Half: 检查最低位
    2.U -> (s0_req.vaddr(1, 0) =/= 0.U), // Word: 检查低2位
    3.U -> (s0_req.vaddr(2, 0) =/= 0.U)  // Double: 检查低3位
  ))

  
  // 检查是否跨16B边界
  val s0_cross_16b = (s0_req.vaddr(3, 0) + (1.U << s0_req.uop.mem_size)) > 16.U
  val s0_misalign_exception = s0_misaligned
  
  // s0_ready取决于s1是否能接收（s1_ready）且没有flush
  // A cacheable request may be held at the LSU input while the DCache's
  // single metadata SRAM port is occupied. Do not consume it until both
  // this pipeline and the DCache accept it.
  val dcache_s0_valid = s0_valid && s1_ready && !s0_misalign_exception && !s0_flush
  io.dcache.toDcache.s0_valid := dcache_s0_valid
  io.dcache.toDcache.s0_vaddr := s0_req.vaddr

  s0_ready := s1_ready && (s0_misalign_exception || io.dcache.fromDcache.s0_ready)
  s0_fire := s0_valid && s0_ready && !s0_flush
  
  // 握手逻辑
  io.memReq.ready := !io.replay.valid && s0_ready 
  io.replay.ready := s0_ready 

  // TLBReq 沿用旧契约：当 is_paddr=1 时，vaddr 字段实际承载物理地址。
  // replay 仍然保留原始 vaddr 供 VIPT/store-forward 使用，但送 TLB 时需要复用旧编码。
  io.tlb.req.valid := s0_fire && !s0_misalign_exception && !s0_flush
  io.tlb.req.bits.vaddr := Mux(s0_req.paddr_valid, s0_req.paddr, s0_req.vaddr)
  io.tlb.req.bits.cmd := s0_req.uop.mem_cmd
  io.tlb.req.bits.size := s0_req.uop.mem_size
  io.tlb.req.bits.is_paddr := s0_req.paddr_valid
  
  // DCache tag 访问
  // ========== Stage 0 -> Stage 1 流水线寄存器 ==========
  
  // s1_valid的更新逻辑
  s1_valid := generatePipeControl(s0_fire,s1_fire,s1_flush)
  
  val s1_req = RegEnable(s0_req, s0_fire)
  val s1_misalign_exception = RegEnable(s0_misalign_exception, s0_fire)

  s1_flush := s1_req.uop.rob_ptr.needFlush(io.redirect)
  
  // ========== Stage 1: DCache Data Access and Store Forwarding ==========

  val s1_paddr = DataHoldBypass(io.tlb.resp.paddr, RegNext(s0_fire))
  val s1_tlb_miss = DataHoldBypass(io.tlb.resp.miss, RegNext(s0_fire))
  val s1_tlb_exception = DataHoldBypass(io.tlb.resp.exception, RegNext(s0_fire))
  val s1_exc_cause = DataHoldBypass(io.tlb.resp.exc_cause, RegNext(s0_fire))
  // val s1_uncache = DataHoldBypass(!io.tlb.resp.miss && !io.tlb.resp.exception && !io.tlb.resp.cacheable,RegNext(s0_fire))
  val s1_mmio_from_tlb = DataHoldBypass(io.tlb.resp.mmio, RegNext(s0_fire))
  val s1_mmio = Mux(s1_misalign_exception, false.B, s1_mmio_from_tlb)
  // PMP normally arrives after this request enters S2. If S1 is blocked, save
  // the early response so the shared TLB port cannot overwrite its result.
  val s1_pmp_hold_valid = RegInit(false.B)
  val s1_pmp_hold_exception = RegInit(false.B)
  val s1_pmp_hold_cacheable = RegInit(false.B)
  val s1_pmp_hold_mmio = RegInit(false.B)
  // A response following last cycle's S1 transfer belongs to that older S2
  // request; only an unconsumed response can be saved for the current S1.
  val s1_pmp_for_this_req = io.tlb.resp.pmp_valid && !RegNext(s1_fire, false.B)
  val s1_pmp_available = s1_pmp_hold_valid || s1_pmp_for_this_req
  val s1_pmp_exception = Mux(s1_pmp_hold_valid,
    s1_pmp_hold_exception, io.tlb.resp.pmp_exception)
  val s1_pmp_cacheable = Mux(s1_pmp_hold_valid,
    s1_pmp_hold_cacheable, io.tlb.resp.pmp_cacheable)
  val s1_pmp_mmio = Mux(s1_pmp_hold_valid,
    s1_pmp_hold_mmio, io.tlb.resp.pmp_mmio)
  val s1_uncache = Mux(
    s1_misalign_exception,
    false.B,
    DataHoldBypass(
      !io.tlb.resp.miss &&
      !io.tlb.resp.exception &&
      !io.tlb.resp.cacheable,
      RegNext(s0_fire)
    )
  )

  
  // 合并异常
  val s1_has_exception = s1_misalign_exception || s1_tlb_exception
  val s1_exception_cause = Mux(s1_misalign_exception,
    freechips.rocketchip.rocket.Causes.misaligned_load.U(ssParams.xlen.W),
    s1_exc_cause
  )

  def olderStoreConflict(req: MemoryRequest, paddr: UInt): Bool = {
    io.storeConflict.map { store =>
      store.valid && (req.uop.stq_ptr > store.bits.sqIdx) &&
        LoadStoreConflict.byteOverlap(store.bits.paddr, store.bits.mask, paddr, req.uop.mem_size)
    }.reduce(_ || _)
  }

  val s1_conflict_now = s1_valid && !s1_tlb_miss && !s1_has_exception &&
    !s1_uncache && !s1_flush && olderStoreConflict(s1_req, s1_paddr)
  val s1_conflict_seen = RegInit(false.B)
  when (s0_fire || s1_flush || s1_fire) {
    s1_conflict_seen := false.B
  }.elsewhen (s1_conflict_now) {
    s1_conflict_seen := true.B
  }
  val s1_store_conflict = s1_conflict_seen || s1_conflict_now

  val s1_dcache_kill = s1_tlb_miss || s1_has_exception || s1_flush || s1_uncache
  val s1_dcache_kill_with_pmp = s1_dcache_kill ||
    (s1_pmp_available && s1_pmp_exception)
  val s1_forward_ready = io.storeForward.req.ready || s1_dcache_kill_with_pmp

  // Keep both S1 stages aligned under downstream or store-forwarding
  // backpressure. A denied DCache data read is reported as S2 replay.
  s1_ready := !s1_valid ||
    (s2_ready && io.dcache.fromDcache.s1_ready && s1_forward_ready) ||
    s1_flush

  s1_fire := s1_valid && s2_ready && !s1_flush &&
    io.dcache.fromDcache.s1_ready && s1_forward_ready

  when (s1_flush || s1_fire) {
    s1_pmp_hold_valid := false.B
  } .elsewhen (s1_valid && s1_pmp_for_this_req && !s1_fire) {
    s1_pmp_hold_valid := true.B
    s1_pmp_hold_exception := io.tlb.resp.pmp_exception
    s1_pmp_hold_cacheable := io.tlb.resp.pmp_cacheable
    s1_pmp_hold_mmio := io.tlb.resp.pmp_mmio
  }
  
  // DCache data 访问
  io.dcache.toDcache.s1_paddr := s1_paddr
  io.dcache.toDcache.s1_kill := s1_dcache_kill_with_pmp
  io.dcache.toDcache.s1_block_store_forward := s1_valid &&
    !s1_dcache_kill_with_pmp && !s1_forward_ready
  io.dcache.toDcache.s1_block_store_forward_head :=
    io.dcache.toDcache.s1_block_store_forward && s1_req.uop.rob_ptr === io.robHead
  io.dcache.toDcache.s1_block_flush := s1_valid && s1_flush
  // DCache has its own S1 register, but the request also depends on the
  // store-forwarding lookup.  Keep both pipelines on the same transfer.
  io.dcache.toDcache.s1_allow := s1_valid && s2_ready && !s1_flush && s1_forward_ready
  
  // Store 前递查询

  io.storeForward.lookupStart := RegNext(s0_fire, false.B)
  io.storeForward.probeValid := s1_valid && !s1_dcache_kill_with_pmp
  io.storeForward.req.valid := s1_fire && !s1_uncache &&
    !(s1_pmp_available && s1_pmp_exception)
  io.storeForward.req.bits.vaddr := s1_req.vaddr
  io.storeForward.req.bits.paddr := s1_paddr
  io.storeForward.req.bits.size := s1_req.uop.mem_size
  io.storeForward.req.bits.stqIdx := s1_req.uop.stq_ptr
  // 本设计中前递响应为 1-cycle latency（StoreQueue / SBuffer 内部打拍），LoadUnit 总是 ready
  io.storeForward.resp.ready := true.B

  io.uncache.valid := false.B
  io.uncache.bits := 0.U.asTypeOf(new LoadUncacheReq)

  
  // ========== Stage 1 -> Stage 2 流水线寄存器 ==========

  s2_valid := generatePipeControl(s1_fire, s2_fire, s2_flush)

  
  // s2_ready取决于s3是否能接收或s2当前为空
  s2_ready := !s2_valid || s3_ready || s2_flush
  s2_fire := s2_valid && s3_ready && !s2_flush
  
  val s2_req = RegEnable(s1_req, s1_fire)
  val s2_paddr = RegEnable(s1_paddr, s1_fire)
  val s2_tlb_miss = RegEnable(s1_tlb_miss, s1_fire)
  val s2_tlb_exception = RegEnable(s1_has_exception, false.B, s1_fire)

  // DTLB translation is visible in S1, while the PMP/PMA result is the
  // registered response produced for that same request in S2.  Hold it
  // whenever S1/S2 stalls so a later TLB request cannot retag this load.
  val s2_pmp_early_valid = RegEnable(s1_pmp_available, false.B, s1_fire)
  val s2_pmp_early_exception = RegEnable(s1_pmp_exception, false.B, s1_fire)
  val s2_pmp_early_cacheable = RegEnable(s1_pmp_cacheable, false.B, s1_fire)
  val s2_pmp_early_mmio = RegEnable(s1_pmp_mmio, false.B, s1_fire)
  val s2_pmp_late_valid = DataHoldBypass(io.tlb.resp.pmp_valid, RegNext(s1_fire, false.B))
  val s2_pmp_late_exception = DataHoldBypass(io.tlb.resp.pmp_exception, RegNext(s1_fire, false.B))
  val s2_pmp_late_cacheable = DataHoldBypass(io.tlb.resp.pmp_cacheable, RegNext(s1_fire, false.B))
  val s2_pmp_late_mmio = DataHoldBypass(io.tlb.resp.pmp_mmio, RegNext(s1_fire, false.B))
  val s2_pmp_valid = s2_pmp_early_valid || s2_pmp_late_valid
  val s2_pmp_exception_raw = Mux(s2_pmp_early_valid,
    s2_pmp_early_exception, s2_pmp_late_exception)
  val s2_pmp_cacheable = Mux(s2_pmp_early_valid,
    s2_pmp_early_cacheable, s2_pmp_late_cacheable)
  val s2_pmp_mmio = Mux(s2_pmp_early_valid,
    s2_pmp_early_mmio, s2_pmp_late_mmio)
  // TLB exposes a PMP response for every accepted request, including a
  // translation miss or page fault.  Those responses carry the default
  // cacheability bits and must not turn an architectural exception into an
  // uncache request, otherwise S3 suppresses its exception writeback.
  val s2_pmp_usable = s2_pmp_valid && !s2_tlb_miss && !s2_tlb_exception
  val s2_pmp_exception = s2_pmp_valid && !s2_tlb_miss && !s2_tlb_exception && s2_pmp_exception_raw
  val s2_has_exception = s2_tlb_exception || s2_pmp_exception
  val s2_exception_cause = Mux(
    s2_pmp_exception,
    freechips.rocketchip.rocket.Causes.load_access.U(ssParams.xlen.W),
    RegEnable(s1_exception_cause, 0.U(ssParams.xlen.W), s1_fire)
  )
  val s2_uncache_early = RegEnable(s1_uncache, false.B, s1_fire)
  val s2_uncache = Mux(s2_pmp_usable, !s2_pmp_cacheable || s2_pmp_mmio, s2_uncache_early)
  val s2_mmio = Mux(s2_pmp_usable, s2_pmp_mmio, RegEnable(s1_mmio, false.B, s1_fire))

  val s2_forward_valid = DataHoldBypass(io.storeForward.resp.valid,RegNext(s1_fire && !s1_uncache))
  val s2_forward_data_ready = DataHoldBypass(io.storeForward.resp.bits.data_ready,RegNext(s1_fire && !s1_uncache))
  val s2_forward_data = DataHoldBypass(io.storeForward.resp.bits.data,RegNext(s1_fire && !s1_uncache))
  val s2_forward_mask = DataHoldBypass(io.storeForward.resp.bits.mask,RegNext(s1_fire && !s1_uncache))
  val s2_forward_hit_bits = DataHoldBypass(io.storeForward.resp.bits.hit, RegNext(s1_fire && !s1_uncache))
  val s2_forward_stq_idx = DataHoldBypass(io.storeForward.resp.bits.stq_idx, RegNext(s1_fire && !s1_uncache))
  val s2_forward_hit = s2_forward_valid && s2_forward_hit_bits

  s2_flush := s2_req.uop.rob_ptr.needFlush(io.redirect)

  val s2_conflict_now = s2_valid && !s2_tlb_miss && !s2_has_exception &&
    !s2_uncache && !s2_flush && olderStoreConflict(s2_req, s2_paddr)
  val s2_conflict_seen = RegInit(false.B)
  when (s1_fire) {
    s2_conflict_seen := s1_store_conflict
  }.elsewhen (s2_flush || s2_fire) {
    s2_conflict_seen := false.B
  }.elsewhen (s2_conflict_now) {
    s2_conflict_seen := true.B
  }
  val s2_store_conflict = s2_conflict_seen || s2_conflict_now
  
  // ========== Stage 2: RAW Check and Replay Decision ==========
  
  // 接收 DCache 响应
  // DCache completes S2 without waiting for LoadUnit writeback. Preserve
  // its first response if this load stalls behind an occupied S3.
  val s2_dcache_resp_valid = RegNext(s1_fire, false.B)
  val s2_dcache_miss = DataHoldBypass(io.dcache.fromDcache.s2_miss, s2_dcache_resp_valid)
  val s2_dcache_data = DataHoldBypass(io.dcache.fromDcache.s2_data, s2_dcache_resp_valid)
  val s2_mshr_id = DataHoldBypass(io.dcache.fromDcache.s2_mshr_id, s2_dcache_resp_valid)
  val s2_dcache_replay_mshr = DataHoldBypass(io.dcache.fromDcache.s2_replay, s2_dcache_resp_valid)
  val s2_dcache_replay_array_conflict =
    DataHoldBypass(io.dcache.fromDcache.s2_data_array_conflict, s2_dcache_resp_valid)

  dontTouch(s2_dcache_data)
  
  // RAW 违例检查
  // io.lq.raw_check.valid := s2_valid && !s2_tlb_miss && !s2_has_exception
  // io.lq.raw_check.bits.lqIdx := s2_req.uop.ldq_ptr.value
  // io.lq.raw_check.bits.paddr := s2_paddr
  // val s2_raw_violation = io.lq.raw_check.resp.violation
  
  // 决定是否需要重发
  // 如果 forward 成功，即使 dcache miss 也可以直接完成，不需要 replay
  // 只有当 forward 失败且 dcache miss 时，才需要 replay
  // val s2_forward_success = s2_forward_valid && s2_forward_data_ready && s2_forward_hit
  val s2_forward_mask_u8 = s2_forward_mask  // 8-bit mask，每一位对应一个字节
  
  // 根据 load size 生成期望的 mask（load 需要的所有字节）
  val s2_load_size = s2_req.uop.mem_size
  val s2_expected_mask = MuxLookup(s2_load_size, 0.U(8.W))(Seq(
    0.U -> "b00000001".U,  // Byte: 1 byte
    1.U -> "b00000011".U,  // Half: 2 bytes
    2.U -> "b00001111".U,  // Word: 4 bytes
    3.U -> "b11111111".U  // Double: 8 bytes
  ))
  
  // 检查 forward 是否完全覆盖：实际 mask 应该等于期望 mask
  val s2_forward_full_coverage = s2_forward_hit && (s2_forward_mask_u8 === s2_expected_mask)
  val s2_forward_partial_coverage = s2_forward_hit && !s2_forward_full_coverage
  
  val s2_forward_wait_replay = s2_forward_hit && !s2_forward_data_ready.asUInt.andR
  val s2_forward_success = s2_forward_hit && s2_forward_data_ready.asUInt.andR && s2_forward_full_coverage

  dontTouch(s2_forward_success)

  val s2_dcache_mshr_replay = s2_dcache_replay_mshr && !s2_forward_success
  val s2_dcache_array_conflict_replay = s2_dcache_replay_array_conflict && !s2_forward_success
  val s2_tlb_need_replay = s2_tlb_miss
  // A younger uncached load must not occupy S3 while waiting for ROB-head
  // permission: it would block an older cached replay behind it. Park it in
  // its existing LQ entry and retry when it is the oldest instruction.
  val s2_uncache_wait = s2_uncache && (s2_req.uop.rob_ptr =/= io.robHead)
  val s2_cache_need_replay = !s2_uncache && (
    (s2_dcache_miss && !s2_forward_success) ||  // forward 失败时，dcache miss 需要 replay
    s2_forward_wait_replay ||
    s2_dcache_mshr_replay ||
    s2_dcache_array_conflict_replay
  )
  val s2_need_replay = !s2_has_exception && (
    s2_tlb_need_replay ||
    s2_uncache_wait ||
    s2_cache_need_replay ||
    s2_store_conflict
  )

  val s2_replay_case = Mux(s2_tlb_miss, LoadReplayCauses.tlbMiss.U(4.W),
    Mux(s2_uncache_wait, LoadReplayCauses.uncacheWait.U(4.W),
    Mux(s2_store_conflict, LoadReplayCauses.storeLoadConflict.U(4.W),
      Mux(s2_forward_wait_replay, LoadReplayCauses.storeDataWait.U(4.W),
        Mux(s2_dcache_array_conflict_replay, LoadReplayCauses.dataArrayConflict.U(4.W),
          Mux(s2_dcache_mshr_replay, LoadReplayCauses.mshrBackpressure.U(4.W),
            LoadReplayCauses.mshrRefill.U(4.W)))))))

  val s2_stq_ptr = Wire(new stqPtr)
  s2_stq_ptr := s2_req.uop.stq_ptr
  s2_stq_ptr.value := s2_forward_stq_idx
  // The load records the SQ allocation boundary, while forwarding returns a
  // physical slot older than that boundary. A slot at/above the boundary is
  // from the previous wrap (including a full queue with equal indices).
  s2_stq_ptr.flag := s2_req.uop.stq_ptr.flag ^
    (s2_forward_stq_idx >= s2_req.uop.stq_ptr.value)

// 如果 forward 有效且数据就绪，需要根据 mask 合并数据
  val s2_merged_data = VecInit(Seq.fill(8)(0.U(8.W)))

  // s2_dcache_data 是按照8字节进行对齐的
  // forward 是从load 的地址开始计算的
  val offset = s2_req.vaddr(2, 0)
  s2_merged_data := (s2_dcache_data >> (offset << 3)).asTypeOf(s2_merged_data)  // 默认使用 dcache 数据

  
  // Byte masks already encode source hits. Keep the overall hit/coverage
  // reductions on replay control rather than feeding them back into data.
  when (s2_forward_valid && s2_forward_data_ready.asUInt.andR) {
    for (i <- 0 until 8) {
      when (s2_forward_mask_u8(i)) {
        s2_merged_data(i) := s2_forward_data(8*(i+1)-1, 8*i)
      }
    }
  }

  // Full and partial forwarding use the same byte merge. Bytes outside the
  // requested load width are discarded by LoadDataGen in S3.
  val s2_data_raw = s2_merged_data.asUInt
  

  dontTouch(s2_need_replay)
  
  // RAW violation会导致flush，不传递到s3
  // val s2_can_proceed = !s2_raw_violation
  // dontTouch(s2_can_proceed)

  // io.dcache.toDcache.s2_kill := s2_raw_violation || s2_flush
  // S1 may already have read a tag/data row, but a denied PMP access must
  // not produce a load response or allocate an MSHR in DCache S2.
  io.dcache.toDcache.s2_kill := s2_flush || s2_pmp_exception

  dontTouch(io.dcache.fromDcache.s0_ready)
  
  // ========== Stage 2 -> Stage 3 流水线寄存器 ==========

  s3_valid := generatePipeControl(s2_fire, s3_fire, s3_flush)
  // Faults complete locally even when PMA classifies the address as MMIO.
  // Sending them to the uncached buffer would lose the exception and allow
  // a denied access to reach the device once the load becomes ROB head.
  val s3_uncache = RegEnable(s2_uncache && !s2_has_exception && !s2_need_replay, false.B, s2_fire)
  val s3_mmio = RegEnable(s2_mmio && !s2_has_exception, false.B, s2_fire)
  
  val s3_req = RegEnable(s2_req, s2_fire )
  val s3_tlb_miss = RegEnable(s2_tlb_miss, false.B, s2_fire)
  val s3_paddr = RegEnable(s2_paddr, s2_fire )
  val s3_data_raw = RegEnable(s2_data_raw, s2_fire)
  val s3_need_replay = RegEnable(s2_need_replay, s2_fire )
  val s3_has_exception = RegEnable(s2_has_exception, s2_fire )
  val s3_exception_cause = RegEnable(s2_exception_cause, s2_fire)
  val s3_dcache_miss = RegEnable(s2_dcache_miss,false.B,s2_fire)
  val s3_mshr_id = RegEnable(s2_mshr_id,0.U,s2_fire)
  val s3_replay_case = RegEnable(s2_replay_case,0.U.asTypeOf(s2_replay_case),s2_fire)
  val s3_stq_ptr = RegEnable(s2_stq_ptr,0.U.asTypeOf(s2_stq_ptr),s2_fire)

  val s3_wb_needed = !s3_uncache && !s3_need_replay
  val s3_sink_ready =
    Mux(s3_uncache, io.uncache.ready, io.lq.update.ready)
  // Do not overwrite S3 while its normal writeback is blocked. Replay does
  // not need the writeback port, only acceptance of the LQ update.
  s3_ready := !s3_valid || s3_flush ||
    (s3_sink_ready && (!s3_wb_needed || io.writeBack.ready))

  s3_fire := s3_valid &&
             !s3_flush &&
             s3_sink_ready &&
             (!s3_wb_needed || io.writeBack.ready)

  s3_flush := s3_req.uop.rob_ptr.needFlush(io.redirect)

  // Cover loads which have left the early replay checks but are not yet
  // recorded as executed in LQ. Valid is deliberately independent of fire.
  io.rawInFlight.valid := s3_valid && !s3_flush && !s3_tlb_miss &&
    !s3_has_exception && !s3_uncache && !s3_need_replay
  io.rawInFlight.bits.uop := s3_req.uop
  io.rawInFlight.bits.paddr := s3_paddr
  
  // ========== Stage 3: Writeback ==========

  dontTouch(io.writeBack)
  
  // 数据扩展和对齐
  // val s3_data = LoadDataGen(s3_data_raw, s3_req.addr, s3_req.uop.mem_size, s3_req.uop.mem_signed)
  val s3_data = LoadDataGen(s3_data_raw.asUInt, s3_req.vaddr, s3_req.uop.mem_size, s3_req.uop.mem_signed)
  
  // 写回逻辑
  io.writeBack.valid := s3_fire && !s3_need_replay && !s3_uncache
  io.writeBack.bits.uop := s3_req.uop
  io.writeBack.bits.data := Mux(s3_has_exception, s3_exception_cause, s3_data)
  io.writeBack.bits.debug_pc := s3_req.uop.pc


  io.writeBack.bits.redirect <> DontCare

  io.writeBack.bits.robPtr := s3_req.uop.rob_ptr

  io.writeBack.bits.pdest := s3_req.uop.pdst
  io.writeBack.bits.exception := s3_has_exception
  io.writeBack.bits.rfWen := s3_req.uop.dst_rtype =/= RT_X
  io.writeBack.bits.exceptionVec := s3_exception_cause(15, 0)
  io.writeBack.bits.memAddr := s3_req.vaddr
  io.writeBack.bits.isMMIO := s3_mmio
  io.writeBack.bits.sfence := 0.U.asTypeOf(io.writeBack.bits.sfence)

  
  // 更新 LoadQueue（使用Decoupled握手）
  io.lq.update.valid := s3_fire && !s3_uncache
  io.lq.update.bits.lqIdx := s3_req.uop.ldq_ptr.value
  io.lq.update.bits.vaddr := s3_req.vaddr
  io.lq.update.bits.paddr.bits := s3_paddr
  io.lq.update.bits.paddr.valid := !s3_tlb_miss
  io.lq.update.bits.data.valid  := !s3_dcache_miss
  io.lq.update.bits.data.bits  := s3_data
  io.lq.update.bits.success := !s3_need_replay && !s3_has_exception
  io.lq.update.bits.need_replay := s3_need_replay
  io.lq.update.bits.mshr_id := s3_mshr_id
  io.lq.update.bits.replay_case := s3_replay_case
  io.lq.update.bits.stq_ptr := s3_stq_ptr

  if (p(superscalar.perf.PerformanceAnalysisEnabledKey)) {
    import superscalar.perf._
    PerformanceAnalysis.observe("load_attempt", Seq(
      "attempts" -> s0_fire.asUInt,
      "first_issue" -> (s0_fire && !io.replay.valid).asUInt,
      "replay_issue" -> (s0_fire && io.replay.valid).asUInt,
      "s1_fire" -> s1_fire.asUInt, "s2_fire" -> s2_fire.asUInt,
      "s3_fire" -> s3_fire.asUInt,
      "writeback" -> io.writeBack.fire.asUInt,
      "replay_result" -> (s3_fire && s3_need_replay).asUInt,
      "exception_result" -> (s3_fire && !s3_need_replay && s3_has_exception).asUInt,
      "uncache_result" -> (s3_fire && !s3_need_replay && s3_uncache).asUInt,
      "s2_full_forward" -> (s2_fire && s2_forward_success).asUInt,
      "s2_partial_forward" -> (s2_fire && s2_forward_hit && !s2_forward_full_coverage).asUInt,
      "s2_hit_no_forward" -> (s2_fire && !s2_forward_hit && !s2_dcache_miss && !s2_need_replay).asUInt
    ) ++ (0 to 7).map(cause => s"replay_cause_$cause" ->
      (s3_fire && s3_need_replay && s3_replay_case === cause.U).asUInt))
    // Each sample belongs to an S0 attempt. S1/S2 may stall but cannot swap owner.
    val now = RegInit(0.U(32.W))
    now := now + 1.U
    val s1Start = RegEnable(now, s0_fire)
    val s2Start = RegEnable(s1Start, s1_fire)
    val s3Start = RegEnable(s2Start, s2_fire)
    for ((name, valid, start) <- Seq(
      ("s0_s1", s1_fire, s1Start), ("s0_s2", s2_fire, s2Start),
      ("s0_s3", s3_fire, s3Start), ("s0_writeback", io.writeBack.fire, s3Start))) {
      val sample = Wire(Valid(UInt(32.W)))
      sample.valid := valid
      sample.bits := now - start
      PerformanceAnalysis.histogram(s"hist_load_attempt_$name", Seq(sample), PipelinePerformance.latencyBins)
    }
  }

  io.uncache.valid := s3_valid && s3_uncache && !s3_flush && !s3_need_replay
  io.uncache.bits.uop := s3_req.uop
  io.uncache.bits.addr := s3_req.vaddr
  io.uncache.bits.paddr := s3_paddr
  io.uncache.bits.mmio := s3_mmio

  // Stage indices are S0 through S3, with S0 in bit zero.
  io.debug.stageValid := Cat(s3_valid, s2_valid, s1_valid, s0_valid)
  io.debug.stageReady := Cat(s3_ready, s2_ready, s1_ready, s0_ready)
  io.debug.stageVaddr(0) := s0_req.vaddr
  io.debug.stageVaddr(1) := s1_req.vaddr
  io.debug.stageVaddr(2) := s2_req.vaddr
  io.debug.stageVaddr(3) := s3_req.vaddr
  io.debug.stagePaddr(0) := Mux(s0_req.paddr_valid, s0_req.paddr, 0.U)
  io.debug.stagePaddr(1) := s1_paddr
  io.debug.stagePaddr(2) := s2_paddr
  io.debug.stagePaddr(3) := s3_paddr
  io.debug.status := Cat(
    io.uncache.ready,
    io.uncache.valid,
    s3_has_exception,
    s3_uncache,
    s3_need_replay,
    s2_need_replay,
    s2_has_exception,
    s2_tlb_miss,
    s2_dcache_miss,
    s2_forward_wait_replay,
    s2_store_conflict,
    s1_store_conflict,
    io.replay.ready,
    io.replay.valid,
    io.memReq.ready,
    io.memReq.valid
  )
  io.debug.replayCause := s2_replay_case
 
}

/**
 * LoadDataGen - Load 数据生成逻辑
 * 
 * 根据 Load 指令的大小和符号扩展要求，对从内存读取的数据进行处理
 * 
 */
object LoadDataGen {
  def apply(data: UInt, addr: UInt, size: UInt, signed: Bool)(implicit p: Parameters): UInt = {
    // val offset = addr(2, 0)  // 字节偏移
    // val shifted = data >> (offset << 3)  // 右移到最低位
    val shifted = data
    
    val result = MuxLookup(size, 0.U)(Seq(
      0.U -> {  // Byte (LB/LBU)
        val byte = shifted(7, 0)
        Mux(signed, 
          Cat(Fill(56, byte(7)), byte),   // 符号扩展
          Cat(Fill(56, 0.U), byte)        // 零扩展
        )
      },
      1.U -> {  // Half (LH/LHU)
        val half = shifted(15, 0)
        Mux(signed,
          Cat(Fill(48, half(15)), half),  // 符号扩展
          Cat(Fill(48, 0.U), half)        // 零扩展
        )
      },
      2.U -> {  // Word (LW/LWU)
        val word = shifted(31, 0)
        Mux(signed,
          Cat(Fill(32, word(31)), word),  // 符号扩展
          Cat(Fill(32, 0.U), word)        // 零扩展
        )
      },
      3.U -> shifted(63, 0)  // Double (LD)
    ))
    
    result
  }
}

object LoadUnit {
  def apply(params:NonBlockingDCacheParams)(implicit p: Parameters): LoadUnit = {
    Module(new LoadUnit(params))
  }
}
