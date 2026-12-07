package superscalar.lsu

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.backend.BackendParams
import utility._

/**
 * SBuffer
 *
 *
 */

class SbufferEntryState(implicit p: Parameters) extends SSBundle {
  val state_valid = Bool()        // this entry is active
  val state_inflight = Bool()      // sbuffer is trying to write this entry to dcache
  val w_sameblock_inflight = Bool() // same cache block dcache req is inflight

  def isInvalid(): Bool = !state_valid
  def isValid(): Bool = state_valid
  def isActive(): Bool = state_valid && !state_inflight
  def isInflight(): Bool = state_inflight
  def isDcacheReqCandidate(): Bool = state_valid && !state_inflight && !w_sameblock_inflight
}

/**
 * SbufferData - 分离的数据存储模块（SRAM 版本）
 * data 使用 SyncReadMem，同步读；mask 仍用寄存器。
 */
class SBufferData(size: Int, cacheLineBytes: Int, nFwdPorts: Int)(implicit p: Parameters) extends SSModule {
  val sbufferIndexWidth = log2Ceil(size)
  val storageLineBytes = 64
  val cacheLineWords = storageLineBytes / 8
  val offsetWidth = log2Ceil(storageLineBytes)
  val wordsWidth = log2Ceil(cacheLineWords)

  val io = IO(new Bundle {
    // 写入请求（来自 enq）
    val write_req = Flipped(Valid(new Bundle {
      val idx = UInt(sbufferIndexWidth.W)
      val wvec = UInt(size.W)               // 哪个 entry
      val init_mask = Bool()                 // 新 entry 替换旧 mask；merge 则累加
      val mask = UInt((cacheLineBytes/8).W) // 8bit 字节掩码（1 个 64bit store）
      val data = UInt(ssParams.xlen.W) //   64 bit
      val word_offset = UInt(wordsWidth.W)   // 字偏移
      val cache_line_offset = UInt(offsetWidth.W) // 缓存行偏移
      val wline = Bool()                    // 写整行
    }))
    // 清除掩码请求（来自 dcache resp）
    val mask_flush_req = Flipped(Valid(new Bundle {
      val wvec = UInt(size.W)
    }))

    // 掩码输出（供替换/timeout/forward 用）
    val mask_out = Output(Vec(size, Vec(cacheLineBytes, Bool())))

    // Evict 读口：给 DCache 写一整行
    val evict_read = new Bundle {
      val en   = Input(Bool())
      val idx  = Input(UInt(sbufferIndexWidth.W))
      val ready = Output(Bool())
      val data = Output(Vec(cacheLineBytes, UInt(8.W)))
    }

    // Forward 读口：给 LoadUnit 做前递（每端口同时读取 active/inflight 两个候选 entry）
    val fwd_read = Vec(nFwdPorts, new Bundle {
      val active = new Bundle {
        val en   = Input(Bool())
        val idx  = Input(UInt(sbufferIndexWidth.W))
        val ready = Output(Bool())
        val data = Output(Vec(cacheLineBytes, UInt(8.W)))
      }
      val inflight = new Bundle {
        val en   = Input(Bool())
        val idx  = Input(UInt(sbufferIndexWidth.W))
        val ready = Output(Bool())
        val data = Output(Vec(cacheLineBytes, UInt(8.W)))
      }
    })
  })

  // 两份 SRAM：一个给 DCache 写出，一个给 forward（forward 读口用多份复制）
  val data_evict = SyncReadMem(size, Vec(storageLineBytes, UInt(8.W)))
  val data_fwd_active   = Seq.fill(nFwdPorts)(SyncReadMem(size, Vec(storageLineBytes, UInt(8.W))))
  val data_fwd_inflight = Seq.fill(nFwdPorts)(SyncReadMem(size, Vec(storageLineBytes, UInt(8.W))))

  // 掩码仍然用寄存器
  val mask = RegInit(VecInit(Seq.fill(size)(
    VecInit(Seq.fill(storageLineBytes)(false.B))
  )))

  // Keep mask metadata aligned with the registered physical SRAM write.
  // A response clear is staged too, avoiding a wide response-to-mask fanout.
  val write_enable = RegNext(io.write_req.valid, false.B)
  val write_idx = RegEnable(io.write_req.bits.idx, io.write_req.valid)
  val write_init_mask = RegEnable(io.write_req.bits.init_mask, io.write_req.valid)
  val write_data = RegEnable(io.write_req.bits.data, io.write_req.valid)
  val write_offset = RegEnable(io.write_req.bits.cache_line_offset, io.write_req.valid)
  val mask_flush_enable = RegNext(io.mask_flush_req.valid, false.B)
  val mask_flush_wvec = RegEnable(io.mask_flush_req.bits.wvec, io.mask_flush_req.valid)

  // Decode before the register so the physical SRAM WEB/BWEB paths contain
  // only registered byte enables. Sampling invalid payloads has no effect
  // because writeEnable qualifies the following cycle's memory operation.
  val next_write_byte_mask = WireInit(VecInit(Seq.fill(storageLineBytes)(false.B)))
  for (byte <- 0 until 8) {
    when (io.write_req.bits.mask(byte)) {
      next_write_byte_mask(io.write_req.bits.cache_line_offset + byte.U) := true.B
    }
  }
  val write_byte_mask = RegNext(next_write_byte_mask)

  val store_data_bytes = Wire(Vec(cacheLineBytes / 8, UInt(8.W)))
  for (b <- 0 until cacheLineBytes / 8) {
    store_data_bytes(b) := write_data(8 * (b + 1) - 1, 8 * b)
  }
  val rw_mask_bytes = write_byte_mask
  val line_bytes = WireInit(VecInit(Seq.fill(storageLineBytes)(0.U(8.W))))
  for (byte <- 0 until 8) {
    line_bytes(write_offset + byte.U) := store_data_bytes(byte)
  }

  // Inferred masked readWrite ports also reduce the byte mask into wmode.
  // The byte enables feeding that reduction are already registered.
  val rw_data = line_bytes
  val rw_mask = rw_mask_bytes
  // Accept one write each cycle, including while the previous write drains.
  // Reads wait for both the incoming and the registered write to clear.
  val read_enable = !io.write_req.valid && !write_enable

  io.evict_read.ready := read_enable
  val evict_read_enable = io.evict_read.en && io.evict_read.ready
  val evict_data = data_evict.readWrite(
    Mux(write_enable, write_idx, io.evict_read.idx),
    rw_data,
    rw_mask,
    write_enable || evict_read_enable,
    write_enable
  )
  io.evict_read.data := evict_data

  for (p <- 0 until nFwdPorts) {
    // Forward ports can perform speculative reads while an incoming write
    // queues for the next cycle. SBuffer suppresses request acceptance on
    // enq.valid, before the enqueue CAM/ready logic, to avoid a ready loop.
    io.fwd_read(p).active.ready := !write_enable
    io.fwd_read(p).inflight.ready := !write_enable
    val active_read_enable = io.fwd_read(p).active.en && io.fwd_read(p).active.ready
    val inflight_read_enable = io.fwd_read(p).inflight.en && io.fwd_read(p).inflight.ready
    val fwd_active_data = data_fwd_active(p).readWrite(
      Mux(write_enable, write_idx, io.fwd_read(p).active.idx),
      rw_data,
      rw_mask,
      write_enable || active_read_enable,
      write_enable
    )
    val fwd_inflight_data = data_fwd_inflight(p).readWrite(
      Mux(write_enable, write_idx, io.fwd_read(p).inflight.idx),
      rw_data,
      rw_mask,
      write_enable || inflight_read_enable,
      write_enable
    )
    io.fwd_read(p).active.data := fwd_active_data
    io.fwd_read(p).inflight.data := fwd_inflight_data
  }

  when (io.write_req.valid) {
    assert(PopCount(io.write_req.bits.wvec) === 1.U,
      "SBuffer data write request must select exactly one entry")
  }

  for (line <- 0 until size) {
    val write_this_line = write_enable && write_idx === line.U
    val clear_this_line = mask_flush_enable && mask_flush_wvec(line)
    for (b <- 0 until storageLineBytes) {
      when (clear_this_line) {
        mask(line)(b) := false.B
      }
      when (write_this_line) {
        when (write_init_mask) {
          mask(line)(b) := rw_mask_bytes(b)
        } .elsewhen (rw_mask_bytes(b)) {
          mask(line)(b) := true.B
        }
      }
    }
  }

  io.mask_out := mask
}

class SBuffer(size: Int, cacheLineBytes: Int)(implicit p: Parameters) extends SSModule {
  override lazy val ssParams = p(SSCoreParamsKey)
  private val backendParams = BackendParams()
  private val dcacheParams = superscalar.lsu.dcache.NonBlockingDCacheParams()
  private val nFwdPorts = backendParams.numLsuExu
  val sbufferIndexWidth = log2Ceil(size)
  val storageLineBytes = 64
  val cacheLineWords = storageLineBytes / 8
  val offsetWidth = log2Ceil(storageLineBytes)
  val wordsWidth = log2Ceil(cacheLineWords)
  val pTagWidth = pAddrBits - offsetWidth
  val vTagWidth = ssParams.vaddrBitsExtended - offsetWidth
  val evictCycles = 1 << 20
  // Replay/backoff parameters (store miss alloc blocked / WBQ blocked)
  val replayBackoffCycles = 16
  val io = IO(new Bundle {
    // 输入：来自 StoreQueue 的 Store（单条 store 请求）
    val enq = Flipped(Decoupled(new SBufferEnqReq))

    // 输出：写入 DCache
    val dcache = Decoupled(new DCacheStoreReq)

    // DCache响应（简化：假设只有一个响应端口）
    val dcache_resp = Flipped(Valid(new Bundle {
      val id = UInt(sbufferIndexWidth.W)
      val hit = Bool()
      val refill_success = Bool()
      val replay = Bool()
    }))

    // Store-to-Load 前递接口（多端口）
    val forward = Vec(nFwdPorts, new StoreForwardIO)

    // flush 信号（FENCE、原子指令等）
    val flush = Input(Bool())

    // 空标志
    val empty = Output(Bool())
    val debug_snapshot = Input(Bool())
    val debug = Output(new SBufferDebugSignals(size))
  })

  // 数据模块
  val data_module = Module(new SBufferData(size, cacheLineBytes, nFwdPorts))
  data_module.io.write_req := DontCare
  data_module.io.mask_flush_req := DontCare
  for (p <- 0 until nFwdPorts) {
    data_module.io.fwd_read(p).active.en := false.B
    data_module.io.fwd_read(p).active.idx := 0.U
    data_module.io.fwd_read(p).inflight.en := false.B
    data_module.io.fwd_read(p).inflight.idx := 0.U
  }

  // SBuffer 元数据
  val ptag = Reg(Vec(size, UInt(pTagWidth.W)))
  val vtag = Reg(Vec(size, UInt(vTagWidth.W)))
  val state_vec = RegInit(VecInit(Seq.fill(size)(0.U.asTypeOf(new SbufferEntryState))))
  val coh_count = RegInit(VecInit(Seq.fill(size)(0.U(log2Ceil(evictCycles+1).W))))
  val replace_start_idx = RegInit(0.U(sbufferIndexWidth.W))
  val wait_inflight_mask = Reg(Vec(size, UInt(size.W)))

  // replay handling
  val w_timeout = RegInit(VecInit(Seq.fill(size)(false.B)))
  val replay_backoff = RegInit(VecInit(Seq.fill(size)(0.U(log2Ceil(replayBackoffCycles + 1).W))))
  val missq_replay_count = RegInit(VecInit(Seq.fill(size)(0.U(8.W))))
  val replay_ready_mask = VecInit((0 until size).map(i =>
    w_timeout(i) && state_vec(i).state_valid && state_vec(i).state_inflight &&
      !state_vec(i).w_sameblock_inflight && (replay_backoff(i) === 0.U) &&
      !(io.dcache_resp.valid && io.dcache_resp.bits.id === i.U)
  ))

  val mask = data_module.io.mask_out
  val dcache_resp_success = io.dcache_resp.valid &&
    !io.dcache_resp.bits.replay &&
    (io.dcache_resp.bits.hit || io.dcache_resp.bits.refill_success)
  // Release younger same-block entries after the completion is registered.
  // The completed entry itself is retired immediately by the response logic.
  val completed_valid = RegNext(dcache_resp_success, false.B)
  val completed_idx = RegNext(io.dcache_resp.bits.id)

  // ========== 状态机 ==========
  val x_idle :: x_replace :: x_drain_all :: Nil = Enum(3)
  def needDrain(state: UInt): Bool = state(1)
  val sbuffer_state = RegInit(x_idle)

  // ========== 辅助函数 ==========
  def getPTag(pa: UInt): UInt = pa(pAddrBits - 1, offsetWidth)
  def getVTag(va: UInt): UInt = va(ssParams.vaddrBitsExtended - 1, offsetWidth)
  def getAddr(ptag: UInt): UInt = Cat(ptag, 0.U(offsetWidth.W))
  def getAliasFromVTag(tag: UInt): UInt =
    if (dcacheParams.aliasBits > 0) {
      tag(dcacheParams.untagBits - offsetWidth - 1, dcacheParams.pageOffsetBits - offsetWidth)
    } else {
      0.U(1.W)
    }
  def getAlias(va: UInt): UInt =
    if (dcacheParams.aliasBits > 0) {
      va(dcacheParams.untagBits - 1, dcacheParams.pageOffsetBits)
    } else {
      0.U(1.W)
    }
  def getWordOffset(pa: UInt): UInt = pa(offsetWidth-1, 3)
  def getCacheLineOffset(pa: UInt): UInt = pa(5, 0)
  def getCacheLineOffset_align8(pa: UInt): UInt = pa(5, 3) << 3

  // ========== 替换算法（简化版：使用优先级编码） ==========
  // 对于全相联缓存：
  //   1) 有 invalid 时，优先使用 invalid entry（不向 DCache 发请求）
  //   2) 当没有 invalid 时，必须在「可作为 DCache 请求候选」的 entry 中按年龄选择最老的
  val access_idx = Wire(Vec(2, Valid(UInt(sbufferIndexWidth.W))))
  access_idx(0) := DontCare
  access_idx(1) := DontCare

  // Replayed entries remain inflight and use the registered replay selector.
  // Keep the backoff comparison out of the normal age/replacement tree.
  val candidate_vec = VecInit(state_vec.map(_.isDcacheReqCandidate()))

  // 优先选择无效的 entry
  val invalid_vec = VecInit(state_vec.map(s => s.isInvalid()))
  val has_invalid = invalid_vec.asUInt.orR
  val invalid_idx = PriorityEncoder(invalid_vec)

  // Round-robin replacement keeps fairness without putting the wide age
  // counters on the eviction-index register path.
  val candidate_has = candidate_vec.asUInt.orR
  val rr_candidates = VecInit((0 until size).map(i =>
    candidate_vec(i) && (i.U(sbufferIndexWidth.W) >= replace_start_idx)
  ))
  val rr_has_candidate_after_start = rr_candidates.asUInt.orR
  val rr_pick_vec = Mux(rr_has_candidate_after_start, rr_candidates, candidate_vec)
  val rr_idx = PriorityEncoder(rr_pick_vec)
  val replace_idx = Mux(has_invalid, invalid_idx,
    Mux(candidate_has, rr_idx, 0.U))

  val replace_algo_not_dcache_candidate = !candidate_vec(replace_idx)

  // 只有在「存在候选且没有 invalid」时，才强制要求 replaceIdx 必须是候选
  assert(!(candidate_has && !has_invalid && replace_algo_not_dcache_candidate),
    "we have way to select, but replace algo selects invalid way")

  // ========== 超时检测 ==========
  val coh_time_out_mask = VecInit((0 until size).map(i =>
    coh_count(i)(log2Ceil(evictCycles+1) - 1) && state_vec(i).isActive()
  ))
  val coh_time_out_candidates = VecInit((0 until size).map(i =>
    coh_time_out_mask(i) && candidate_vec(i)
  ))
  val (coh_time_out_idx, coh_has_time_out) = PriorityEncoderWithFlag(coh_time_out_candidates)
  val coh_time_out_oh = PriorityEncoderOH(coh_time_out_candidates)

  // ========== 入队逻辑 ==========
  val active_mask = VecInit(state_vec.map(s => s.isActive()))
  val valid_mask = VecInit(state_vec.map(s => s.isValid()))
  val invalid_mask = VecInit(state_vec.map(s => s.isInvalid()))

  val enq_v_tag = getVTag(io.enq.bits.vaddr)
  val enq_p_tag = getPTag(io.enq.bits.paddr)
  val enq_alias = getAlias(io.enq.bits.vaddr)

  // 查找是否有相同 cache 块的 entry（合并）
  val merge_mask = VecInit((0 until size).map(i =>
    enq_p_tag === ptag(i) &&
      enq_alias === getAliasFromVTag(vtag(i)) &&
      active_mask(i)
  ))
  val can_merge = merge_mask.asUInt.orR
  val merge_idx = PriorityEncoder(merge_mask)
  val alias_conflict = VecInit((0 until size).map(i =>
    enq_p_tag === ptag(i) &&
      enq_alias =/= getAliasFromVTag(vtag(i)) &&
      valid_mask(i)
  )).asUInt.orR

  // 查找空闲 entry（插入）
  val has_free = invalid_mask.asUInt.orR
  val free_idx = PriorityEncoder(invalid_mask)
  val free_oh = PriorityEncoderOH(invalid_mask.asUInt)

  // 选择目标 entry
  val target_idx = Mux(can_merge, merge_idx, free_idx)
  // val canEnqueue = !aliasConflict && (canMerge || (hasFree && sbuffer_state =/= x_drain_all))
  val can_enqueue = !alias_conflict && (can_merge || (has_free))

  io.enq.ready := can_enqueue

  // 写入数据模块：单条 64bit store 由 SbufferData 负责累积到整行
  val enq_word_offset = getWordOffset(io.enq.bits.paddr)
  val enq_cache_line_offset = getCacheLineOffset(io.enq.bits.paddr)
  data_module.io.write_req.valid := io.enq.fire
  data_module.io.write_req.bits.idx := target_idx
  data_module.io.write_req.bits.wvec := UIntToOH(target_idx)
  data_module.io.write_req.bits.init_mask := !can_merge
  data_module.io.write_req.bits.mask := io.enq.bits.mask
  data_module.io.write_req.bits.data := io.enq.bits.data
  data_module.io.write_req.bits.word_offset := enq_word_offset
  data_module.io.write_req.bits.cache_line_offset := enq_cache_line_offset
  data_module.io.write_req.bits.wline := false.B

  // A newly allocated row is selected only by the free-entry one-hot mask.
  // Keep the merge/free index mux out of its metadata write enables.
  val same_block_inflight_mask = genSameBlockInflightMask(enq_p_tag)
  when (io.enq.fire) {
    when (can_merge) {
      // 合并到现有 entry
      coh_count(target_idx) := 0.U
    }

    access_idx(0).valid := true.B
    access_idx(0).bits := target_idx
  }
  for (i <- 0 until size) {
    // An invalid row has no owner. Sample dependency metadata independently
    // of enqueue ready/fire; on allocation this captures the same pre-edge
    // inflight set as the new tags, without the CAM/handshake enable chain.
    when (invalid_mask(i)) {
      state_vec(i).w_sameblock_inflight := same_block_inflight_mask.orR
      wait_inflight_mask(i) := same_block_inflight_mask
    }
    when (io.enq.fire && !can_merge && free_oh(i)) {
      state_vec(i).state_valid := true.B
      coh_count(i) := 0.U
      ptag(i) := enq_p_tag
      vtag(i) := enq_v_tag
    }
  }

  // ========== 替换逻辑 ==========
  val occupancy = PopCount(active_mask)
  val threshold = (size * 3 / 4).U
  // Committed stores must eventually reach DCache even when the buffer is lightly occupied.
  // Limiting writeout to "almost full / timeout" can leave a single store stuck forever.
  val do_eviction = candidate_has || RegNext(occupancy >= threshold ||
                           PopCount(valid_mask) === size.U)

  // activeMask 会去掉那些向dcache 发送数据的
  dontTouch(occupancy)
  dontTouch(active_mask)
  dontTouch(valid_mask)

  val drain_idx = PriorityEncoder(active_mask)
  val (replay_timeout_idx_gen, replay_timeout_has_gen) = PriorityEncoderWithFlag(replay_ready_mask)
  val replay_timeout_valid = RegNext(replay_timeout_has_gen, false.B)
  val replay_timeout_idx = RegEnable(replay_timeout_idx_gen, replay_timeout_has_gen)
  // A preselection may outlive a launch or DCache response. Recheck ownership
  // without bringing the backoff zero comparison back into the SRAM cycle.
  val replay_timeout_has = replay_timeout_valid &&
    w_timeout(replay_timeout_idx) && state_vec(replay_timeout_idx).state_valid &&
    state_vec(replay_timeout_idx).state_inflight &&
    !state_vec(replay_timeout_idx).w_sameblock_inflight &&
    !(io.dcache_resp.valid && io.dcache_resp.bits.id === replay_timeout_idx)

  dontTouch(drain_idx)

  val ordinary_eviction_idx = Mux(
    needDrain(sbuffer_state),
    drain_idx,
    Mux(coh_has_time_out, coh_time_out_idx, replace_idx)
  )
  val ordinary_eviction_valid = Mux(
    needDrain(sbuffer_state),
    candidate_vec(drain_idx),
    Mux(coh_has_time_out, true.B, !has_invalid && candidate_has)
  )
  val sbuffer_out_s0_select_idx = Mux(replay_timeout_has, replay_timeout_idx, ordinary_eviction_idx)
  val sbuffer_out_s0_select_valid = replay_timeout_has || ordinary_eviction_valid

  assert(!(candidate_vec(sbuffer_out_s0_select_idx) &&
    !noSameBlockInflight(sbuffer_out_s0_select_idx)))

  // Preselect all eviction sources before the SRAM cycle. The SRAM address
  // and enable then depend on registered state, not the age/eligibility tree.
  val sbuffer_out_s0_eviction_idx = RegEnable(
    sbuffer_out_s0_select_idx,
    sbuffer_out_s0_select_valid
  )
  val sbuffer_out_s0_valid = RegInit(false.B)

  // S1: 挂起一个正在等待发送的 entry，配合同步读 SRAM
  val s1_valid = RegInit(false.B)
  val s1_idx   = Reg(UInt(sbufferIndexWidth.W))


  // Launch marks the selected entry inflight before S1 becomes visible.
  // Enqueue merges only into active entries, so it cannot modify this row.
  when (s1_valid) {
    assert(state_vec(s1_idx).isInflight(),
      "SBuffer S1 row must remain inflight and unavailable for merging")
  }

  val sbuffer_out_s0_response_kill = io.dcache_resp.valid &&
    (io.dcache_resp.bits.id === sbuffer_out_s0_eviction_idx)
  // A write owns the single-port SRAM and deasserts evictRead.ready.
  val sbuffer_out_s0_launch = sbuffer_out_s0_valid &&
    !sbuffer_out_s0_response_kill && !s1_valid
  val sbuffer_out_s0_read_fire = sbuffer_out_s0_launch && data_module.io.evict_read.ready

  val advance_replace = RegNext(
    sbuffer_out_s0_read_fire && !w_timeout(sbuffer_out_s0_eviction_idx), false.B)
  val launched_replace_idx = RegNext(sbuffer_out_s0_eviction_idx)
  when (advance_replace) {
    replace_start_idx := Mux(
      launched_replace_idx === (size - 1).U,
      0.U,
      launched_replace_idx + 1.U
    )
  }

  // The selector sees pre-edge state on a launch cycle. Clear the parked
  // selection after any launch; the next cycle selects from updated state.
  sbuffer_out_s0_valid := sbuffer_out_s0_select_valid && !sbuffer_out_s0_read_fire

  // SRAM address is the registered preselection; enable qualifies the read.
  data_module.io.evict_read.idx := sbuffer_out_s0_eviction_idx
  data_module.io.evict_read.en := sbuffer_out_s0_read_fire

  // 驱动 SRAM evict 读口（同步读：下一拍 data 生效）
  when (sbuffer_out_s0_read_fire) {
    state_vec(sbuffer_out_s0_eviction_idx).state_inflight := true.B
    w_timeout(sbuffer_out_s0_eviction_idx) := false.B
    s1_valid := true.B
    s1_idx   := sbuffer_out_s0_eviction_idx
  }

  val s1_data = DataHoldBypass(Cat(data_module.io.evict_read.data.reverse), RegNext(sbuffer_out_s0_read_fire))
  val s1_mask = DataHoldBypass(Cat(mask(s1_idx).reverse), RegNext(sbuffer_out_s0_read_fire))


  // DCache 写请求（S1 阶段）
  io.dcache.valid := s1_valid
  io.dcache.bits.vaddr := getAddr(vtag(s1_idx))
  io.dcache.bits.paddr := getAddr(ptag(s1_idx))
  io.dcache.bits.data := s1_data
  io.dcache.bits.mask := s1_mask
  io.dcache.bits.id := s1_idx


  val sbuffer_out_s1_fire = io.dcache.fire

  when (sbuffer_out_s1_fire) {
    access_idx(1).valid := true.B
    access_idx(1).bits := s1_idx
    s1_valid := false.B
  }

  // DCache响应处理：区分 hit / miss_success / replay
  data_module.io.mask_flush_req.valid := false.B
  data_module.io.mask_flush_req.bits.wvec := 0.U

    when (io.dcache_resp.valid) {
      val resp_id = io.dcache_resp.bits.id
      val resp_hit = io.dcache_resp.bits.hit
      val resp_refill_success = io.dcache_resp.bits.refill_success
      val resp_replay = io.dcache_resp.bits.replay

      when (resp_replay) {
        state_vec(resp_id).state_inflight := true.B
        w_timeout(resp_id) := true.B
        replay_backoff(resp_id) := (replayBackoffCycles - 1).U
      missq_replay_count(resp_id) := 0.U
    } .elsewhen (resp_hit || resp_refill_success) {
      state_vec(resp_id).state_inflight := false.B
      state_vec(resp_id).w_sameblock_inflight := false.B
      wait_inflight_mask(resp_id) := 0.U
      state_vec(resp_id).state_valid := false.B
      data_module.io.mask_flush_req.valid := true.B
      data_module.io.mask_flush_req.bits.wvec := UIntToOH(resp_id)
      w_timeout(resp_id) := false.B
      replay_backoff(resp_id) := 0.U
      missq_replay_count(resp_id) := 0.U


    } .otherwise {

    }
  }

  val completed_oh = UIntToOH(completed_idx, size)
  for (i <- 0 until size) {
    val wait_mask_hit = (wait_inflight_mask(i) & completed_oh).orR
    val next_wait_mask = wait_inflight_mask(i) & ~completed_oh
    when (completed_valid && state_vec(i).w_sameblock_inflight &&
      state_vec(i).state_valid && wait_mask_hit) {
      wait_inflight_mask(i) := next_wait_mask
      state_vec(i).w_sameblock_inflight := next_wait_mask.orR
    }
  }

  // Replay backoff timer; retain the expiry count for debug snapshots.
  for (i <- 0 until size) {
    when (w_timeout(i) && state_vec(i).state_valid && state_vec(i).state_inflight && (replay_backoff(i) =/= 0.U)) {
      replay_backoff(i) := replay_backoff(i) - 1.U
      when (replay_backoff(i) === 1.U) {
        // Keep the entry logically inflight to preserve same-block ordering
        // and forward uniqueness; the registered replay selector will retry
        // the entry once the backoff expires.
        missq_replay_count(i) := Mux(missq_replay_count(i) === "hFF".U, missq_replay_count(i), missq_replay_count(i) + 1.U)
      }
    }
  }

  // ========== 状态机更新 ==========
  val sbuffer_empty = invalid_mask.asUInt.andR
  val empty = sbuffer_empty && !io.enq.valid

  io.empty := RegNext(empty)

  val debug_control = Wire(Vec(12, Bool()))
  debug_control(0) := io.enq.valid
  debug_control(1) := io.enq.ready
  debug_control(2) := io.dcache.valid
  debug_control(3) := io.dcache.ready
  debug_control(4) := io.dcache_resp.valid
  debug_control(5) := io.dcache_resp.bits.replay
  debug_control(6) := io.dcache_resp.bits.hit
  debug_control(7) := io.dcache_resp.bits.refill_success
  debug_control(8) := sbuffer_out_s0_read_fire
  debug_control(9) := sbuffer_out_s1_fire
  debug_control(10) := io.empty
  debug_control(11) := io.flush
  io.debug.state := sbuffer_state
  io.debug.entry_valid := VecInit(state_vec.map(_.state_valid)).asUInt
  io.debug.entry_inflight := VecInit(state_vec.map(_.state_inflight)).asUInt
  io.debug.entry_same_block := VecInit(state_vec.map(_.w_sameblock_inflight)).asUInt
  io.debug.control := debug_control.asUInt
  io.debug.enq_paddr := io.enq.bits.paddr
  io.debug.enq_data := io.enq.bits.data
  io.debug.enq_mask := io.enq.bits.mask
  io.debug.dcache_paddr := io.dcache.bits.paddr
  io.debug.dcache_id := io.dcache.bits.id
  io.debug.response_id := io.dcache_resp.bits.id

  when (io.debug_snapshot) {
    printf(
      p"  SBuffer empty=${io.empty} state=${sbuffer_state} " +
      p"validMask=0x${Hexadecimal(VecInit(state_vec.map(_.state_valid)).asUInt)} " +
      p"inflightMask=0x${Hexadecimal(VecInit(state_vec.map(_.state_inflight)).asUInt)}\n"
    )
    for (i <- 0 until size) {
      when (state_vec(i).state_valid) {
        printf(
          p"  SB[$i] inflight=${state_vec(i).state_inflight} sameblk=${state_vec(i).w_sameblock_inflight} " +
          p"coh=${coh_count(i)} replayCnt=${missq_replay_count(i)} " +
          p"ptag=0x${Hexadecimal(ptag(i))} vtag=0x${Hexadecimal(vtag(i))} " +
          p"waitMask=0x${Hexadecimal(wait_inflight_mask(i))}\n"
        )
      }
    }
  }

  switch (sbuffer_state) {
    is (x_idle) {
      when (io.flush) {
        sbuffer_state := x_drain_all
      } .elsewhen (do_eviction) {
        sbuffer_state := x_replace
      }
    }
    is (x_replace) {
      when (io.flush) {
        sbuffer_state := x_drain_all
      } .elsewhen (!do_eviction) {
        sbuffer_state := x_idle
      }
    }
    is (x_drain_all) {
      when (empty) {
        sbuffer_state := x_idle
      }
    }
  }

  // ========== Store-to-Load 前递逻辑（多端口 + SRAM 同步读） ==========
  // A CAM preselection is reusable only if no ownership/tag update occurred
  // at the preceding edge. Reads already wait for queued physical writes.
  val forward_cam_changed = RegNext(
    io.enq.fire || io.dcache_resp.valid || sbuffer_out_s0_read_fire,
    true.B
  )
  // Keep the reason counters at the responder boundary.  `req.valid` cannot
  // be used here because LoadUnit asserts it only after this ready path has
  // succeeded; probeValid remains high while S1 is actually held.
  val forward_probe_blocked = Wire(Vec(nFwdPorts, Bool()))
  val forward_probe_lookup_invalid = Wire(Vec(nFwdPorts, Bool()))
  val forward_probe_cam_changed = Wire(Vec(nFwdPorts, Bool()))
  val forward_probe_lookup_start = Wire(Vec(nFwdPorts, Bool()))
  val forward_probe_enq = Wire(Vec(nFwdPorts, Bool()))
  val forward_probe_active_read = Wire(Vec(nFwdPorts, Bool()))
  val forward_probe_inflight_read = Wire(Vec(nFwdPorts, Bool()))
  val forward_probe_other = Wire(Vec(nFwdPorts, Bool()))
  for (p <- 0 until nFwdPorts) {
    val forward_paddr = io.forward(p).req.bits.paddr
    val forward_vaddr = io.forward(p).req.bits.vaddr
    val forward_size  = io.forward(p).req.bits.size

    val forward_p_tag = getPTag(forward_paddr)
    val forward_v_tag = getVTag(forward_vaddr)

    dontTouch(forward_p_tag)
    dontTouch(forward_v_tag)

    val virtual_tag_matches = VecInit((0 until size).map(i =>
      vtag(i) === forward_v_tag
    ))
    // Resolve the line CAM before accepting the request. The producer may
    // present bits before valid (LoadUnit valid depends on the joined ready),
    // so precompute continuously. lookupStart identifies the first S1 cycle;
    // the following cycle uses its registered CAM without a late address
    // comparison on the ready path.
    val active_forward_read_vec = VecInit((0 until size).map(i =>
      active_mask(i) && ptag(i) === forward_p_tag
    ))
    val inflight_forward_read_vec = VecInit((0 until size).map(i =>
      state_vec(i).isInflight() && ptag(i) === forward_p_tag
    ))
    assert(PopCount(active_forward_read_vec) <= 1.U,
      "active forward cache-line candidate should be unique")
    assert(PopCount(inflight_forward_read_vec) <= 1.U,
      "inflight forward cache-line candidate should be unique")
    // Register physical and virtual comparisons in parallel. Join them in
    // the mask-select cycle, so late translated PADDR does not also traverse
    // virtual-tag/state qualification before reaching the lookup registers.
    val lookup_active_read_vec = RegNext(active_forward_read_vec)
    val lookup_inflight_read_vec = RegNext(inflight_forward_read_vec)
    val lookup_virtual_tag_matches = RegNext(virtual_tag_matches)
    val lookup_active_mask_vec = VecInit((0 until size).map(i =>
      lookup_active_read_vec(i) && lookup_virtual_tag_matches(i)))
    val lookup_inflight_mask_vec = VecInit((0 until size).map(i =>
      lookup_inflight_read_vec(i) && lookup_virtual_tag_matches(i)))
    val active_forward_read_idx = RegNext(OHToUInt(active_forward_read_vec.asUInt))
    val inflight_forward_read_idx = RegNext(OHToUInt(inflight_forward_read_vec.asUInt))
    val lookup_p_tag = RegNext(forward_p_tag)
    val lookup_v_tag = RegNext(forward_v_tag)
    val lookup_valid = RegNext(true.B, false.B)
    val lookup_matches = lookup_valid && !forward_cam_changed && !io.forward(p).lookup_start
    val active_forward_mask_selected = Mux1H(lookup_active_mask_vec,
      (0 until size).map(i => mask(i).asUInt))
    val inflight_forward_mask_selected = Mux1H(lookup_inflight_mask_vec,
      (0 until size).map(i => mask(i).asUInt))

    // SBufferData gives writes priority on its single RW ports.
    io.forward(p).req.ready := lookup_matches && !io.enq.valid && data_module.io.fwd_read(p).active.ready &&
      data_module.io.fwd_read(p).inflight.ready
    forward_probe_blocked(p) := io.forward(p).probe_valid && !io.forward(p).req.ready
    // Priority makes this a disjoint attribution of the ready expression.
    forward_probe_lookup_invalid(p) := io.forward(p).probe_valid && !lookup_valid
    forward_probe_cam_changed(p) := io.forward(p).probe_valid && lookup_valid && forward_cam_changed
    forward_probe_lookup_start(p) := io.forward(p).probe_valid && lookup_valid &&
      !forward_cam_changed && io.forward(p).lookup_start
    forward_probe_enq(p) := io.forward(p).probe_valid && lookup_matches && io.enq.valid
    forward_probe_active_read(p) := io.forward(p).probe_valid && lookup_matches &&
      !io.enq.valid && !data_module.io.fwd_read(p).active.ready
    forward_probe_inflight_read(p) := io.forward(p).probe_valid && lookup_matches &&
      !io.enq.valid && data_module.io.fwd_read(p).active.ready &&
      !data_module.io.fwd_read(p).inflight.ready
    forward_probe_other(p) := forward_probe_blocked(p) &&
      !forward_probe_lookup_invalid(p) && !forward_probe_cam_changed(p) &&
      !forward_probe_lookup_start(p) && !forward_probe_enq(p) &&
      !forward_probe_active_read(p) && !forward_probe_inflight_read(p)
    val f0_fire = io.forward(p).req.fire
    when (f0_fire) {
      assert(lookup_p_tag === forward_p_tag && lookup_v_tag === forward_v_tag,
        "SBuffer forwarding address changed without a lookupStart cycle")
    }

    // Select and clip the byte masks before the existing F1 edge. The SRAM
    // data arrives in F1; its byte-source controls must not repeat a 64-byte
    // mask selection followed by hit reduction in that response cycle.
    val expected_forward_mask = MuxLookup(forward_size, 0.U(8.W))(Seq(
      0.U -> "h01".U(8.W),
      1.U -> "h03".U(8.W),
      2.U -> "h0f".U(8.W),
      3.U -> "hff".U(8.W)
    ))
    val active_forward_window =
      (active_forward_mask_selected >> forward_paddr(offsetWidth - 1, 0))(7, 0) & expected_forward_mask
    val inflight_forward_window =
      (inflight_forward_mask_selected >> forward_paddr(offsetWidth - 1, 0))(7, 0) & expected_forward_mask

    // Response latency remains one cycle after req.fire.
    val f1_valid = RegNext(f0_fire, init = false.B)
    val f1_paddr = RegNext(forward_paddr)
    val active_forward_mask_snapshot = RegNext(active_forward_window)
    val inflight_forward_mask_snapshot = RegNext(inflight_forward_window)
    val f1_hit = RegNext((active_forward_window | inflight_forward_window).orR)

    dontTouch(f0_fire)
    // 发起同步读：active / inflight 两个候选各读一路
    data_module.io.fwd_read(p).active.en := active_mask.asUInt.orR
    data_module.io.fwd_read(p).active.idx := active_forward_read_idx
    data_module.io.fwd_read(p).inflight.en :=
      VecInit(state_vec.map(_.isInflight())).asUInt.orR
    data_module.io.fwd_read(p).inflight.idx := inflight_forward_read_idx

    val fwd_active_line_bytes = data_module.io.fwd_read(p).active.data
    val fwd_inflight_line_bytes = data_module.io.fwd_read(p).inflight.data

    dontTouch(fwd_active_line_bytes)
    dontTouch(fwd_inflight_line_bytes)


    // 组装返回数据（F1）
    val offset = f1_paddr(offsetWidth-1, 0)
    val forward_data_bytes = Wire(Vec(8, UInt(8.W)))
    val forward_mask_bytes = Wire(Vec(8, Bool()))  // 标记哪些字节实际从 store 中获取
    val forward_ready_bytes = Wire(Vec(8, Bool()))
    dontTouch(forward_mask_bytes)
    dontTouch(forward_data_bytes)
    dontTouch(forward_ready_bytes)
    for (i <- 0 until 8) {
      val byte_idx = offset + i.U
      val active_byte_covered = active_forward_mask_snapshot(i)
      val inflight_byte_covered = inflight_forward_mask_snapshot(i)
      forward_mask_bytes(i) := active_byte_covered || inflight_byte_covered
      forward_ready_bytes(i) := true.B

      when (active_byte_covered) {
        forward_data_bytes(i) := fwd_active_line_bytes(byte_idx)
      } .elsewhen (inflight_byte_covered) {
        forward_data_bytes(i) := fwd_inflight_line_bytes(byte_idx)
      } .otherwise {
        forward_data_bytes(i) := 0.U
      }
    }

    val forward_data = Cat(forward_data_bytes.reverse)
    val forward_mask = forward_mask_bytes.asUInt

    io.forward(p).resp.valid := f1_valid
    io.forward(p).resp.bits.hit := f1_hit
    io.forward(p).resp.bits.data_ready := forward_ready_bytes
    io.forward(p).resp.bits.data := forward_data
    io.forward(p).resp.bits.mask := forward_mask
    io.forward(p).resp.bits.stq_idx := 0.U
  }

  superscalar.perf.PerformanceAnalysis.observe("sbuffer_forward", Seq(
    "blocked" -> PopCount(forward_probe_blocked).asUInt,
    "lookup_invalid" -> PopCount(forward_probe_lookup_invalid).asUInt,
    "cam_changed" -> PopCount(forward_probe_cam_changed).asUInt,
    "lookup_start" -> PopCount(forward_probe_lookup_start).asUInt,
    "enq_conflict" -> PopCount(forward_probe_enq).asUInt,
    "active_read_not_ready" -> PopCount(forward_probe_active_read).asUInt,
    "inflight_read_not_ready" -> PopCount(forward_probe_inflight_read).asUInt,
    "other" -> PopCount(forward_probe_other).asUInt
  ))

  // ========== 辅助函数实现 ==========
  def entryInflightVisible(i: Int): Bool = {
    state_vec(i).state_inflight && !(dcache_resp_success && io.dcache_resp.bits.id === i.U)
  }

  dontTouch(dcache_resp_success)

  def noSameBlockInflight(idx: UInt): Bool = {
    val inflight_mask = VecInit((0 until size).map(i => entryInflightVisible(i)))
    !Cat((0 until size).map(i =>
      inflight_mask(i) && (idx =/= i.U) && ptag(idx) === ptag(i)
    )).orR
  }

  def genSameBlockInflightMask(ptag_in: UInt): UInt = {
    val inflight_mask = VecInit((0 until size).map(i => entryInflightVisible(i)))
    dontTouch(inflight_mask)
    VecInit((0 until size).map(i =>
      inflight_mask(i) && ptag_in === ptag(i)
    )).asUInt
  }

  // ========== 年龄更新 ==========
  for (i <- 0 until size) {
    when (active_mask(i) && !coh_time_out_mask(i)) {
      coh_count(i) := coh_count(i) + 1.U
    }
  }

  // // ========== 调试和性能统计 ==========
  // val perfOccupancy = RegNext(occupancy)
  // val perfMerges = RegInit(0.U(32.W))
  // val perfReplacements = RegInit(0.U(32.W))
  // val perfTimeouts = RegInit(0.U(32.W))

  // when (io.enq.fire && canMerge) {
  //   perfMerges := perfMerges + 1.U
  // }

  // when (io.dcache.fire) {
  //   perfReplacements := perfReplacements + 1.U
  //   when (cohHasTimeOut) {
  //     perfTimeouts := perfTimeouts + 1.U
  //   }
  // }
}

object SBuffer {
  def apply(size: Int, cacheLineBytes: Int = 64)(implicit p: Parameters): SBuffer = {
    Module(new SBuffer(size, cacheLineBytes))
  }
}
