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
class SbufferData(size: Int, cacheLineBytes: Int, nFwdPorts: Int)(implicit p: Parameters) extends SSModule {
  val SbufferIndexWidth = log2Ceil(size)
  val CacheLineBytes = 64
  val CacheLineWords = CacheLineBytes / 8
  val OffsetWidth = log2Ceil(CacheLineBytes)
  val WordsWidth = log2Ceil(CacheLineWords)

  val io = IO(new Bundle {
    // 写入请求（来自 enq）
    val writeReq = Flipped(Valid(new Bundle {
      val wvec = UInt(size.W)               // 哪个 entry
      val mask = UInt((cacheLineBytes/8).W) // 8bit 字节掩码（1 个 64bit store）
      val data = UInt(ssParams.xlen.W) //   64 bit
      val wordOffset = UInt(WordsWidth.W)   // 字偏移
      val cacheLineOffset = UInt(OffsetWidth.W) // 缓存行偏移
      val wline = Bool()                    // 写整行
    }))
    // 清除掩码请求（来自 dcache resp）
    val maskFlushReq = Flipped(Valid(new Bundle {
      val wvec = UInt(size.W)
    }))

    // 掩码输出（供替换/timeout/forward 用）
    val maskOut = Output(Vec(size, Vec(cacheLineBytes, Bool())))

    // Evict 读口：给 DCache 写一整行
    val evictRead = new Bundle {
      val en   = Input(Bool())
      val idx  = Input(UInt(SbufferIndexWidth.W))
      val ready = Output(Bool())
      val data = Output(Vec(cacheLineBytes, UInt(8.W)))
    }

    // Forward 读口：给 LoadUnit 做前递（每端口同时读取 active/inflight 两个候选 entry）
    val fwdRead = Vec(nFwdPorts, new Bundle {
      val active = new Bundle {
        val en   = Input(Bool())
        val idx  = Input(UInt(SbufferIndexWidth.W))
        val ready = Output(Bool())
        val data = Output(Vec(cacheLineBytes, UInt(8.W)))
      }
      val inflight = new Bundle {
        val en   = Input(Bool())
        val idx  = Input(UInt(SbufferIndexWidth.W))
        val ready = Output(Bool())
        val data = Output(Vec(cacheLineBytes, UInt(8.W)))
      }
    })
  })

  // 两份 SRAM：一个给 DCache 写出，一个给 forward（forward 读口用多份复制）
  val dataEvict = SyncReadMem(size, Vec(CacheLineBytes, UInt(8.W)))
  val dataFwdActive   = Seq.fill(nFwdPorts)(SyncReadMem(size, Vec(CacheLineBytes, UInt(8.W))))
  val dataFwdInflight = Seq.fill(nFwdPorts)(SyncReadMem(size, Vec(CacheLineBytes, UInt(8.W))))

  // 掩码仍然用寄存器
  val mask = RegInit(VecInit(Seq.fill(size)(
    VecInit(Seq.fill(CacheLineBytes)(false.B))
  )))

  // 清除掩码（当 dcache 写入完成时）
  for (line <- 0 until size) {
    val line_mask_clean_flag = io.maskFlushReq.valid && io.maskFlushReq.bits.wvec(line)
    when (line_mask_clean_flag) {
      for (byte <- 0 until CacheLineBytes) {
        mask(line)(byte) := false.B
      }
    }
  }

  // Build the write row even when writeReq.valid is low.  The SRAM enable
  // below keeps these input values from becoming an operation.
  val storeDataBytes = Wire(Vec(cacheLineBytes / 8, UInt(8.W)))
  for (b <- 0 until cacheLineBytes / 8) {
    storeDataBytes(b) := io.writeReq.bits.data(8 * (b + 1) - 1, 8 * b)
  }
  val wmaskBytes = WireInit(VecInit(Seq.fill(CacheLineBytes)(false.B)))
  val lineBytes = WireInit(VecInit(Seq.fill(CacheLineBytes)(0.U(8.W))))
  for (byte <- 0 until 8) {
    val cachelineByteOffset = io.writeReq.bits.cacheLineOffset + byte.U
    when (io.writeReq.bits.mask(byte)) {
      wmaskBytes(cachelineByteOffset) := true.B
    }
    lineBytes(cachelineByteOffset) := storeDataBytes(byte)
  }

  // Every physical array is a true 1RW SRAM. A write owns the port for this
  // cycle, so all reads are held off until the following cycle.
  val writeEnable = io.writeReq.valid && io.writeReq.bits.wvec.orR
  val writeIdx = PriorityEncoder(io.writeReq.bits.wvec)
  val rwData = Mux(writeEnable, lineBytes, 0.U.asTypeOf(lineBytes))
  val rwMask = Mux(writeEnable, wmaskBytes,
    VecInit(Seq.fill(CacheLineBytes)(false.B)))
  val readEnable = !writeEnable

  io.evictRead.ready := readEnable
  val evictReadEnable = io.evictRead.en && io.evictRead.ready
  val evictData = dataEvict.readWrite(
    Mux(writeEnable, writeIdx, io.evictRead.idx),
    rwData,
    rwMask,
    writeEnable || evictReadEnable,
    writeEnable
  )
  io.evictRead.data := evictData

  for (p <- 0 until nFwdPorts) {
    io.fwdRead(p).active.ready := readEnable
    io.fwdRead(p).inflight.ready := readEnable
    val activeReadEnable = io.fwdRead(p).active.en && io.fwdRead(p).active.ready
    val inflightReadEnable = io.fwdRead(p).inflight.en && io.fwdRead(p).inflight.ready
    val fwdActiveData = dataFwdActive(p).readWrite(
      Mux(writeEnable, writeIdx, io.fwdRead(p).active.idx),
      rwData,
      rwMask,
      writeEnable || activeReadEnable,
      writeEnable
    )
    val fwdInflightData = dataFwdInflight(p).readWrite(
      Mux(writeEnable, writeIdx, io.fwdRead(p).inflight.idx),
      rwData,
      rwMask,
      writeEnable || inflightReadEnable,
      writeEnable
    )
    io.fwdRead(p).active.data := fwdActiveData
    io.fwdRead(p).inflight.data := fwdInflightData
  }

  when (io.writeReq.valid) {
    assert(PopCount(io.writeReq.bits.wvec) <= 1.U,
      "SBuffer data write request must select at most one entry")
    for (line <- 0 until size) {
      when (io.writeReq.bits.wvec(line)) {
        for (b <- 0 until CacheLineBytes) {
          when (wmaskBytes(b)) {
            mask(line)(b) := true.B
          }
        }
      }
    }
  }

  io.maskOut := mask
}

class SBuffer(size: Int, cacheLineBytes: Int)(implicit p: Parameters) extends SSModule {
  override lazy val ssParams = p(SSCoreParamsKey)
  private val backendParams = BackendParams()
  private val dcacheParams = superscalar.lsu.dcache.NonBlockingDCacheParams()
  private val nFwdPorts = backendParams.numLsuExu
  val SbufferIndexWidth = log2Ceil(size)
  val CacheLineBytes = 64
  val CacheLineWords = CacheLineBytes / 8
  val OffsetWidth = log2Ceil(CacheLineBytes)
  val WordsWidth = log2Ceil(CacheLineWords)
  val PTagWidth = PAddrBits - OffsetWidth
  val VTagWidth = ssParams.vaddrBitsExtended - OffsetWidth
  val EvictCycles = 1 << 20
  // Replay/backoff parameters (store miss alloc blocked / WBQ blocked)
  val ReplayBackoffCycles = 16 
  val MissqReplayThreshold = 8
  val io = IO(new Bundle {
    // 输入：来自 StoreQueue 的 Store（单条 store 请求）
    val enq = Flipped(Decoupled(new SBufferEnqReq))
    
    // 输出：写入 DCache
    val dcache = Decoupled(new DCacheStoreReq)
    
    // DCache响应（简化：假设只有一个响应端口）
    val dcacheResp = Flipped(Valid(new Bundle {
      val id = UInt(SbufferIndexWidth.W)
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
    val debugSnapshot = Input(Bool())
  })
  
  // 数据模块
  val dataModule = Module(new SbufferData(size, cacheLineBytes, nFwdPorts))
  dataModule.io.writeReq := DontCare
  dataModule.io.maskFlushReq := DontCare
  dataModule.io.evictRead.en := false.B
  dataModule.io.evictRead.idx := 0.U
  for (p <- 0 until nFwdPorts) {
    dataModule.io.fwdRead(p).active.en := false.B
    dataModule.io.fwdRead(p).active.idx := 0.U
    dataModule.io.fwdRead(p).inflight.en := false.B
    dataModule.io.fwdRead(p).inflight.idx := 0.U
  }
  
  // SBuffer 元数据
  val ptag = Reg(Vec(size, UInt(PTagWidth.W)))
  val vtag = Reg(Vec(size, UInt(VTagWidth.W)))
  val stateVec = RegInit(VecInit(Seq.fill(size)(0.U.asTypeOf(new SbufferEntryState))))
  val cohCount = RegInit(VecInit(Seq.fill(size)(0.U(log2Ceil(EvictCycles+1).W))))
  val waitInflightMask = Reg(Vec(size, UInt(size.W)))

  // replay handling
  val w_timeout = RegInit(VecInit(Seq.fill(size)(false.B)))
  val replayBackoff = RegInit(VecInit(Seq.fill(size)(0.U(log2Ceil(ReplayBackoffCycles + 1).W))))
  val missqReplayCount = RegInit(VecInit(Seq.fill(size)(0.U(8.W))))
  val replayReadyMask = VecInit((0 until size).map(i =>
    w_timeout(i) && stateVec(i).state_valid && stateVec(i).state_inflight && (replayBackoff(i) === 0.U)
  ))
  
  val mask = dataModule.io.maskOut
  val dcacheRespSuccess = io.dcacheResp.valid &&
    !io.dcacheResp.bits.replay &&
    (io.dcacheResp.bits.hit || io.dcacheResp.bits.refill_success)
  
  // ========== 状态机 ==========
  val x_idle :: x_replace :: x_drain_all :: Nil = Enum(3)
  def needDrain(state: UInt): Bool = state(1)
  val sbuffer_state = RegInit(x_idle)
  
  // ========== 辅助函数 ==========
  def getPTag(pa: UInt): UInt = pa(PAddrBits - 1, OffsetWidth)
  def getVTag(va: UInt): UInt = va(ssParams.vaddrBitsExtended - 1, OffsetWidth)
  def getAddr(ptag: UInt): UInt = Cat(ptag, 0.U(OffsetWidth.W))
  def getAliasFromVTag(tag: UInt): UInt =
    if (dcacheParams.aliasBits > 0) {
      tag(dcacheParams.untagBits - OffsetWidth - 1, dcacheParams.pageOffsetBits - OffsetWidth)
    } else {
      0.U(1.W)
    }
  def getAlias(va: UInt): UInt =
    if (dcacheParams.aliasBits > 0) {
      va(dcacheParams.untagBits - 1, dcacheParams.pageOffsetBits)
    } else {
      0.U(1.W)
    }
  def getWordOffset(pa: UInt): UInt = pa(OffsetWidth-1, 3)
  def getCacheLineOffset(pa: UInt): UInt = pa(5, 0)
  def getCacheLineOffset_align8(pa: UInt): UInt = pa(5, 3) << 3
  
  // ========== 替换算法（简化版：使用优先级编码） ==========
  // 对于全相联缓存：
  //   1) 有 invalid 时，优先使用 invalid entry（不向 DCache 发请求）
  //   2) 当没有 invalid 时，必须在「可作为 DCache 请求候选」的 entry 中按年龄选择最老的
  val accessIdx = Wire(Vec(2, Valid(UInt(SbufferIndexWidth.W))))
  accessIdx(0) := DontCare
  accessIdx(1) := DontCare
  
  val candidateVec = VecInit((0 until size).map(i =>
    stateVec(i).state_valid &&
      !stateVec(i).w_sameblock_inflight &&
      (!stateVec(i).state_inflight || replayReadyMask(i))
  ))
  
  // 优先选择无效的 entry
  val invalidVec = VecInit(stateVec.map(s => s.isInvalid()))
  val hasInvalid = invalidVec.asUInt.orR
  val invalidIdx = PriorityEncoder(invalidVec)
  
  // 在候选集合中选择年龄最大的 entry
  val candidateHas = candidateVec.asUInt.orR
  val ages = cohCount
  val ageMasked = Wire(Vec(size, UInt(ages.head.getWidth.W)))
  for (i <- 0 until size) {
    ageMasked(i) := Mux(candidateVec(i), ages(i), 0.U)
  }
  val maxAge = ageMasked.reduce((a, b) => Mux(a > b, a, b))
  val oldestVec = VecInit((0 until size).map(i => 
    candidateVec(i) && (cohCount(i) === maxAge)
  ))
  val oldestIdx = PriorityEncoder(oldestVec)
  
  // 有 invalid 就选 invalid，否则在候选集合中选最老者
  val replaceIdx = Mux(hasInvalid, invalidIdx,
                   Mux(candidateHas, oldestIdx, 0.U))

  val replaceAlgoNotDcacheCandidate = !candidateVec(replaceIdx)
  
  // 只有在「存在候选且没有 invalid」时，才强制要求 replaceIdx 必须是候选
  assert(!(candidateHas && !hasInvalid && replaceAlgoNotDcacheCandidate),
    "we have way to select, but replace algo selects invalid way")
  
  // ========== 超时检测 ==========
  val cohTimeOutMask = VecInit((0 until size).map(i => 
    cohCount(i)(log2Ceil(EvictCycles+1) - 1) && stateVec(i).isActive()
  ))
  val (cohTimeOutIdx, cohHasTimeOut) = PriorityEncoderWithFlag(cohTimeOutMask)
  val cohTimeOutOH = PriorityEncoderOH(cohTimeOutMask)

  // ========== replay 优先 eviction ==========
  val replayUrgentMask = VecInit((0 until size).map(i =>
    candidateVec(i) && w_timeout(i) && (missqReplayCount(i) >= MissqReplayThreshold.U)
  ))
  val (replayUrgentIdx, replayHasUrgent) = PriorityEncoderWithFlag(replayUrgentMask)
  
  // ========== 入队逻辑 ==========
  val activeMask = VecInit(stateVec.map(s => s.isActive()))
  val validMask = VecInit(stateVec.map(s => s.isValid()))
  val invalidMask = VecInit(stateVec.map(s => s.isInvalid()))
  
  val enqVTag = getVTag(io.enq.bits.vaddr)
  val enqPTag = getPTag(io.enq.bits.paddr)
  val enqAlias = getAlias(io.enq.bits.vaddr)

  // 查找是否有相同 cache 块的 entry（合并）
  val mergeMask = VecInit((0 until size).map(i =>
    enqPTag === ptag(i) &&
      enqAlias === getAliasFromVTag(vtag(i)) &&
      activeMask(i)
  ))
  val canMerge = mergeMask.asUInt.orR
  val mergeIdx = PriorityEncoder(mergeMask)
  val aliasConflict = VecInit((0 until size).map(i =>
    enqPTag === ptag(i) &&
      enqAlias =/= getAliasFromVTag(vtag(i)) &&
      validMask(i)
  )).asUInt.orR
  
  // 查找空闲 entry（插入）
  val hasFree = invalidMask.asUInt.orR
  val freeIdx = PriorityEncoder(invalidMask)
  
  // 选择目标 entry
  val targetIdx = Mux(canMerge, mergeIdx, freeIdx)
  // val canEnqueue = !aliasConflict && (canMerge || (hasFree && sbuffer_state =/= x_drain_all))
  val canEnqueue = !aliasConflict && (canMerge || (hasFree))
  
  // 写入数据模块：单条 64bit store 由 SbufferData 负责累积到整行
  val enqWordOffset = getWordOffset(io.enq.bits.paddr)
  val enqCacheLineOffset = getCacheLineOffset(io.enq.bits.paddr)
  dataModule.io.writeReq.valid := io.enq.fire
  dataModule.io.writeReq.bits.wvec := UIntToOH(targetIdx)
  dataModule.io.writeReq.bits.mask := io.enq.bits.mask
  dataModule.io.writeReq.bits.data := io.enq.bits.data
  dataModule.io.writeReq.bits.wordOffset := enqWordOffset
  dataModule.io.writeReq.bits.cacheLineOffset := enqCacheLineOffset
  dataModule.io.writeReq.bits.wline := false.B
  
  // 输入握手
  when (io.enq.fire) {
    val sameBlockInflightMask = genSameBlockInflightMask(enqPTag)
    
    when (canMerge) {
      // 合并到现有 entry
      cohCount(targetIdx) := 0.U
    } .otherwise {
      // 分配新 entry
      stateVec(targetIdx).state_valid := true.B
      stateVec(targetIdx).w_sameblock_inflight := sameBlockInflightMask.orR
      when (sameBlockInflightMask.orR) {
        waitInflightMask(targetIdx) := sameBlockInflightMask
      } .otherwise {
        waitInflightMask(targetIdx) := 0.U
      }
      cohCount(targetIdx) := 0.U
      ptag(targetIdx) := enqPTag
      vtag(targetIdx) := enqVTag
    }
    
    accessIdx(0).valid := true.B
    accessIdx(0).bits := targetIdx
  }
  
  // ========== 替换逻辑 ==========
  val occupancy = PopCount(activeMask)
  val threshold = (size * 3 / 4).U
  // Committed stores must eventually reach DCache even when the buffer is lightly occupied.
  // Limiting writeout to "almost full / timeout" can leave a single store stuck forever.
  val do_eviction = candidateHas || RegNext(occupancy >= threshold ||
                           PopCount(validMask) === size.U)

  // activeMask 会去掉那些向dcache 发送数据的
  dontTouch(occupancy)
  dontTouch(activeMask)
  dontTouch(validMask)
  
  val drainIdx = PriorityEncoder(activeMask)
  val (replayTimeoutIdx, replayTimeoutHas) = PriorityEncoderWithFlag(replayReadyMask)

  dontTouch(drainIdx)
  
  val sbuffer_out_s0_evictionIdx = Mux(
    replayTimeoutHas,
    replayTimeoutIdx,
    Mux(
      needDrain(sbuffer_state),
      drainIdx,
      Mux(replayHasUrgent, replayUrgentIdx, Mux(cohHasTimeOut, cohTimeOutIdx, replaceIdx))
    )
  )
  
  val sbuffer_out_s0_valid = replayTimeoutHas ||
    (candidateVec(sbuffer_out_s0_evictionIdx) &&
      (needDrain(sbuffer_state) || cohHasTimeOut || do_eviction))
  
  assert(!(candidateVec(sbuffer_out_s0_evictionIdx) &&
    !noSameBlockInflight(sbuffer_out_s0_evictionIdx)))

  // S1: 挂起一个正在等待发送的 entry，配合同步读 SRAM
  val s1_valid = RegInit(false.B)
  val s1_idx   = Reg(UInt(SbufferIndexWidth.W))

  io.enq.ready := canEnqueue


  val mergeBlocksS0Launch = io.enq.fire && canMerge && !s1_valid &&
    sbuffer_out_s0_valid && (targetIdx === sbuffer_out_s0_evictionIdx)
  val mergeBlocksS1Send = io.enq.fire && canMerge && s1_valid &&
    (targetIdx === s1_idx)

  // 只有当 S1 空闲且这一拍没有同块 merge 时，S0 才能发起新的读请求
  val sbuffer_out_s0_launch = sbuffer_out_s0_valid && !s1_valid && !mergeBlocksS0Launch
  val sbuffer_out_s0_read_fire = sbuffer_out_s0_launch && dataModule.io.evictRead.ready

  // 驱动 SRAM evict 读口（同步读：下一拍 data 生效）
  // The selected address is combinationally visible even when the read is
  // disabled. The 1RW SRAM enable, rather than the address mux, controls
  // whether this cycle performs an operation.
  dataModule.io.evictRead.idx := sbuffer_out_s0_evictionIdx
  when (sbuffer_out_s0_read_fire) {
    dataModule.io.evictRead.en  := true.B
    stateVec(sbuffer_out_s0_evictionIdx).state_inflight := true.B
    when (replayReadyMask(sbuffer_out_s0_evictionIdx)) {
      w_timeout(sbuffer_out_s0_evictionIdx) := false.B
    }
    s1_valid := true.B
    s1_idx   := sbuffer_out_s0_evictionIdx
  }

  val s1_data = DataHoldBypass(Cat(dataModule.io.evictRead.data.reverse), RegNext(sbuffer_out_s0_read_fire))
  val s1_mask = DataHoldBypass(Cat(mask(s1_idx).reverse), RegNext(sbuffer_out_s0_read_fire))


  // DCache 写请求（S1 阶段）
  io.dcache.valid := s1_valid && !mergeBlocksS1Send
  io.dcache.bits.vaddr := getAddr(vtag(s1_idx))
  io.dcache.bits.paddr := getAddr(ptag(s1_idx))
  io.dcache.bits.data := s1_data
  io.dcache.bits.mask := s1_mask
  io.dcache.bits.id := s1_idx


  val sbuffer_out_s1_fire = io.dcache.fire
  
  when (sbuffer_out_s1_fire) {
    // sending again: clear backoff counter (keep w_timeout flag for priority until success)
    replayBackoff(s1_idx) := 0.U
    accessIdx(1).valid := true.B
    accessIdx(1).bits := s1_idx
    s1_valid := false.B
  }

  when (mergeBlocksS1Send) {
    s1_valid := false.B
  }
  
  // DCache响应处理：区分 hit / miss_success / replay
  dataModule.io.maskFlushReq.valid := false.B
  dataModule.io.maskFlushReq.bits.wvec := 0.U

    when (io.dcacheResp.valid) {
      val resp_id = io.dcacheResp.bits.id
      val resp_hit = io.dcacheResp.bits.hit
      val resp_refill_success = io.dcacheResp.bits.refill_success
      val resp_replay = io.dcacheResp.bits.replay
      val respOH = UIntToOH(resp_id, size)

      when (resp_replay) {
        stateVec(resp_id).state_inflight := true.B
        w_timeout(resp_id) := true.B
        replayBackoff(resp_id) := (ReplayBackoffCycles - 1).U
      missqReplayCount(resp_id) := 0.U
      cohCount(resp_id) := 0.U
    } .elsewhen (resp_hit || resp_refill_success) {
      stateVec(resp_id).state_inflight := false.B
      stateVec(resp_id).w_sameblock_inflight := false.B
      waitInflightMask(resp_id) := 0.U
      stateVec(resp_id).state_valid := false.B
      dataModule.io.maskFlushReq.valid := true.B
      dataModule.io.maskFlushReq.bits.wvec := UIntToOH(resp_id)
      cohCount(resp_id) := 0.U
      w_timeout(resp_id) := false.B
      replayBackoff(resp_id) := 0.U
      missqReplayCount(resp_id) := 0.U
      

      // 更新w_sameblock_inflight标志：仅在真正完成时解除等待
      for (i <- 0 until size) {
        val waitMaskHit = (waitInflightMask(i) & respOH).orR
        val nextWaitMask = waitInflightMask(i) & ~respOH
        when (stateVec(i).w_sameblock_inflight && stateVec(i).state_valid && waitMaskHit) {
          waitInflightMask(i) := nextWaitMask
          stateVec(i).w_sameblock_inflight := nextWaitMask.orR
        }
      }
    } .otherwise {

    }
  }

  // replay backoff timer: after timeout, allow resend and increase replayCount for priority
  for (i <- 0 until size) {
    when (w_timeout(i) && stateVec(i).state_valid && stateVec(i).state_inflight && (replayBackoff(i) =/= 0.U)) {
      replayBackoff(i) := replayBackoff(i) - 1.U
      when (replayBackoff(i) === 1.U) {
        // Keep the entry logically inflight to preserve same-block ordering
        // and forward uniqueness; candidateVec will reopen selection once the
        // backoff expires.
        missqReplayCount(i) := Mux(missqReplayCount(i) === "hFF".U, missqReplayCount(i), missqReplayCount(i) + 1.U)
      }
    }
  }
  
  // ========== 状态机更新 ==========
  val sbuffer_empty = invalidMask.asUInt.andR
  val empty = sbuffer_empty && !io.enq.valid
  
  io.empty := RegNext(empty)

  when (io.debugSnapshot) {
    printf(
      p"  SBuffer empty=${io.empty} state=${sbuffer_state} " +
      p"validMask=0x${Hexadecimal(VecInit(stateVec.map(_.state_valid)).asUInt)} " +
      p"inflightMask=0x${Hexadecimal(VecInit(stateVec.map(_.state_inflight)).asUInt)}\n"
    )
    for (i <- 0 until size) {
      when (stateVec(i).state_valid) {
        printf(
          p"  SB[$i] inflight=${stateVec(i).state_inflight} sameblk=${stateVec(i).w_sameblock_inflight} " +
          p"coh=${cohCount(i)} replayCnt=${missqReplayCount(i)} " +
          p"ptag=0x${Hexadecimal(ptag(i))} vtag=0x${Hexadecimal(vtag(i))} " +
          p"waitMask=0x${Hexadecimal(waitInflightMask(i))}\n"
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
  // 字节级地址重叠检查
  def byteOverlap(storePaddr: UInt, storeMask: Vec[Bool],
                  loadPaddr: UInt, loadSize: UInt): Bool = {
    val cacheLineMatch = getPTag(storePaddr) === getPTag(loadPaddr)
    dontTouch(storeMask)
    val maskWidth = storeMask.getWidth 
    val loadStart = loadPaddr(OffsetWidth-1, 0)
    val loadLen   = 1.U << loadSize 
    val ones = 1.U(maskWidth.W)
    val loadMask = (((ones << loadLen) - 1.U(maskWidth.W)) << loadStart)(maskWidth-1,0)
    val byteOverlap = (storeMask.asUInt & loadMask) =/= 0.U
    dontTouch(byteOverlap)
    dontTouch(cacheLineMatch)
    dontTouch(loadMask)
    cacheLineMatch && byteOverlap
  }

  for (p <- 0 until nFwdPorts) {
    val forwardPaddr = io.forward(p).req.bits.paddr
    val forwardVaddr = io.forward(p).req.bits.vaddr
    val forwardSize  = io.forward(p).req.bits.size

    val forwardPTag = getPTag(forwardPaddr)
    val forwardVTag = getVTag(forwardVaddr)

    dontTouch(forwardPTag)
    dontTouch(forwardVTag)

    val activeTagMatches = VecInit((0 until size).map(i =>
      vtag(i) === forwardVTag && activeMask(i)
    ))
    val inflightTagMatches = VecInit((0 until size).map(i =>
      vtag(i) === forwardVTag && stateVec(i).isInflight()
    ))
    // ptag 匹配（备用）
    val ptag_matches = VecInit((0 until size).map(i =>
      ptag(i) === forwardPTag && (activeMask(i) || stateVec(i).isInflight())
    ))

    val activeForwardMatchVec = VecInit((0 until size).map(i =>
      activeTagMatches(i) && byteOverlap(
        getAddr(ptag(i)), mask(i),
        forwardPaddr, forwardSize 
      )
    ))
    val inflightForwardMatchVec = VecInit((0 until size).map(i =>
      inflightTagMatches(i) && byteOverlap(
        getAddr(ptag(i)), mask(i),
        forwardPaddr, forwardSize 
      )
    ))

    val hasActiveForwardMatch = activeForwardMatchVec.asUInt.orR
    val hasInflightForwardMatch = inflightForwardMatchVec.asUInt.orR
    val hasForwardMatch = hasActiveForwardMatch || hasInflightForwardMatch
    assert(PopCount(activeForwardMatchVec) <= 1.U, "active forward match should be unique")
    assert(PopCount(inflightForwardMatchVec) <= 1.U, "inflight forward match should be unique")
    val activeForwardMatchIdx = PriorityEncoder(activeForwardMatchVec)
    val inflightForwardMatchIdx = PriorityEncoder(inflightForwardMatchVec)
    dontTouch(activeForwardMatchIdx)
    dontTouch(inflightForwardMatchIdx)
    dontTouch(ptag_matches)

    // SBufferData gives writes priority on its single RW ports.
    io.forward(p).req.ready := dataModule.io.fwdRead(p).active.ready &&
      dataModule.io.fwdRead(p).inflight.ready
    val f0_fire = io.forward(p).req.fire

    // F1: 打拍 index / paddr / size
    val f1_valid = RegNext(f0_fire, init = false.B)
    val f1_hit   = RegNext(hasForwardMatch && f0_fire, init = false.B)
    val f1_paddr = RegNext(forwardPaddr)
    val f1_size  = RegNext(forwardSize)
    val f1_active_idx = RegNext(activeForwardMatchIdx)
    val f1_inflight_idx = RegNext(inflightForwardMatchIdx)
    val f1_has_active_match = RegNext(hasActiveForwardMatch && f0_fire, init = false.B)
    val f1_has_inflight_match = RegNext(hasInflightForwardMatch && f0_fire, init = false.B)
    val activeForwardMaskSnapshot = RegEnable(mask(activeForwardMatchIdx), f0_fire && hasActiveForwardMatch)
    val inflightForwardMaskSnapshot = RegEnable(mask(inflightForwardMatchIdx), f0_fire && hasInflightForwardMatch)

    dontTouch(f0_fire)
    dontTouch(hasForwardMatch)
    // 发起同步读：active / inflight 两个候选各读一路
    dataModule.io.fwdRead(p).active.en  := f0_fire && hasActiveForwardMatch
    dataModule.io.fwdRead(p).active.idx := activeForwardMatchIdx
    dataModule.io.fwdRead(p).inflight.en  := f0_fire && hasInflightForwardMatch
    dataModule.io.fwdRead(p).inflight.idx := inflightForwardMatchIdx

    val fwdActiveLineBytes = dataModule.io.fwdRead(p).active.data
    val fwdInflightLineBytes = dataModule.io.fwdRead(p).inflight.data

    dontTouch(fwdActiveLineBytes)
    dontTouch(fwdInflightLineBytes)


    // 组装返回数据（F1）
    val offset = f1_paddr(OffsetWidth-1, 0)
    val forwardDataBytes = Wire(Vec(8, UInt(8.W)))
    val forwardMaskBytes = Wire(Vec(8, Bool()))  // 标记哪些字节实际从 store 中获取
    val forwardReadyBytes = Wire(Vec(8, Bool()))
    dontTouch(forwardMaskBytes)
    dontTouch(forwardDataBytes)
    dontTouch(forwardReadyBytes)
    for (i <- 0 until 8) {
      val byteIdx = offset + i.U
      val activeByteCovered = byteIdx < cacheLineBytes.U && f1_has_active_match && activeForwardMaskSnapshot(byteIdx)
      val inflightByteCovered = byteIdx < cacheLineBytes.U && f1_has_inflight_match && inflightForwardMaskSnapshot(byteIdx)
      forwardMaskBytes(i) := activeByteCovered || inflightByteCovered
      forwardReadyBytes(i) := true.B

      when (activeByteCovered) {
        forwardDataBytes(i) := fwdActiveLineBytes(byteIdx)
      } .elsewhen (inflightByteCovered) {
        forwardDataBytes(i) := fwdInflightLineBytes(byteIdx)
      } .otherwise {
        forwardDataBytes(i) := 0.U
      }
    }

    val forwardData = MuxLookup(f1_size, 0.U)(Seq(
      0.U -> Cat(0.U(56.W), forwardDataBytes(0)),
      1.U -> Cat(0.U(48.W), forwardDataBytes(1), forwardDataBytes(0)),
      2.U -> Cat(0.U(32.W), forwardDataBytes(3), forwardDataBytes(2),
                forwardDataBytes(1), forwardDataBytes(0)),
      3.U -> Cat(forwardDataBytes(7), forwardDataBytes(6), forwardDataBytes(5), forwardDataBytes(4),
                forwardDataBytes(3), forwardDataBytes(2), forwardDataBytes(1), forwardDataBytes(0))
    ))

    val forwardMask = MuxLookup(f1_size, 0.U)(Seq(
      0.U -> Cat(0.U(7.W), forwardMaskBytes(0)),  // Byte: 只标记第 0 字节
      1.U -> Cat(0.U(6.W), forwardMaskBytes(1), forwardMaskBytes(0)),  // Half: 标记第 0-1 字节
      2.U -> Cat(0.U(4.W), forwardMaskBytes(3), forwardMaskBytes(2), 
                 forwardMaskBytes(1), forwardMaskBytes(0)),  // Word: 标记第 0-3 字节
      3.U -> Cat(forwardMaskBytes(7), forwardMaskBytes(6), forwardMaskBytes(5), forwardMaskBytes(4),
                 forwardMaskBytes(3), forwardMaskBytes(2), forwardMaskBytes(1), forwardMaskBytes(0))  // Double: 标记第 0-7 字节
    ))

    io.forward(p).resp.valid := f1_valid 
    io.forward(p).resp.bits.hit := f1_hit  
    io.forward(p).resp.bits.data_ready := forwardReadyBytes
    io.forward(p).resp.bits.data := forwardData
    io.forward(p).resp.bits.mask := forwardMask
    io.forward(p).resp.bits.stq_idx := 0.U
  }
  
  // ========== 辅助函数实现 ==========
  def entryInflightVisible(i: Int): Bool = {
    stateVec(i).state_inflight && !(dcacheRespSuccess && io.dcacheResp.bits.id === i.U)
  }

  dontTouch(dcacheRespSuccess)

  def noSameBlockInflight(idx: UInt): Bool = {
    val inflightMask = VecInit((0 until size).map(i => entryInflightVisible(i)))
    !Cat((0 until size).map(i => 
      inflightMask(i) && (idx =/= i.U) && ptag(idx) === ptag(i)
    )).orR
  }
  
  def genSameBlockInflightMask(ptag_in: UInt): UInt = {
    val inflightMask = VecInit((0 until size).map(i => entryInflightVisible(i)))
    dontTouch(inflightMask)
    VecInit((0 until size).map(i => 
      inflightMask(i) && ptag_in === ptag(i)
    )).asUInt
  }
  
  // ========== 年龄更新 ==========
  for (i <- 0 until size) {
    when (activeMask(i) && !cohTimeOutMask(i)) {
      cohCount(i) := cohCount(i) + 1.U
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
