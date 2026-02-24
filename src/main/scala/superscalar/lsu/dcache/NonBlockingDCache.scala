package superscalar.lsu.dcache

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.backend.BackendParams
import superscalar.lsu._
import bus.simplebus._
import utility.DataHoldBypass
import difftest.common.FileControl.write

/**
 * 
 * 
 */
class NonBlockingDCache(params: NonBlockingDCacheParams = NonBlockingDCacheParams())(implicit p: Parameters) extends SSModule {
  private val backendParams = BackendParams()
  val io = IO(new Bundle {
    // Load 接口（来自 LoadUnit）
    val load = Vec(params.nLoadPipes, Flipped(new DCacheLoadIO(params)))
    
    // Store 接口（来自 SBuffer）
    val store = Flipped(Decoupled(new DCacheStoreReq))
    val storeResp = Output(Valid(new Bundle {
      val id = UInt(log2Ceil(backendParams.sbufferSize).W)
      val miss = Bool()
    }))
    
    // 内存侧接口：SimpleBus
    val mem = new SimpleBusUC(idBits = ssParams.idBits)
    
    // Flush 信号
    val flush = Input(Bool())
    
    // 性能计数器
    val perf = Output(new Bundle {
      val load_hit = UInt(params.nLoadPipes.W)
      val load_miss = UInt(params.nLoadPipes.W)
      val store_hit = Bool()
      val store_miss = Bool()
    })

    // 向 LSU/LoadQueue 暴露 MissQueue 的状态，用于 replay gating 等
    val fromMissQueue = Output(new FromMissQueueIO)
  })
  
  import params._
  
  // ========== 缓存存储 ==========
  // Tag 数组
  // FIX:tag_array也需要加入bypass
  val tagArray = SyncReadMem(nSets, Vec(nWays, UInt(tagBits.W)))
  
  // Data 数组（分 bank）：
  //  - 物理组织仍然是按 bank 分开的 SyncReadMem
  //  - 对外接口上，根据不同使用者（LoadPipe / MainPipe）返回不同粒度的数据
  val dataArrayBanks = Seq.fill(nBanks)(SyncReadMem(nSets, Vec(nWays, UInt(wordBits.W))))

  val bypassDataArray = WireInit(VecInit.fill(nBanks)(0.U(wordBits.W)))
  val bypassWay = WireInit(0.U(log2Ceil(nWays).W))
  val bypassSet = WireInit(0.U(indexBits.W))
  val lastWriteValid = RegInit(false.B)
  
  // Meta 数组（coherence state）
  val metaArray = Reg(Vec(nSets, Vec(nWays, UInt(2.W))))
  // 2'b00 Nothing (invalid)
  // 2'b01 Branch (shared)
  // 2'b10 Trunk (exclusive)
  // 2'b11 Dirty (modified)
  
  // Valid bit 数组
  val validArray = RegInit(VecInit.fill(nSets)(VecInit.fill(nWays)(false.B)))

  dontTouch(validArray)
  
  // Dirty bit 数组
  val dirtyArray = RegInit(VecInit.fill(nSets)(0.U((nWays).W)))
  
  // ========== PLRU 替换器 ==========
  val replacer = PLRUReplacer(nSets, nWays)
  
  // ========== LoadPipe 实例化 ==========
  val loadPipes = Seq.fill(nLoadPipes)(Module(new LoadPipe(params)))
  val mainPipe = Module(new MainPipe(params))
  
  // 连接 LoadPipe
  // 读取 meta ， data
  for (i <- 0 until nLoadPipes) {
    // 请求接口
    loadPipes(i).io.req <> io.load(i)
    
    // Tag 数组读接口
    loadPipes(i).io.tagArray_read.resp := tagArray.read(
      loadPipes(i).io.tagArray_read.req.bits,
      loadPipes(i).io.tagArray_read.req.valid
    )
    
    // Data 数组读接口：LoadPipe 只需要单个 bank，根据地址中的 bank 选择
    val lp_bank_idx = loadPipes(i).io.dataArray_read.req.bits(log2Ceil(nBanks)-1, 0)
    val lp_set_idx  = loadPipes(i).io.dataArray_read.req.bits(log2Ceil(nBanks)+indexBits-1, log2Ceil(nBanks))
    val lp_hit_way_idx  = loadPipes(i).io.dataArray_read.req.bits(log2Ceil(nBanks)+indexBits+log2Ceil(nWays)-1, log2Ceil(nBanks)+indexBits)

    val lp_bank_rdata_all = Wire(Vec(nBanks, UInt(wordBits.W)))

    dontTouch(lp_bank_rdata_all)
    dontTouch(lp_hit_way_idx)
    dontTouch(lp_set_idx)
    dontTouch(lp_bank_idx)


    val lp_bypass_valid = ((lastWriteValid || mainPipe.io.dataArray_write.valid)) && (bypassSet === lp_set_idx) && (bypassWay === lp_hit_way_idx)


    for (b <- 0 until nBanks) {

      val lp_hit_way_idx_reg = RegEnable(lp_hit_way_idx,loadPipes(i).io.dataArray_read.req.valid)

      lp_bank_rdata_all(b) := dataArrayBanks(b).read(
        lp_set_idx,
        loadPipes(i).io.dataArray_read.req.valid && (lp_bank_idx === b.U)
      )(lp_hit_way_idx_reg)
    }

    val lp_bank_idx_reg = RegEnable(lp_bank_idx,loadPipes(i).io.dataArray_read.req.valid)

    // 根据 bank 选择对应读结果
    loadPipes(i).io.dataArray_read.resp := Mux1H(UIntToOH(lp_bank_idx_reg),Mux(lp_bypass_valid,bypassDataArray  , lp_bank_rdata_all))

    
    // Valid bit 数组查询
    loadPipes(i).io.validArray_check.resp := validArray(loadPipes(i).io.validArray_check.set)
    
    // Meta 数组读接口
    loadPipes(i).io.metaArray_read.meta := metaArray(loadPipes(i).io.metaArray_read.set);
    
    // PLRU 更新接口
    when (loadPipes(i).io.plru_update.valid) {
      replacer.io.access.valid := true.B
      replacer.io.access.set := loadPipes(i).io.plru_update.set
      replacer.io.access.way := loadPipes(i).io.plru_update.way
    }
    
    // Flush 信号
    // loadPipes(i).io.flush := io.flush
  }
  
  // ========== MissQueue 实例化 ==========
  val missQueue = Module(new MissQueue(params))
  
  // 连接 LoadPipe 到 MissQueue
  for (i <- 0 until nLoadPipes) {
    missQueue.io.load_alloc(i) <> loadPipes(i).io.mshr_alloc
    missQueue.io.toLoadUnit.mshr_id <> loadPipes(i).io.mshr_id
    
    // MSHR 前递：将 LoadPipe s2 阶段的物理地址发送给 MissQueue 查询
    // MissQueue 会检查是否有匹配的 refill 数据并返回
    missQueue.io.forward(i).paddr := loadPipes(i).io.mshr_forward.req_paddr
    
    // 连接 MissQueue 的前递结果到 LoadPipe
    loadPipes(i).io.mshr_forward.resp_valid := missQueue.io.forward(i).valid
    loadPipes(i).io.mshr_forward.resp_data := missQueue.io.forward(i).data
  }

  
  // Store miss 分配（从 MainPipe 连接）
  // 注意：Store miss 由 MainPipe 检测后分配到 MissQueue
  missQueue.io.store_alloc <> mainPipe.io.store_miss_alloc
  
  // Flush 信号
  missQueue.io.flush := io.flush

  // 向上层暴露 MissQueue 的 MSHR ready 信息
  io.fromMissQueue.mshr_ready := missQueue.io.mshr_ready
  io.fromMissQueue.refill_valid := missQueue.io.mshr_ready.asUInt.orR
  
  // ========== MainPipe 实例化 ==========

  missQueue.io.fromMainPipe <> mainPipe.io.toMissQueue
  mainPipe.io.refill_data := missQueue.io.refill_data
  
  // 连接 MissQueue 到 MainPipe
  mainPipe.io.refill_req <> missQueue.io.refill_req
  missQueue.io.refill_resp <> mainPipe.io.refill_resp


  // ========== Store 接口连接 ==========
  // 将 Store 请求转换为 MainPipe 格式
  mainPipe.io.store_req.valid := io.store.valid
  mainPipe.io.store_req.bits.paddr := io.store.bits.paddr
  
  // 将 cache line 数据转换为 word 数组
  val store_data_words = Wire(Vec(wordsPerBlock, UInt(wordBits.W)))
  for (i <- 0 until wordsPerBlock) {
    store_data_words(i) := io.store.bits.data((i+1)*wordBits-1, i*wordBits)
  }
  mainPipe.io.store_req.bits.data := store_data_words
  mainPipe.io.store_req.bits.mask := io.store.bits.mask
  mainPipe.io.store_req.bits.id := io.store.bits.id
  
  io.store.ready := mainPipe.io.store_req.ready
  
  // Store 响应：向上层返回命中/未命中以及对应 SBuffer id
  io.storeResp.valid := mainPipe.io.store_resp.valid
  io.storeResp.bits.id := mainPipe.io.store_resp.bits.id
  io.storeResp.bits.miss := !mainPipe.io.store_resp.bits.success
  
  // Flush 信号
  mainPipe.io.flush := io.flush
  
  // ========== WritebackQueue 实例化 ==========
  val writebackQueue = Module(new WritebackQueue(params))
  
  // 连接 MainPipe 到 WritebackQueue
  writebackQueue.io.req <> mainPipe.io.wb_req
  
  // 连接 WritebackQueue 地址冲突检查到 MissQueue
  missQueue.io.wbq_block_addr := writebackQueue.io.block_addr
  
  // Flush 信号
  writebackQueue.io.flush := io.flush
  
  // ========== ProbeQueue 实例化 ==========
  val probeQueue = Module(new ProbeQueue(params))
  
  // 连接 ProbeQueue 到 MainPipe
  mainPipe.io.probe_req <> probeQueue.io.pipe_req
  probeQueue.io.pipe_resp <> mainPipe.io.probe_resp
  
  // Probe 请求（暂时不连接，等待 TileLink 接口）
  probeQueue.io.mem_probe.valid := false.B
  probeQueue.io.mem_probe.bits := DontCare
  
  // Flush 信号
  probeQueue.io.flush := io.flush
  
  // ========== 连接 MainPipe 到缓存数组 ==========
  // Tag 数组读接口
  mainPipe.io.tagArray_read.resp := tagArray.read(
    mainPipe.io.tagArray_read.req.bits,
    mainPipe.io.tagArray_read.req.valid
  )
  
  // Tag 数组写接口
  val way_mask = UIntToOH(mainPipe.io.tagArray_write.way)
  when (mainPipe.io.tagArray_write.valid) {
    tagArray.write(
      mainPipe.io.tagArray_write.set,
      VecInit.fill(nWays)(mainPipe.io.tagArray_write.tag),
      way_mask.asBools
    )
  }
  
  // Data 数组读接口
  // MainPipe 需要一整行（所有 bank）、单一路的数据：
  // read.req.bits = {set, way}，这里在每个 bank 上读出 Vec(nWays, UInt)，再根据 way 选出一个 word
  val mp_way_idx = mainPipe.io.dataArray_read.req.bits(log2Ceil(nWays)-1, 0)
  val mp_set_idx = mainPipe.io.dataArray_read.req.bits(indexBits + log2Ceil(nWays) - 1, log2Ceil(nWays))
  val mp_bank_rdata_all = Wire(Vec(nBanks, UInt(wordBits.W)))

  val mainpipe_bypass_valid = ((lastWriteValid || mainPipe.io.dataArray_write.valid) && (bypassSet === mp_set_idx) && (bypassWay === mp_way_idx)) 

  for (b <- 0 until nBanks) {
    val mp_way_idx_reg = RegEnable(mp_way_idx,mainPipe.io.dataArray_read.req.valid)
    val lineDataPerWay = dataArrayBanks(b).read(
      mp_set_idx,
      mainPipe.io.dataArray_read.req.valid
    ) // Vec(nWays, UInt)
    mp_bank_rdata_all(b) := lineDataPerWay(mp_way_idx_reg)
  }
  
  mainPipe.io.dataArray_read.resp :=Mux(mainpipe_bypass_valid, bypassDataArray.asTypeOf(mainPipe.io.dataArray_read.resp), mp_bank_rdata_all.asTypeOf(mainPipe.io.dataArray_read.resp))
  
  // Data 数组写接口：根据 bank 选择对应的 bank memory
  when (mainPipe.io.dataArray_write.valid) {
    val write_set  = mainPipe.io.dataArray_write.set
    for (b <- 0 until nBanks) {
      // 从 MainPipe 打包的整行数据中按 bank 取出对应的 word
      val bank_data = mainPipe.io.dataArray_write.data((b+1)*wordBits-1, b*wordBits)
      val way_mask = UIntToOH(mainPipe.io.dataArray_write.way)
      val way_data = VecInit(Seq.fill(nWays)(bank_data))
      dataArrayBanks(b).write(write_set, way_data, way_mask.asBools)
    }
  }

  bypassDataArray := DataHoldBypass(mainPipe.io.dataArray_write.data.asTypeOf(bypassDataArray),mainPipe.io.dataArray_write.valid)
  bypassWay := DataHoldBypass(mainPipe.io.dataArray_write.way,mainPipe.io.dataArray_write.valid)
  bypassSet := DataHoldBypass(mainPipe.io.dataArray_write.set,mainPipe.io.dataArray_write.valid)
  lastWriteValid := RegNext(mainPipe.io.dataArray_write.valid)

  
  // Meta 数组读接口
  mainPipe.io.metaArray_read.meta := metaArray(mainPipe.io.metaArray_read.set)
  
  // Meta 数组写接口
  when (mainPipe.io.metaArray_write.valid) {
    metaArray(mainPipe.io.metaArray_write.set)(mainPipe.io.metaArray_write.way) := 
      mainPipe.io.metaArray_write.meta
  }
  
  // Valid bit 数组写接口
  when (mainPipe.io.validArray_write.valid) {
    val set_idx = mainPipe.io.validArray_write.set
    val way_idx = mainPipe.io.validArray_write.way
    validArray(set_idx)(way_idx) := mainPipe.io.validArray_write.data
  }
  

  replacer.io <> DontCare
  // 连接 PLRU 到 MainPipe
  mainPipe.io.plru_victim.way := replacer.io.victim.way
  replacer.io.victim.set := mainPipe.io.plru_victim.set
  
  when (mainPipe.io.plru_update.valid) {
    replacer.io.access.valid := true.B
    replacer.io.access.set := mainPipe.io.plru_update.set
    replacer.io.access.way := mainPipe.io.plru_update.way
  }
  
  // ========== 内存接口（SimpleBus）==========
  // 将 MissQueue(refill readBurst) 与 WritebackQueue(writeBurst) 复用到同一个 SimpleBus 口上。
  // 采用单 inflight（一次只允许一个事务）避免乱序/多 outstanding 带来的复杂度。
  val s_idle :: s_wb_send :: s_wb_wait_resp ::s_mq_send ::s_mq_wait_resp :: Nil = Enum(5)
  val memState = RegInit(s_idle)

  val wb_base_addr = Reg(UInt(PAddrBits.W))
  val wb_data = Reg(Vec(wordsPerBlock, UInt(wordBits.W)))
  val wb_beat = RegInit(0.U(log2Ceil(wordsPerBlock).W))

  val mem_req = WireInit(0.U.asTypeOf(new SimpleBusReqBundle(userBits = 0, addrBits = PAddrBits, idBits = ssParams.idBits)))

  // MissQueue 默认未握手
  missQueue.io.mem_acquire.ready := false.B
  // GrantAck（简化版，直接连接）
  missQueue.io.mem_finish.ready := true.B
  // L2 hint（简化版，暂不实现）
  missQueue.io.l2_hint.valid := false.B
  missQueue.io.l2_hint.bits := DontCare
  

  // todo: 这段操作主要还是因为没有支持oudtanding的内存接口,后面支持了就不用这样了
  // MissQueue grant：来自 read 响应
  val bus_is_read_resp = io.mem.resp.valid && memState === s_mq_wait_resp
  missQueue.io.mem_grant.valid := bus_is_read_resp
  missQueue.io.mem_grant.bits.data := io.mem.resp.bits.rdata
  missQueue.io.mem_grant.bits.is_first := true.B
  missQueue.io.mem_grant.bits.is_last := io.mem.resp.bits.isReadLast
  missQueue.io.mem_grant.bits.id := io.mem.resp.bits.id.getOrElse(0.U)
  dontTouch(missQueue.io.mem_grant)

  // WBQ ack：来自 writeResp
  writebackQueue.io.mem_grant.valid := io.mem.resp.valid && memState === s_wb_wait_resp
  writebackQueue.io.mem_grant.bits.dummy := true.B

  // resp ready：read -> MissQueue ready；write -> WBQ ready
  // io.mem.resp.ready := Mux(io.mem.resp.bits.isWriteResp, writebackQueue.io.mem_grant.ready, missQueue.io.mem_grant.ready)

  // WritebackQueue：ProbeAck(cmd=1) 无需走内存，直接 ready 让其 fire
  val wbq_is_probeack = writebackQueue.io.mem_release.valid && !(writebackQueue.io.mem_release.bits.is_release)
  val wbq_is_release  = writebackQueue.io.mem_release.valid && (writebackQueue.io.mem_release.bits.is_release)

  writebackQueue.io.mem_release.ready := (memState === s_idle) && (wbq_is_probeack || (!missQueue.io.mem_acquire.valid && wbq_is_release))

  missQueue.io.mem_acquire.ready := io.mem.req.ready && (memState === s_idle)

  io.mem.resp.ready := Mux(memState === s_wb_wait_resp, writebackQueue.io.mem_grant.ready, 
                            Mux(memState === s_mq_wait_resp, missQueue.io.mem_grant.ready, false.B))

  io.mem.req.valid := (memState === s_idle) && (missQueue.io.mem_acquire.valid || (wbq_is_release && writebackQueue.io.mem_release.valid))

  switch (memState) {
    is (s_idle) {
      when (wbq_is_probeack && writebackQueue.io.mem_release.fire) {

      } .elsewhen (missQueue.io.mem_acquire.valid) {
        mem_req.addr := missQueue.io.mem_acquire.bits.paddr
        mem_req.cmd := SimpleBusCmd.readBurst
        mem_req.size := 3.U
        mem_req.id.foreach(_ := missQueue.io.mem_acquire.bits.id)
        when(missQueue.io.mem_acquire.fire) {
          memState := s_mq_wait_resp
        }
      } .elsewhen (wbq_is_release && writebackQueue.io.mem_release.valid) {

        mem_req.addr := writebackQueue.io.mem_release.bits.paddr
        mem_req.cmd := writebackQueue.io.mem_release.bits.cmd
        mem_req.size := 3.U // 8 bytes per beat
        mem_req.wmask := "hFF".U
        mem_req.wdata := writebackQueue.io.mem_release.bits.data
        mem_req.id.foreach(_ := 0.U)

        when(writebackQueue.io.mem_release.bits.last && writebackQueue.io.mem_release.fire) {
          memState := s_wb_wait_resp
        }
      }
    }
    is (s_wb_wait_resp) {
      when (io.mem.resp.fire) {
        memState := s_idle
      }
    }

    is (s_mq_wait_resp) {
      when (io.mem.resp.fire && io.mem.resp.bits.isReadLast) {
        memState := s_idle
      }
    }
  }

  io.mem.req.bits <> mem_req
  
  
  // ========== Store 接口已连接到 MainPipe ==========
  // Store ready 信号已在上面连接
  
  // ========== 性能计数器 ==========
  io.perf.load_hit := VecInit(loadPipes.map(_.io.perf.hit)).asUInt
  io.perf.load_miss := VecInit(loadPipes.map(_.io.perf.miss)).asUInt
  io.perf.store_hit := mainPipe.io.store_resp.valid && mainPipe.io.store_resp.bits.success
  io.perf.store_miss := mainPipe.io.store_resp.valid && !mainPipe.io.store_resp.bits.success
  
  // ========== 调试信息 ==========
  for (i <- 0 until nLoadPipes) {
    when (loadPipes(i).io.perf.hit) {
      // printf(p"[DCache] LoadPipe[$i] Hit\n")
    }
    when (loadPipes(i).io.perf.miss) {
      // printf(p"[DCache] LoadPipe[$i] Miss\n")
    }
  }

}

object NonBlockingDCache {
  def apply(params: NonBlockingDCacheParams = NonBlockingDCacheParams())(implicit p: Parameters): NonBlockingDCache = {
    Module(new NonBlockingDCache(params))
  }
}
