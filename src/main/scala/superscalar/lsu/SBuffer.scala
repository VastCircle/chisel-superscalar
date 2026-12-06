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
      val idx = UInt(SbufferIndexWidth.W)
      val wvec = UInt(size.W)               // 哪个 entry
      val initMask = Bool()                 // 新 entry 替换旧 mask；merge 则累加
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

  // Keep mask metadata aligned with the registered physical SRAM write.
  // A response clear is staged too, avoiding a wide response-to-mask fanout.
  val writeEnable = RegNext(io.writeReq.valid, false.B)
  val writeIdx = RegEnable(io.writeReq.bits.idx, io.writeReq.valid)
  val writeInitMask = RegEnable(io.writeReq.bits.initMask, io.writeReq.valid)
  val writeData = RegEnable(io.writeReq.bits.data, io.writeReq.valid)
  val writeOffset = RegEnable(io.writeReq.bits.cacheLineOffset, io.writeReq.valid)
  val maskFlushEnable = RegNext(io.maskFlushReq.valid, false.B)
  val maskFlushWvec = RegEnable(io.maskFlushReq.bits.wvec, io.maskFlushReq.valid)

  // Decode before the register so the physical SRAM WEB/BWEB paths contain
  // only registered byte enables. Sampling invalid payloads has no effect
  // because writeEnable qualifies the following cycle's memory operation.
  val nextWriteByteMask = WireInit(VecInit(Seq.fill(CacheLineBytes)(false.B)))
  for (byte <- 0 until 8) {
    when (io.writeReq.bits.mask(byte)) {
      nextWriteByteMask(io.writeReq.bits.cacheLineOffset + byte.U) := true.B
    }
  }
  val writeByteMask = RegNext(nextWriteByteMask)

  val storeDataBytes = Wire(Vec(cacheLineBytes / 8, UInt(8.W)))
  for (b <- 0 until cacheLineBytes / 8) {
    storeDataBytes(b) := writeData(8 * (b + 1) - 1, 8 * b)
  }
  val rwMaskBytes = writeByteMask
  val lineBytes = WireInit(VecInit(Seq.fill(CacheLineBytes)(0.U(8.W))))
  for (byte <- 0 until 8) {
    lineBytes(writeOffset + byte.U) := storeDataBytes(byte)
  }

  // Inferred masked readWrite ports also reduce the byte mask into wmode.
  // The byte enables feeding that reduction are already registered.
  val rwData = lineBytes
  val rwMask = rwMaskBytes
  // Accept one write each cycle, including while the previous write drains.
  // Reads wait for both the incoming and the registered write to clear.
  val readEnable = !io.writeReq.valid && !writeEnable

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
    // Forward ports can perform speculative reads while an incoming write
    // queues for the next cycle. SBuffer suppresses request acceptance on
    // enq.valid, before the enqueue CAM/ready logic, to avoid a ready loop.
    io.fwdRead(p).active.ready := !writeEnable
    io.fwdRead(p).inflight.ready := !writeEnable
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
    assert(PopCount(io.writeReq.bits.wvec) === 1.U,
      "SBuffer data write request must select exactly one entry")
  }

  for (line <- 0 until size) {
    val writeThisLine = writeEnable && writeIdx === line.U
    val clearThisLine = maskFlushEnable && maskFlushWvec(line)
    for (b <- 0 until CacheLineBytes) {
      when (clearThisLine) {
        mask(line)(b) := false.B
      }
      when (writeThisLine) {
        when (writeInitMask) {
          mask(line)(b) := rwMaskBytes(b)
        } .elsewhen (rwMaskBytes(b)) {
          mask(line)(b) := true.B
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
    val debug = Output(new SBufferDebugSignals(size))
  })
  
  // 数据模块
  val dataModule = Module(new SbufferData(size, cacheLineBytes, nFwdPorts))
  dataModule.io.writeReq := DontCare
  dataModule.io.maskFlushReq := DontCare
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
  val replaceStartIdx = RegInit(0.U(SbufferIndexWidth.W))
  val waitInflightMask = Reg(Vec(size, UInt(size.W)))

  // replay handling
  val w_timeout = RegInit(VecInit(Seq.fill(size)(false.B)))
  val replayBackoff = RegInit(VecInit(Seq.fill(size)(0.U(log2Ceil(ReplayBackoffCycles + 1).W))))
  val missqReplayCount = RegInit(VecInit(Seq.fill(size)(0.U(8.W))))
  val replayReadyMask = VecInit((0 until size).map(i =>
    w_timeout(i) && stateVec(i).state_valid && stateVec(i).state_inflight &&
      !stateVec(i).w_sameblock_inflight && (replayBackoff(i) === 0.U) &&
      !(io.dcacheResp.valid && io.dcacheResp.bits.id === i.U)
  ))
  
  val mask = dataModule.io.maskOut
  val dcacheRespSuccess = io.dcacheResp.valid &&
    !io.dcacheResp.bits.replay &&
    (io.dcacheResp.bits.hit || io.dcacheResp.bits.refill_success)
  // Release younger same-block entries after the completion is registered.
  // The completed entry itself is retired immediately by the response logic.
  val completedValid = RegNext(dcacheRespSuccess, false.B)
  val completedIdx = RegNext(io.dcacheResp.bits.id)
  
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
  
  // Replayed entries remain inflight and use the registered replay selector.
  // Keep the backoff comparison out of the normal age/replacement tree.
  val candidateVec = VecInit(stateVec.map(_.isDcacheReqCandidate()))
  
  // 优先选择无效的 entry
  val invalidVec = VecInit(stateVec.map(s => s.isInvalid()))
  val hasInvalid = invalidVec.asUInt.orR
  val invalidIdx = PriorityEncoder(invalidVec)
  
  // Round-robin replacement keeps fairness without putting the wide age
  // counters on the eviction-index register path.
  val candidateHas = candidateVec.asUInt.orR
  val rrCandidates = VecInit((0 until size).map(i =>
    candidateVec(i) && (i.U(SbufferIndexWidth.W) >= replaceStartIdx)
  ))
  val rrHasCandidateAfterStart = rrCandidates.asUInt.orR
  val rrPickVec = Mux(rrHasCandidateAfterStart, rrCandidates, candidateVec)
  val rrIdx = PriorityEncoder(rrPickVec)
  val replaceIdx = Mux(hasInvalid, invalidIdx,
    Mux(candidateHas, rrIdx, 0.U))

  val replaceAlgoNotDcacheCandidate = !candidateVec(replaceIdx)
  
  // 只有在「存在候选且没有 invalid」时，才强制要求 replaceIdx 必须是候选
  assert(!(candidateHas && !hasInvalid && replaceAlgoNotDcacheCandidate),
    "we have way to select, but replace algo selects invalid way")
  
  // ========== 超时检测 ==========
  val cohTimeOutMask = VecInit((0 until size).map(i => 
    cohCount(i)(log2Ceil(EvictCycles+1) - 1) && stateVec(i).isActive()
  ))
  val cohTimeOutCandidates = VecInit((0 until size).map(i =>
    cohTimeOutMask(i) && candidateVec(i)
  ))
  val (cohTimeOutIdx, cohHasTimeOut) = PriorityEncoderWithFlag(cohTimeOutCandidates)
  val cohTimeOutOH = PriorityEncoderOH(cohTimeOutCandidates)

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
  val freeOH = PriorityEncoderOH(invalidMask.asUInt)
  
  // 选择目标 entry
  val targetIdx = Mux(canMerge, mergeIdx, freeIdx)
  // val canEnqueue = !aliasConflict && (canMerge || (hasFree && sbuffer_state =/= x_drain_all))
  val canEnqueue = !aliasConflict && (canMerge || (hasFree))
  
  io.enq.ready := canEnqueue

  // 写入数据模块：单条 64bit store 由 SbufferData 负责累积到整行
  val enqWordOffset = getWordOffset(io.enq.bits.paddr)
  val enqCacheLineOffset = getCacheLineOffset(io.enq.bits.paddr)
  dataModule.io.writeReq.valid := io.enq.fire
  dataModule.io.writeReq.bits.idx := targetIdx
  dataModule.io.writeReq.bits.wvec := UIntToOH(targetIdx)
  dataModule.io.writeReq.bits.initMask := !canMerge
  dataModule.io.writeReq.bits.mask := io.enq.bits.mask
  dataModule.io.writeReq.bits.data := io.enq.bits.data
  dataModule.io.writeReq.bits.wordOffset := enqWordOffset
  dataModule.io.writeReq.bits.cacheLineOffset := enqCacheLineOffset
  dataModule.io.writeReq.bits.wline := false.B
  
  // A newly allocated row is selected only by the free-entry one-hot mask.
  // Keep the merge/free index mux out of its metadata write enables.
  val sameBlockInflightMask = genSameBlockInflightMask(enqPTag)
  when (io.enq.fire) {
    when (canMerge) {
      // 合并到现有 entry
      cohCount(targetIdx) := 0.U
    }
    
    accessIdx(0).valid := true.B
    accessIdx(0).bits := targetIdx
  }
  for (i <- 0 until size) {
    // An invalid row has no owner. Sample dependency metadata independently
    // of enqueue ready/fire; on allocation this captures the same pre-edge
    // inflight set as the new tags, without the CAM/handshake enable chain.
    when (invalidMask(i)) {
      stateVec(i).w_sameblock_inflight := sameBlockInflightMask.orR
      waitInflightMask(i) := sameBlockInflightMask
    }
    when (io.enq.fire && !canMerge && freeOH(i)) {
      stateVec(i).state_valid := true.B
      cohCount(i) := 0.U
      ptag(i) := enqPTag
      vtag(i) := enqVTag
    }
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
  val (replayTimeoutIdxGen, replayTimeoutHasGen) = PriorityEncoderWithFlag(replayReadyMask)
  val replayTimeoutValid = RegNext(replayTimeoutHasGen, false.B)
  val replayTimeoutIdx = RegEnable(replayTimeoutIdxGen, replayTimeoutHasGen)
  // A preselection may outlive a launch or DCache response. Recheck ownership
  // without bringing the backoff zero comparison back into the SRAM cycle.
  val replayTimeoutHas = replayTimeoutValid &&
    w_timeout(replayTimeoutIdx) && stateVec(replayTimeoutIdx).state_valid &&
    stateVec(replayTimeoutIdx).state_inflight &&
    !stateVec(replayTimeoutIdx).w_sameblock_inflight &&
    !(io.dcacheResp.valid && io.dcacheResp.bits.id === replayTimeoutIdx)

  dontTouch(drainIdx)
  
  val ordinaryEvictionIdx = Mux(
    needDrain(sbuffer_state),
    drainIdx,
    Mux(cohHasTimeOut, cohTimeOutIdx, replaceIdx)
  )
  val ordinaryEvictionValid = Mux(
    needDrain(sbuffer_state),
    candidateVec(drainIdx),
    Mux(cohHasTimeOut, true.B, !hasInvalid && candidateHas)
  )
  val sbuffer_out_s0_selectIdx = Mux(replayTimeoutHas, replayTimeoutIdx, ordinaryEvictionIdx)
  val sbuffer_out_s0_selectValid = replayTimeoutHas || ordinaryEvictionValid
  
  assert(!(candidateVec(sbuffer_out_s0_selectIdx) &&
    !noSameBlockInflight(sbuffer_out_s0_selectIdx)))

  // Preselect all eviction sources before the SRAM cycle. The SRAM address
  // and enable then depend on registered state, not the age/eligibility tree.
  val sbuffer_out_s0_evictionIdx = RegEnable(
    sbuffer_out_s0_selectIdx,
    sbuffer_out_s0_selectValid
  )
  val sbuffer_out_s0_valid = RegInit(false.B)

  // S1: 挂起一个正在等待发送的 entry，配合同步读 SRAM
  val s1_valid = RegInit(false.B)
  val s1_idx   = Reg(UInt(SbufferIndexWidth.W))


  // Launch marks the selected entry inflight before S1 becomes visible.
  // Enqueue merges only into active entries, so it cannot modify this row.
  when (s1_valid) {
    assert(stateVec(s1_idx).isInflight(),
      "SBuffer S1 row must remain inflight and unavailable for merging")
  }

  val sbuffer_out_s0_responseKill = io.dcacheResp.valid &&
    (io.dcacheResp.bits.id === sbuffer_out_s0_evictionIdx)
  // A write owns the single-port SRAM and deasserts evictRead.ready.
  val sbuffer_out_s0_launch = sbuffer_out_s0_valid &&
    !sbuffer_out_s0_responseKill && !s1_valid
  val sbuffer_out_s0_read_fire = sbuffer_out_s0_launch && dataModule.io.evictRead.ready

  val advanceReplace = RegNext(
    sbuffer_out_s0_read_fire && !w_timeout(sbuffer_out_s0_evictionIdx), false.B)
  val launchedReplaceIdx = RegNext(sbuffer_out_s0_evictionIdx)
  when (advanceReplace) {
    replaceStartIdx := Mux(
      launchedReplaceIdx === (size - 1).U,
      0.U,
      launchedReplaceIdx + 1.U
    )
  }

  // The selector sees pre-edge state on a launch cycle. Clear the parked
  // selection after any launch; the next cycle selects from updated state.
  sbuffer_out_s0_valid := sbuffer_out_s0_selectValid && !sbuffer_out_s0_read_fire

  // SRAM address is the registered preselection; enable qualifies the read.
  dataModule.io.evictRead.idx := sbuffer_out_s0_evictionIdx
  dataModule.io.evictRead.en := sbuffer_out_s0_read_fire

  // 驱动 SRAM evict 读口（同步读：下一拍 data 生效）
  when (sbuffer_out_s0_read_fire) {
    stateVec(sbuffer_out_s0_evictionIdx).state_inflight := true.B
    w_timeout(sbuffer_out_s0_evictionIdx) := false.B
    s1_valid := true.B
    s1_idx   := sbuffer_out_s0_evictionIdx
  }

  val s1_data = DataHoldBypass(Cat(dataModule.io.evictRead.data.reverse), RegNext(sbuffer_out_s0_read_fire))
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
    accessIdx(1).valid := true.B
    accessIdx(1).bits := s1_idx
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

      when (resp_replay) {
        stateVec(resp_id).state_inflight := true.B
        w_timeout(resp_id) := true.B
        replayBackoff(resp_id) := (ReplayBackoffCycles - 1).U
      missqReplayCount(resp_id) := 0.U
    } .elsewhen (resp_hit || resp_refill_success) {
      stateVec(resp_id).state_inflight := false.B
      stateVec(resp_id).w_sameblock_inflight := false.B
      waitInflightMask(resp_id) := 0.U
      stateVec(resp_id).state_valid := false.B
      dataModule.io.maskFlushReq.valid := true.B
      dataModule.io.maskFlushReq.bits.wvec := UIntToOH(resp_id)
      w_timeout(resp_id) := false.B
      replayBackoff(resp_id) := 0.U
      missqReplayCount(resp_id) := 0.U
      

    } .otherwise {

    }
  }

  val completedOH = UIntToOH(completedIdx, size)
  for (i <- 0 until size) {
    val waitMaskHit = (waitInflightMask(i) & completedOH).orR
    val nextWaitMask = waitInflightMask(i) & ~completedOH
    when (completedValid && stateVec(i).w_sameblock_inflight &&
      stateVec(i).state_valid && waitMaskHit) {
      waitInflightMask(i) := nextWaitMask
      stateVec(i).w_sameblock_inflight := nextWaitMask.orR
    }
  }

  // Replay backoff timer; retain the expiry count for debug snapshots.
  for (i <- 0 until size) {
    when (w_timeout(i) && stateVec(i).state_valid && stateVec(i).state_inflight && (replayBackoff(i) =/= 0.U)) {
      replayBackoff(i) := replayBackoff(i) - 1.U
      when (replayBackoff(i) === 1.U) {
        // Keep the entry logically inflight to preserve same-block ordering
        // and forward uniqueness; the registered replay selector will retry
        // the entry once the backoff expires.
        missqReplayCount(i) := Mux(missqReplayCount(i) === "hFF".U, missqReplayCount(i), missqReplayCount(i) + 1.U)
      }
    }
  }
  
  // ========== 状态机更新 ==========
  val sbuffer_empty = invalidMask.asUInt.andR
  val empty = sbuffer_empty && !io.enq.valid
  
  io.empty := RegNext(empty)

  val debugControl = Wire(Vec(12, Bool()))
  debugControl(0) := io.enq.valid
  debugControl(1) := io.enq.ready
  debugControl(2) := io.dcache.valid
  debugControl(3) := io.dcache.ready
  debugControl(4) := io.dcacheResp.valid
  debugControl(5) := io.dcacheResp.bits.replay
  debugControl(6) := io.dcacheResp.bits.hit
  debugControl(7) := io.dcacheResp.bits.refill_success
  debugControl(8) := sbuffer_out_s0_read_fire
  debugControl(9) := sbuffer_out_s1_fire
  debugControl(10) := io.empty
  debugControl(11) := io.flush
  io.debug.state := sbuffer_state
  io.debug.entryValid := VecInit(stateVec.map(_.state_valid)).asUInt
  io.debug.entryInflight := VecInit(stateVec.map(_.state_inflight)).asUInt
  io.debug.entrySameBlock := VecInit(stateVec.map(_.w_sameblock_inflight)).asUInt
  io.debug.control := debugControl.asUInt
  io.debug.enqPaddr := io.enq.bits.paddr
  io.debug.enqData := io.enq.bits.data
  io.debug.enqMask := io.enq.bits.mask
  io.debug.dcachePaddr := io.dcache.bits.paddr
  io.debug.dcacheId := io.dcache.bits.id
  io.debug.responseId := io.dcacheResp.bits.id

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
  // A CAM preselection is reusable only if no ownership/tag update occurred
  // at the preceding edge. Reads already wait for queued physical writes.
  val forwardCamChanged = RegNext(
    io.enq.fire || io.dcacheResp.valid || sbuffer_out_s0_read_fire,
    true.B
  )
  // Keep the reason counters at the responder boundary.  `req.valid` cannot
  // be used here because LoadUnit asserts it only after this ready path has
  // succeeded; probeValid remains high while S1 is actually held.
  val forwardProbeBlocked = Wire(Vec(nFwdPorts, Bool()))
  val forwardProbeLookupInvalid = Wire(Vec(nFwdPorts, Bool()))
  val forwardProbeCamChanged = Wire(Vec(nFwdPorts, Bool()))
  val forwardProbeLookupStart = Wire(Vec(nFwdPorts, Bool()))
  val forwardProbeEnq = Wire(Vec(nFwdPorts, Bool()))
  val forwardProbeActiveRead = Wire(Vec(nFwdPorts, Bool()))
  val forwardProbeInflightRead = Wire(Vec(nFwdPorts, Bool()))
  val forwardProbeOther = Wire(Vec(nFwdPorts, Bool()))
  for (p <- 0 until nFwdPorts) {
    val forwardPaddr = io.forward(p).req.bits.paddr
    val forwardVaddr = io.forward(p).req.bits.vaddr
    val forwardSize  = io.forward(p).req.bits.size

    val forwardPTag = getPTag(forwardPaddr)
    val forwardVTag = getVTag(forwardVaddr)

    dontTouch(forwardPTag)
    dontTouch(forwardVTag)

    val virtualTagMatches = VecInit((0 until size).map(i =>
      vtag(i) === forwardVTag
    ))
    // Resolve the line CAM before accepting the request. The producer may
    // present bits before valid (LoadUnit valid depends on the joined ready),
    // so precompute continuously. lookupStart identifies the first S1 cycle;
    // the following cycle uses its registered CAM without a late address
    // comparison on the ready path.
    val activeForwardReadVec = VecInit((0 until size).map(i =>
      activeMask(i) && ptag(i) === forwardPTag
    ))
    val inflightForwardReadVec = VecInit((0 until size).map(i =>
      stateVec(i).isInflight() && ptag(i) === forwardPTag
    ))
    assert(PopCount(activeForwardReadVec) <= 1.U,
      "active forward cache-line candidate should be unique")
    assert(PopCount(inflightForwardReadVec) <= 1.U,
      "inflight forward cache-line candidate should be unique")
    // Register physical and virtual comparisons in parallel. Join them in
    // the mask-select cycle, so late translated PADDR does not also traverse
    // virtual-tag/state qualification before reaching the lookup registers.
    val lookupActiveReadVec = RegNext(activeForwardReadVec)
    val lookupInflightReadVec = RegNext(inflightForwardReadVec)
    val lookupVirtualTagMatches = RegNext(virtualTagMatches)
    val lookupActiveMaskVec = VecInit((0 until size).map(i =>
      lookupActiveReadVec(i) && lookupVirtualTagMatches(i)))
    val lookupInflightMaskVec = VecInit((0 until size).map(i =>
      lookupInflightReadVec(i) && lookupVirtualTagMatches(i)))
    val activeForwardReadIdx = RegNext(OHToUInt(activeForwardReadVec.asUInt))
    val inflightForwardReadIdx = RegNext(OHToUInt(inflightForwardReadVec.asUInt))
    val lookupPTag = RegNext(forwardPTag)
    val lookupVTag = RegNext(forwardVTag)
    val lookupValid = RegNext(true.B, false.B)
    val lookupMatches = lookupValid && !forwardCamChanged && !io.forward(p).lookupStart
    val activeForwardMaskSelected = Mux1H(lookupActiveMaskVec,
      (0 until size).map(i => mask(i).asUInt))
    val inflightForwardMaskSelected = Mux1H(lookupInflightMaskVec,
      (0 until size).map(i => mask(i).asUInt))

    // SBufferData gives writes priority on its single RW ports.
    io.forward(p).req.ready := lookupMatches && !io.enq.valid && dataModule.io.fwdRead(p).active.ready &&
      dataModule.io.fwdRead(p).inflight.ready
    forwardProbeBlocked(p) := io.forward(p).probeValid && !io.forward(p).req.ready
    // Priority makes this a disjoint attribution of the ready expression.
    forwardProbeLookupInvalid(p) := io.forward(p).probeValid && !lookupValid
    forwardProbeCamChanged(p) := io.forward(p).probeValid && lookupValid && forwardCamChanged
    forwardProbeLookupStart(p) := io.forward(p).probeValid && lookupValid &&
      !forwardCamChanged && io.forward(p).lookupStart
    forwardProbeEnq(p) := io.forward(p).probeValid && lookupMatches && io.enq.valid
    forwardProbeActiveRead(p) := io.forward(p).probeValid && lookupMatches &&
      !io.enq.valid && !dataModule.io.fwdRead(p).active.ready
    forwardProbeInflightRead(p) := io.forward(p).probeValid && lookupMatches &&
      !io.enq.valid && dataModule.io.fwdRead(p).active.ready &&
      !dataModule.io.fwdRead(p).inflight.ready
    forwardProbeOther(p) := forwardProbeBlocked(p) &&
      !forwardProbeLookupInvalid(p) && !forwardProbeCamChanged(p) &&
      !forwardProbeLookupStart(p) && !forwardProbeEnq(p) &&
      !forwardProbeActiveRead(p) && !forwardProbeInflightRead(p)
    val f0_fire = io.forward(p).req.fire
    when (f0_fire) {
      assert(lookupPTag === forwardPTag && lookupVTag === forwardVTag,
        "SBuffer forwarding address changed without a lookupStart cycle")
    }

    // Select and clip the byte masks before the existing F1 edge. The SRAM
    // data arrives in F1; its byte-source controls must not repeat a 64-byte
    // mask selection followed by hit reduction in that response cycle.
    val expectedForwardMask = MuxLookup(forwardSize, 0.U(8.W))(Seq(
      0.U -> "h01".U(8.W),
      1.U -> "h03".U(8.W),
      2.U -> "h0f".U(8.W),
      3.U -> "hff".U(8.W)
    ))
    val activeForwardWindow =
      (activeForwardMaskSelected >> forwardPaddr(OffsetWidth - 1, 0))(7, 0) & expectedForwardMask
    val inflightForwardWindow =
      (inflightForwardMaskSelected >> forwardPaddr(OffsetWidth - 1, 0))(7, 0) & expectedForwardMask

    // Response latency remains one cycle after req.fire.
    val f1_valid = RegNext(f0_fire, init = false.B)
    val f1_paddr = RegNext(forwardPaddr)
    val activeForwardMaskSnapshot = RegNext(activeForwardWindow)
    val inflightForwardMaskSnapshot = RegNext(inflightForwardWindow)
    val f1_hit = RegNext((activeForwardWindow | inflightForwardWindow).orR)

    dontTouch(f0_fire)
    // 发起同步读：active / inflight 两个候选各读一路
    dataModule.io.fwdRead(p).active.en := activeMask.asUInt.orR
    dataModule.io.fwdRead(p).active.idx := activeForwardReadIdx
    dataModule.io.fwdRead(p).inflight.en :=
      VecInit(stateVec.map(_.isInflight())).asUInt.orR
    dataModule.io.fwdRead(p).inflight.idx := inflightForwardReadIdx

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
      val activeByteCovered = activeForwardMaskSnapshot(i)
      val inflightByteCovered = inflightForwardMaskSnapshot(i)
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

    val forwardData = Cat(forwardDataBytes.reverse)
    val forwardMask = forwardMaskBytes.asUInt

    io.forward(p).resp.valid := f1_valid 
    io.forward(p).resp.bits.hit := f1_hit
    io.forward(p).resp.bits.data_ready := forwardReadyBytes
    io.forward(p).resp.bits.data := forwardData
    io.forward(p).resp.bits.mask := forwardMask
    io.forward(p).resp.bits.stq_idx := 0.U
  }

  superscalar.perf.PerformanceAnalysis.observe("sbuffer_forward", Seq(
    "blocked" -> PopCount(forwardProbeBlocked).asUInt,
    "lookup_invalid" -> PopCount(forwardProbeLookupInvalid).asUInt,
    "cam_changed" -> PopCount(forwardProbeCamChanged).asUInt,
    "lookup_start" -> PopCount(forwardProbeLookupStart).asUInt,
    "enq_conflict" -> PopCount(forwardProbeEnq).asUInt,
    "active_read_not_ready" -> PopCount(forwardProbeActiveRead).asUInt,
    "inflight_read_not_ready" -> PopCount(forwardProbeInflightRead).asUInt,
    "other" -> PopCount(forwardProbeOther).asUInt
  ))
  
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
