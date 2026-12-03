package superscalar.lsu.dcache

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.backend.BackendParams
import superscalar.lsu._
import freechips.rocketchip.tilelink._
import bus.tilelink._
import utility.DataHoldBypass
import superscalar.RedirectBundle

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
    val atomicReq = Flipped(Decoupled(new DCacheAtomicReq))
    val atomicResp = Output(Valid(new DCacheAtomicResp(params)))
    val lrscHold = Input(Bool())
    val storeResp = Output(Valid(new Bundle {
      val id = UInt(log2Ceil(backendParams.sbufferSize).W)
      val hit = Bool()
      val refill_success = Bool()
      val replay = Bool()
    }))
    
    val mem = new TLBundle(SSTileLink.dmemBundleParams(ssParams.idBits))
    
    // Flush 信号
    val flush = Input(Bool())
    val redirect = Input(Valid(new RedirectBundle))
    
    // 性能计数器
    val perf = Output(new Bundle {
      val load_hit = UInt(params.nLoadPipes.W)
      val load_miss = UInt(params.nLoadPipes.W)
      val store_hit = Bool()
      val store_miss = Bool()
    })

    // 向 LSU/LoadQueue 暴露 MissQueue 的状态，用于 replay gating 等
    val fromMissQueue = Output(new FromMissQueueIO)

    val debugSnapshot = Input(Bool())
  })
  
  import params._

  // `io.flush` is driven by backend redirects. It can be used to squash
  // CPU-originated transient work, but it must not drop coherence traffic
  // that has already been accepted from TileLink or is waiting for a reply.
  val pipelineFlush = io.flush
  val coherenceFlush = false.B
  
  // ========== 缓存存储 ==========
  // Tag 数组
  // FIX:tag_array也需要加入bypass
  val tagArray = SyncReadMem(nSets, Vec(nWays, UInt(tagBits.W)))
  
  // Data 数组（分 bank）：
  //  - 物理组织仍然是按 bank 分开的 SyncReadMem
  //  - 对外接口上，根据不同使用者（LoadPipe / MainPipe）返回不同粒度的数据
  val dataArrayBanks = Seq.fill(nBanks)(SyncReadMem(nSets, Vec(nWays, UInt(wordBits.W))))

  // Meta 数组（coherence state）
  // It has one write port and the same one-cycle read contract as tagArray,
  // so it can use a small SRAM row (one set contains all ways) when selected.
  val useSramMeta = ssParams.storageType.isSram
  val singlePortedDataArray = ssParams.storageType.isSram
  val metaArrayReg = if (useSramMeta) None
    else Some(RegInit(VecInit.fill(nSets)(VecInit.fill(nWays)(0.U(2.W)))))
  val metaArraySram = if (useSramMeta) Some(
    SyncReadMem(nSets, Vec(nWays, UInt(2.W)), SyncReadMem.WriteFirst)
  ) else None
  // SyncReadMem has no reset value. Clear every row after reset, like the
  // reset sweep used by XiangShan's SRAM metadata arrays.
  val metaResetCounter = if (useSramMeta) Some(
    RegInit(0.U(log2Ceil(nSets + 1).W))
  ) else None
  val metaResetting = if (useSramMeta) {
    metaResetCounter.get < nSets.U
  } else false.B
  // A request accepted in the last sweep cycle has its synchronous response
  // one cycle later, after metaResetting has already deasserted. Keep that
  // response invalid as well so no pre-sweep SRAM contents can be observed.
  val metaResettingPrev = if (useSramMeta) {
    Some(RegNext(metaResetting, init = true.B))
  } else None
  if (useSramMeta) {
    when (metaResetting) {
      metaResetCounter.get := metaResetCounter.get + 1.U
    }
  }
  // 2'b00 Nothing (invalid)
  // 2'b01 Branch (shared)
  // 2'b10 Trunk (exclusive)
  // 2'b11 Dirty (modified)
  
  // ========== PLRU 替换器 ==========
  val replacer = PLRUReplacer(nSets, nWays)
  
  // ========== LoadPipe 实例化 ==========
  val loadPipes = Seq.tabulate(nLoadPipes)(i => Module(new LoadPipe(params, i)))
  val mainPipe = Module(new MainPipe(params))
  // Defaults must precede both load and MainPipe updates. A late DontCare
  // overwrites the load updates and leaves replacement enabled on idle cycles.
  replacer.io.access.valid := false.B
  replacer.io.access.set := 0.U
  replacer.io.access.way := 0.U

  val metaReadArbiter = if (useSramMeta) {
    Some(Module(new RRArbiter(UInt(indexBits.W), nLoadPipes + 1)))
  } else None
  if (useSramMeta) {
    val arbiter = metaReadArbiter.get
    for (i <- 0 until nLoadPipes) {
      // A load consumes tag/meta and data as one S0 transaction.  When the
      // data array is single ported, do not let the meta arbiter consume a
      // request for which the data side is not also requesting; otherwise the
      // two independent arbiters can accept different owners in the same
      // cycle and permanently phase-lock in opposite directions.
      arbiter.io.in(i).valid := loadPipes(i).io.metaArray_read.want &&
        (if (singlePortedDataArray) loadPipes(i).io.dataArray_read.want else true.B)
      arbiter.io.in(i).bits := loadPipes(i).io.metaArray_read.req.bits
      loadPipes(i).io.metaArray_read.ready := arbiter.io.in(i).ready
      loadPipes(i).io.tagArray_read.ready := arbiter.io.in(i).ready
    }
    arbiter.io.in(nLoadPipes).valid := mainPipe.io.metaArray_read.want &&
      (if (singlePortedDataArray) mainPipe.io.dataArray_read.want else true.B)
    arbiter.io.in(nLoadPipes).bits := mainPipe.io.metaArray_read.req.bits
    mainPipe.io.metaArray_read.ready := arbiter.io.in(nLoadPipes).ready
    mainPipe.io.tagArray_read.ready := arbiter.io.in(nLoadPipes).ready
    // Tag and meta lookups use the same S0 request and owner. In SRAM mode,
    // a tag refill takes the tag port and stalls both pipelines' next lookup.
    arbiter.io.out.ready := !metaResetting &&
      !mainPipe.io.metaArray_write.valid && !mainPipe.io.tagArray_write.valid &&
      (if (singlePortedDataArray) !mainPipe.io.dataArray_write.valid else true.B)
  } else {
    loadPipes.foreach(_.io.metaArray_read.ready := true.B)
    loadPipes.foreach(_.io.tagArray_read.ready := true.B)
    mainPipe.io.metaArray_read.ready := true.B
    mainPipe.io.tagArray_read.ready := true.B
  }

  if (useSramMeta) {
    val arbiter = metaReadArbiter.get
    val tagWrite = mainPipe.io.tagArray_write
    val tagReadData = tagArray.readWrite(
      Mux(tagWrite.valid, tagWrite.set, arbiter.io.out.bits),
      VecInit.fill(nWays)(tagWrite.tag),
      UIntToOH(tagWrite.way, nWays).asBools,
      tagWrite.valid || arbiter.io.out.fire,
      tagWrite.valid
    )
    val tagReadOwner = RegInit(0.U(log2Ceil(nLoadPipes + 1).W))
    when (arbiter.io.out.fire) {
      tagReadOwner := PriorityEncoder(VecInit(arbiter.io.in.map(_.fire)))
    }
    for (i <- 0 until nLoadPipes) {
      loadPipes(i).io.tagArray_read.resp := Mux(
        tagReadOwner === i.U,
        tagReadData,
        0.U.asTypeOf(tagReadData)
      )
    }
    mainPipe.io.tagArray_read.resp := Mux(
      tagReadOwner === nLoadPipes.U,
      tagReadData,
      0.U.asTypeOf(tagReadData)
    )
  } else {
    for (i <- 0 until nLoadPipes) {
      loadPipes(i).io.tagArray_read.resp := tagArray.read(
        loadPipes(i).io.tagArray_read.req.bits,
        loadPipes(i).io.tagArray_read.req.valid
      )
    }
    mainPipe.io.tagArray_read.resp := tagArray.read(
      mainPipe.io.tagArray_read.req.bits,
      mainPipe.io.tagArray_read.req.valid
    )
    when (mainPipe.io.tagArray_write.valid) {
      tagArray.write(
        mainPipe.io.tagArray_write.set,
        VecInit.fill(nWays)(mainPipe.io.tagArray_write.tag),
        UIntToOH(mainPipe.io.tagArray_write.way, nWays).asBools
      )
    }
  }

  // In SRAM mode every data bank has one physical read/write port. MainPipe
  // reads all banks for a line, while a LoadPipe hit reads one bank. Arbitrate
  // those requests as one transaction. A LoadPipe that loses the grant
  // reports replay in S2; MainPipe still waits for its grant. Each successful
  // reader consumes the one-cycle SRAM result using
  // the bank/way selectors it latched when its own request fired.
  val dataReadReqWidth = indexBits + log2Ceil(nBanks) + log2Ceil(nWays)
  val dataReadArbiter = if (singlePortedDataArray) {
    Some(Module(new RRArbiter(UInt((dataReadReqWidth + 1).W), nLoadPipes + 1)))
  } else None
  val sharedDataArrayReadData = Wire(Vec(nBanks, Vec(nWays, UInt(wordBits.W))))
  sharedDataArrayReadData := 0.U.asTypeOf(sharedDataArrayReadData)

  if (singlePortedDataArray) {
    val arbiter = dataReadArbiter.get
    val bankBits = log2Ceil(nBanks)
    val wayBits = log2Ceil(nWays)
    val mainReqWidth = indexBits + wayBits

    for (i <- 0 until nLoadPipes) {
      val req = loadPipes(i).io.dataArray_read.req.bits
      // The metadata arbiter is the transaction owner.  Restrict the data
      // arbiter to that owner so tag/meta and data cannot be accepted for
      // different requests in one cycle.
      arbiter.io.in(i).valid := loadPipes(i).io.dataArray_read.want &&
        metaReadArbiter.get.io.out.fire &&
        (metaReadArbiter.get.io.chosen === i.U)
      arbiter.io.in(i).bits := Cat(false.B, req)
      loadPipes(i).io.dataArray_read.ready := arbiter.io.in(i).ready
    }

    val mainReq = mainPipe.io.dataArray_read.req.bits
    arbiter.io.in(nLoadPipes).valid := mainPipe.io.dataArray_read.want &&
      metaReadArbiter.get.io.out.fire &&
      (metaReadArbiter.get.io.chosen === nLoadPipes.U)
    arbiter.io.in(nLoadPipes).bits := Cat(true.B, 0.U(bankBits.W), mainReq)
    mainPipe.io.dataArray_read.ready := arbiter.io.in(nLoadPipes).ready
    arbiter.io.out.ready := !mainPipe.io.dataArray_write.valid

    val outIsMain = arbiter.io.out.bits(dataReadReqWidth)
    val outLoadReq = arbiter.io.out.bits(dataReadReqWidth - 1, 0)
    val outMainReq = arbiter.io.out.bits(mainReqWidth - 1, 0)
    val outSet = Mux(
      outIsMain,
      outMainReq(mainReqWidth - 1, wayBits),
      outLoadReq(bankBits + indexBits - 1, bankBits)
    )
    val outBank = outLoadReq(bankBits - 1, 0)

    for (b <- 0 until nBanks) {
      val bankData = mainPipe.io.dataArray_write.data((b + 1) * wordBits - 1, b * wordBits)
      val bankReadEnable = arbiter.io.out.fire &&
        (outIsMain || outBank === b.U)
      sharedDataArrayReadData(b) := dataArrayBanks(b).readWrite(
        Mux(mainPipe.io.dataArray_write.valid, mainPipe.io.dataArray_write.set, outSet),
        VecInit.fill(nWays)(bankData),
        UIntToOH(mainPipe.io.dataArray_write.way, nWays).asBools,
        mainPipe.io.dataArray_write.valid || bankReadEnable,
        mainPipe.io.dataArray_write.valid
      )
    }
  } else {
    loadPipes.foreach(_.io.dataArray_read.ready := true.B)
    mainPipe.io.dataArray_read.ready := true.B
  }

  // 连接 LoadPipe
  // 读取 meta ， data
  for (i <- 0 until nLoadPipes) {
    // 请求接口
    loadPipes(i).io.req <> io.load(i)
    
    // Data 数组读接口：LoadPipe 在 S0 读取一个 bank 的所有 way。
    val lp_bank_idx = loadPipes(i).io.dataArray_read.req.bits(log2Ceil(nBanks)-1, 0)
    val lp_set_idx  = loadPipes(i).io.dataArray_read.req.bits(log2Ceil(nBanks)+indexBits-1, log2Ceil(nBanks))

    val lp_bank_rdata_all = Wire(Vec(nBanks, Vec(nWays, UInt(wordBits.W))))

    dontTouch(lp_bank_rdata_all)
    dontTouch(lp_set_idx)
    dontTouch(lp_bank_idx)

    // A stalled S1 retains its original tag/meta lookup. A refill can replace
    // that line while the load is waiting for LSU allow. The data address is
    // now from S0, so use the held physical S1 address for this check.
    // Detect the lookup change independently of req.valid: the single port
    // deliberately prevents a data read from firing in the write cycle.
    val s1_lookup_set = loadPipes(i).io.req.toDcache.s1_paddr(untagBits - 1, offsetBits)
    val lookupChanged =
      (mainPipe.io.dataArray_write.valid &&
        s1_lookup_set === mainPipe.io.dataArray_write.set) ||
      (mainPipe.io.tagArray_write.valid &&
        s1_lookup_set === mainPipe.io.tagArray_write.set) ||
      (mainPipe.io.metaArray_write.valid &&
        mainPipe.io.metaArray_write.meta === 0.U &&
        s1_lookup_set === mainPipe.io.metaArray_write.set)
    loadPipes(i).io.dataArrayConflict := lookupChanged


    // SyncReadMem data returns one cycle after the request. Only bypass the
    // write from the previous cycle; same-cycle write-through would corrupt
    // reads that are supposed to observe the old array contents.
    for (b <- 0 until nBanks) {
      lp_bank_rdata_all(b) := (if (singlePortedDataArray) {
          sharedDataArrayReadData(b)
        } else {
          dataArrayBanks(b).read(
            lp_set_idx,
            loadPipes(i).io.dataArray_read.req.valid && (lp_bank_idx === b.U)
          )
        })
    }

    val lp_bank_idx_reg = RegEnable(lp_bank_idx,loadPipes(i).io.dataArray_read.req.valid)

    // Select the requested bank but retain all ways for the S1 tag result.
    loadPipes(i).io.dataArray_read.resp := VecInit((0 until nWays).map { way =>
      Mux1H(UIntToOH(lp_bank_idx_reg), VecInit((0 until nBanks).map { bank =>
        lp_bank_rdata_all(bank)(way)
      }))
    })

    // Meta 读：两种实现都保持 S0 请求、S1 返回，和 tagArray 对齐。
    if (!useSramMeta) {
      val lp_meta_read_set = Reg(UInt(indexBits.W))
      when (loadPipes(i).io.metaArray_read.req.valid) {
        lp_meta_read_set := loadPipes(i).io.metaArray_read.req.bits
      }
      loadPipes(i).io.metaArray_read.resp := metaArrayReg.get(lp_meta_read_set)
    }
    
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
  missQueue.io.debugSnapshot := io.debugSnapshot
  
  // 连接 LoadPipe 到 MissQueue
  for (i <- 0 until nLoadPipes) {
    missQueue.io.load_alloc(i) <> loadPipes(i).io.mshr_alloc
    loadPipes(i).io.mshr_id := missQueue.io.toLoadUnit.mshr_id(i)
    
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
  missQueue.io.atomic_alloc <> mainPipe.io.atomic_miss_alloc
  mainPipe.io.atomic_miss_alloc_id := missQueue.io.atomic_mshr_id
  
  // Flush 信号
  missQueue.io.flush := coherenceFlush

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
  mainPipe.io.store_req.bits.vaddr := io.store.bits.vaddr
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
  mainPipe.io.atomic_req <> io.atomicReq
  mainPipe.io.lrscHold := io.lrscHold
  io.atomicResp <> mainPipe.io.atomic_resp
  
  // Store 响应：向上层返回命中/未命中以及对应 SBuffer id
  io.storeResp <> mainPipe.io.store_resp
  
  // Flush 信号
  mainPipe.io.flush := pipelineFlush
  mainPipe.io.redirect := io.redirect
  
  // ========== WritebackQueue 实例化 ==========
  val writebackQueue = Module(new WritebackQueue(params))
  
  // 连接 MainPipe 到 WritebackQueue
  writebackQueue.io.req <> mainPipe.io.wb_req

  // WBQ 满时：MainPipe 对 store-miss 走 replay（避免死锁/忙等）
  mainPipe.io.wbq_block_miss_req := !writebackQueue.io.req.ready
  
  // 连接 WritebackQueue 地址冲突检查到 MissQueue
  missQueue.io.wbq_block_addr := writebackQueue.io.block_addr
  
  // Flush 信号
  writebackQueue.io.flush := coherenceFlush
  
  // ========== ProbeQueue 实例化 ==========
  val probeQueue = Module(new ProbeQueue(params))
  
  // 连接 ProbeQueue 到 MainPipe
  mainPipe.io.probe_req.valid := probeQueue.io.pipe_req.valid
  mainPipe.io.probe_req.bits.paddr := probeQueue.io.pipe_req.bits.address
  mainPipe.io.probe_req.bits.source := probeQueue.io.pipe_req.bits.source
  mainPipe.io.probe_req.bits.size := probeQueue.io.pipe_req.bits.size
  mainPipe.io.probe_req.bits.param := probeQueue.io.pipe_req.bits.param
  mainPipe.io.probe_req.bits.id := probeQueue.io.pipe_req.bits.id
  probeQueue.io.pipe_req.ready := mainPipe.io.probe_req.ready
  probeQueue.io.pipe_resp <> mainPipe.io.probe_resp
  
  // Probe 请求来自 TileLink B 通道，由 ProbeQueue 缓存后送入 MainPipe。
  io.mem.b.ready := probeQueue.io.mem_probe.ready
  probeQueue.io.mem_probe.valid := io.mem.b.valid
  probeQueue.io.mem_probe.bits.address := io.mem.b.bits.address
  probeQueue.io.mem_probe.bits.source := io.mem.b.bits.source
  probeQueue.io.mem_probe.bits.size := io.mem.b.bits.size
  probeQueue.io.mem_probe.bits.param := io.mem.b.bits.param
  
  // Flush 信号
  probeQueue.io.flush := coherenceFlush
  
  // ========== 连接 MainPipe 到缓存数组 ==========
  
  // MainPipe 在 S0 预读一个 set 的整行数据，S1 再根据 tag/victim 选择 way。
  // req.bits 仍使用 {set, way} 编码，way 字段在预读请求中为 0。
  val mp_way_bits = log2Ceil(nWays)
  val mp_set_idx = mainPipe.io.dataArray_read.req.bits(indexBits + mp_way_bits - 1, mp_way_bits)
  val mp_bank_rdata_all = Wire(Vec(nBanks, Vec(nWays, UInt(wordBits.W))))

  for (b <- 0 until nBanks) {
    val lineDataPerWay = if (singlePortedDataArray) {
      sharedDataArrayReadData(b)
    } else {
      dataArrayBanks(b).read(
        mp_set_idx,
        mainPipe.io.dataArray_read.req.valid
      ) // Vec(nWays, UInt)
    }
    mp_bank_rdata_all(b) := lineDataPerWay
  }
  
  mainPipe.io.dataArray_read.resp := mp_bank_rdata_all
  
  if (!singlePortedDataArray) {
    when (mainPipe.io.dataArray_write.valid) {
      val write_set  = mainPipe.io.dataArray_write.set
      for (b <- 0 until nBanks) {
        val bank_data = mainPipe.io.dataArray_write.data((b+1)*wordBits-1, b*wordBits)
        val way_mask = UIntToOH(mainPipe.io.dataArray_write.way)
        val way_data = VecInit(Seq.fill(nWays)(bank_data))
        dataArrayBanks(b).write(write_set, way_data, way_mask.asBools)
      }
    }
  }

  if (!useSramMeta) {
    val mp_meta_read_set = Reg(UInt(indexBits.W))
    when (mainPipe.io.metaArray_read.req.valid) {
      mp_meta_read_set := mainPipe.io.metaArray_read.req.bits
    }
    mainPipe.io.metaArray_read.resp := metaArrayReg.get(mp_meta_read_set)
  }

  // Meta 数组写接口
  if (useSramMeta) {
    val metaWriteSet = Wire(UInt(indexBits.W))
    val metaWriteData = Wire(Vec(nWays, UInt(2.W)))
    val metaWriteMask = Wire(Vec(nWays, Bool()))
    metaWriteSet := mainPipe.io.metaArray_write.set
    metaWriteData := VecInit(Seq.fill(nWays)(mainPipe.io.metaArray_write.meta))
    metaWriteMask := UIntToOH(mainPipe.io.metaArray_write.way, nWays).asBools
    when (metaResetting) {
      metaWriteSet := metaResetCounter.get(indexBits - 1, 0)
      metaWriteData := VecInit(Seq.fill(nWays)(0.U(2.W)))
      metaWriteMask := VecInit(Seq.fill(nWays)(true.B))
    }
    val metaWriteValid = metaResetting || mainPipe.io.metaArray_write.valid
    val metaReadValid = metaReadArbiter.get.io.out.fire
    val metaReadWriteData = metaArraySram.get.readWrite(
      Mux(metaResetting || mainPipe.io.metaArray_write.valid,
        metaWriteSet,
        metaReadArbiter.get.io.out.bits),
      metaWriteData,
      metaWriteMask,
      metaWriteValid || metaReadValid,
      metaWriteValid
    )
    val safeMetaReadData = VecInit(metaReadWriteData.map { data =>
      Mux(metaResetting || metaResettingPrev.get, 0.U(2.W), data)
    })
    val metaReadOwner = RegInit(0.U(log2Ceil(nLoadPipes + 1).W))
    when (metaReadArbiter.get.io.out.fire) {
      metaReadOwner := PriorityEncoder(VecInit(metaReadArbiter.get.io.in.map(_.fire)))
    }
    for (i <- 0 until nLoadPipes) {
      loadPipes(i).io.metaArray_read.resp := Mux(
        metaReadOwner === i.U,
        safeMetaReadData,
        0.U.asTypeOf(safeMetaReadData)
      )
    }
    mainPipe.io.metaArray_read.resp := Mux(
      metaReadOwner === nLoadPipes.U,
      safeMetaReadData,
      0.U.asTypeOf(safeMetaReadData)
    )
  } else {
    when (mainPipe.io.metaArray_write.valid) {
      metaArrayReg.get(mainPipe.io.metaArray_write.set)(mainPipe.io.metaArray_write.way) :=
        mainPipe.io.metaArray_write.meta
    }
  }
  

  // 连接 PLRU 到 MainPipe
  mainPipe.io.plru_victim.way := replacer.io.victim.way
  replacer.io.victim.set := mainPipe.io.plru_victim.set
  
  when (mainPipe.io.plru_update.valid) {
    replacer.io.access.valid := true.B
    replacer.io.access.set := mainPipe.io.plru_update.set
    replacer.io.access.way := mainPipe.io.plru_update.way
  }
  
  // ========== 内存接口（TileLink A/C/D/E）==========
  val mq_resp_beat = RegInit(0.U(log2Ceil(wordsPerBlock).W))

  val tl_a = io.mem.a
  val tl_c = io.mem.c
  val tl_d = io.mem.d
  val tl_e = io.mem.e
  val tl_a_bits = WireInit(0.U.asTypeOf(new TLBundleA(io.mem.params)))
  val tl_c_bits = WireInit(0.U.asTypeOf(new TLBundleC(io.mem.params)))

  tl_a.valid := false.B
  tl_c.valid := false.B
  tl_e.valid := false.B
  tl_d.ready := false.B

  missQueue.io.mem_acquire.ready := false.B
  missQueue.io.mem_finish.ready := false.B
  missQueue.io.l2_hint.valid := false.B
  missQueue.io.l2_hint.bits := DontCare

  val wbq_pending = writebackQueue.io.mem_release.valid
  val wbq_c_opcode = Mux(
    writebackQueue.io.mem_release.bits.is_release,
    TLMessages.ReleaseData,
    Mux(writebackQueue.io.mem_release.bits.has_data, TLMessages.ProbeAckData, TLMessages.ProbeAck)
  )

  val d_is_grant = tl_d.valid && (tl_d.bits.opcode === TLMessages.GrantData || tl_d.bits.opcode === TLMessages.Grant)
  val d_is_releaseack = tl_d.valid && (tl_d.bits.opcode === TLMessages.ReleaseAck)

  val mq_is_grant_resp = d_is_grant
  missQueue.io.mem_grant.valid := mq_is_grant_resp
  missQueue.io.mem_grant.bits.data := tl_d.bits.data
  missQueue.io.mem_grant.bits.sink := tl_d.bits.sink
  missQueue.io.mem_grant.bits.is_first := mq_resp_beat === 0.U
  missQueue.io.mem_grant.bits.is_last := (tl_d.bits.opcode === TLMessages.Grant) || (mq_resp_beat === (wordsPerBlock - 1).U)
  missQueue.io.mem_grant.bits.id := tl_d.bits.source
  dontTouch(missQueue.io.mem_grant)

  writebackQueue.io.mem_grant.valid := d_is_releaseack
  writebackQueue.io.mem_grant.bits.source := tl_d.bits.source

  writebackQueue.io.mem_release.ready := tl_c.ready
  missQueue.io.mem_acquire.ready := tl_a.ready
  missQueue.io.mem_finish.ready := tl_e.ready

  tl_d.ready := Mux(d_is_releaseack, writebackQueue.io.mem_grant.ready,
    Mux(d_is_grant, missQueue.io.mem_grant.ready, false.B))
  tl_e.valid := missQueue.io.mem_finish.valid
  tl_e.bits.sink := missQueue.io.mem_finish.bits.sink

  when (wbq_pending) {
    tl_c.valid := true.B
    tl_c_bits.opcode := wbq_c_opcode
    tl_c_bits.param := writebackQueue.io.mem_release.bits.param
    tl_c_bits.size := writebackQueue.io.mem_release.bits.size
    tl_c_bits.source := writebackQueue.io.mem_release.bits.source
    tl_c_bits.address := writebackQueue.io.mem_release.bits.paddr
    tl_c_bits.data := writebackQueue.io.mem_release.bits.data
    tl_c_bits.corrupt := false.B
  }

  when (missQueue.io.mem_acquire.valid) {
    tl_a.valid := true.B
    tl_a_bits.opcode := TLMessages.AcquireBlock
    tl_a_bits.param := TLPermissions.NtoT
    tl_a_bits.size := SSTileLink.lineSize.U
    tl_a_bits.source := missQueue.io.mem_acquire.bits.id
    tl_a_bits.address := missQueue.io.mem_acquire.bits.paddr
    tl_a_bits.mask := Fill(SSTileLink.beatBytes, 1.U(1.W))
    tl_a_bits.data := 0.U
    tl_a_bits.corrupt := false.B
  }

  when (tl_d.fire) {
    when (d_is_grant) {
      assert(tl_d.bits.opcode === TLMessages.GrantData || tl_d.bits.opcode === TLMessages.Grant, "DCache refill expects Grant/GrantData")
      assert(!tl_d.bits.denied, "DCache refill should not be denied")
      when (tl_d.bits.opcode === TLMessages.Grant || mq_resp_beat === (wordsPerBlock - 1).U) {
        mq_resp_beat := 0.U
      } .otherwise {
        mq_resp_beat := mq_resp_beat + 1.U
      }
    } .elsewhen (d_is_releaseack) {
      assert(tl_d.bits.opcode === TLMessages.ReleaseAck, "DCache writeback expects ReleaseAck")
      assert(!tl_d.bits.denied, "DCache writeback should not be denied")
    }
  }


  tl_a.bits := tl_a_bits
  tl_c.bits := tl_c_bits
  

  
  // ========== 性能计数器 ==========
  io.perf <> DontCare
  io.perf.load_hit := VecInit(loadPipes.map(_.io.perf.hit)).asUInt
  io.perf.load_miss := VecInit(loadPipes.map(_.io.perf.miss)).asUInt
  superscalar.perf.PerformanceAnalysis.observe("dcache_memory", Seq(
    "acquire_requests" -> missQueue.io.mem_acquire.fire.asUInt,
    "acquire_blocked_cycles" -> (missQueue.io.mem_acquire.valid && !missQueue.io.mem_acquire.ready).asUInt,
    "refill_lines" -> missQueue.io.refill_req.fire.asUInt,
    "response_beats" -> tl_d.fire.asUInt,
    "response_blocked_cycles" -> (tl_d.valid && !tl_d.ready).asUInt,
    "writeback_or_probe_requests" -> mainPipe.io.wb_req.fire.asUInt
  ))

  // io.perf.store_hit := mainPipe.io.store_resp.valid && mainPipe.io.store_resp.bits.success
  // // replay 不计为真正 miss（未分配 MSHR）
  // io.perf.store_miss := mainPipe.io.store_resp.valid && !mainPipe.io.store_resp.bits.success && !mainPipe.io.store_resp.bits.replay
  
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
