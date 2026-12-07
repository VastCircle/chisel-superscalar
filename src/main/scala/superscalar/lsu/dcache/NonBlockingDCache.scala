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
    val atomic_req = Flipped(Decoupled(new DCacheAtomicReq))
    val atomic_resp = Output(Valid(new DCacheAtomicResp(params)))
    val lrsc_hold = Input(Bool())
    val store_resp = Output(Valid(new Bundle {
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
    val from_miss_queue = Output(new FromMissQueueIO)

    val debug_snapshot = Input(Bool())
  })

  import params._

  // `io.flush` is driven by backend redirects. It can be used to squash
  // CPU-originated transient work, but it must not drop coherence traffic
  // that has already been accepted from TileLink or is waiting for a reply.
  val pipeline_flush = io.flush
  val coherence_flush = false.B

  // ========== 缓存存储 ==========
  // Tag 数组
  // FIX:tag_array也需要加入bypass
  val tag_array = SyncReadMem(nSets, Vec(nWays, UInt(tagBits.W)))

  // Data 数组（分 bank）：
  //  - 物理组织仍然是按 bank 分开的 SyncReadMem
  //  - 对外接口上，根据不同使用者（LoadPipe / MainPipe）返回不同粒度的数据
  val data_array_banks = Seq.fill(nBanks)(SyncReadMem(nSets, Vec(nWays, UInt(wordBits.W))))

  // Meta 数组（coherence state）
  // It has one write port and the same one-cycle read contract as tagArray,
  // so it can use a small SRAM row (one set contains all ways) when selected.
  val useSramMeta = ssParams.storageType.isSram
  val singlePortedDataArray = ssParams.storageType.isSram
  val meta_array_reg = if (useSramMeta) None
    else Some(RegInit(VecInit.fill(nSets)(VecInit.fill(nWays)(0.U(2.W)))))
  val meta_array_sram = if (useSramMeta) Some(
    SyncReadMem(nSets, Vec(nWays, UInt(2.W)), SyncReadMem.WriteFirst)
  ) else None
  // SyncReadMem has no reset value. Clear every row after reset, like the
  // reset sweep used by XiangShan's SRAM metadata arrays.
  val meta_reset_counter = if (useSramMeta) Some(
    RegInit(0.U(log2Ceil(nSets + 1).W))
  ) else None
  val meta_resetting = if (useSramMeta) {
    meta_reset_counter.get < nSets.U
  } else false.B
  // A request accepted in the last sweep cycle has its synchronous response
  // one cycle later, after metaResetting has already deasserted. Keep that
  // response invalid as well so no pre-sweep SRAM contents can be observed.
  val meta_resetting_prev = if (useSramMeta) {
    Some(RegNext(meta_resetting, init = true.B))
  } else None
  if (useSramMeta) {
    when (meta_resetting) {
      meta_reset_counter.get := meta_reset_counter.get + 1.U
    }
  }
  // 2'b00 Nothing (invalid)
  // 2'b01 Branch (shared)
  // 2'b10 Trunk (exclusive)
  // 2'b11 Dirty (modified)

  // ========== PLRU 替换器 ==========
  val replacer = PLRUReplacer(nSets, nWays)

  // ========== LoadPipe 实例化 ==========
  val load_pipes = Seq.tabulate(nLoadPipes)(i => Module(new LoadPipe(params, i)))
  val main_pipe = Module(new MainPipe(params))
  // Defaults must precede both load and MainPipe updates. A late DontCare
  // overwrites the load updates and leaves replacement enabled on idle cycles.
  replacer.io.access.valid := false.B
  replacer.io.access.set := 0.U
  replacer.io.access.way := 0.U

  val meta_read_arbiter = if (useSramMeta) {
    Some(Module(new RRArbiter(UInt(indexBits.W), nLoadPipes + 1)))
  } else None
  if (useSramMeta) {
    val arbiter = meta_read_arbiter.get
    for (i <- 0 until nLoadPipes) {
      // A load consumes tag/meta and data as one S0 transaction.  When the
      // data array is single ported, do not let the meta arbiter consume a
      // request for which the data side is not also requesting; otherwise the
      // two independent arbiters can accept different owners in the same
      // cycle and permanently phase-lock in opposite directions.
      arbiter.io.in(i).valid := load_pipes(i).io.meta_array_read.want &&
        (if (singlePortedDataArray) load_pipes(i).io.data_array_read.want else true.B)
      arbiter.io.in(i).bits := load_pipes(i).io.meta_array_read.req.bits
      load_pipes(i).io.meta_array_read.ready := arbiter.io.in(i).ready
      load_pipes(i).io.tag_array_read.ready := arbiter.io.in(i).ready
    }
    arbiter.io.in(nLoadPipes).valid := main_pipe.io.meta_array_read.want &&
      (if (singlePortedDataArray) main_pipe.io.data_array_read.want else true.B)
    arbiter.io.in(nLoadPipes).bits := main_pipe.io.meta_array_read.req.bits
    main_pipe.io.meta_array_read.ready := arbiter.io.in(nLoadPipes).ready
    main_pipe.io.tag_array_read.ready := arbiter.io.in(nLoadPipes).ready
    // Tag and meta lookups use the same S0 request and owner. In SRAM mode,
    // a tag refill takes the tag port and stalls both pipelines' next lookup.
    arbiter.io.out.ready := !meta_resetting &&
      !main_pipe.io.meta_array_write.valid && !main_pipe.io.tag_array_write.valid &&
      (if (singlePortedDataArray) !main_pipe.io.data_array_write.valid else true.B)
  } else {
    load_pipes.foreach(_.io.meta_array_read.ready := true.B)
    load_pipes.foreach(_.io.tag_array_read.ready := true.B)
    main_pipe.io.meta_array_read.ready := true.B
    main_pipe.io.tag_array_read.ready := true.B
  }

  if (useSramMeta) {
    val arbiter = meta_read_arbiter.get
    val tag_write = main_pipe.io.tag_array_write
    val tag_read_data = tag_array.readWrite(
      Mux(tag_write.valid, tag_write.set, arbiter.io.out.bits),
      VecInit.fill(nWays)(tag_write.tag),
      UIntToOH(tag_write.way, nWays).asBools,
      tag_write.valid || arbiter.io.out.fire,
      tag_write.valid
    )
    val tag_read_owner = RegInit(0.U(log2Ceil(nLoadPipes + 1).W))
    when (arbiter.io.out.fire) {
      tag_read_owner := PriorityEncoder(VecInit(arbiter.io.in.map(_.fire)))
    }
    for (i <- 0 until nLoadPipes) {
      load_pipes(i).io.tag_array_read.resp := Mux(
        tag_read_owner === i.U,
        tag_read_data,
        0.U.asTypeOf(tag_read_data)
      )
    }
    main_pipe.io.tag_array_read.resp := Mux(
      tag_read_owner === nLoadPipes.U,
      tag_read_data,
      0.U.asTypeOf(tag_read_data)
    )
  } else {
    for (i <- 0 until nLoadPipes) {
      load_pipes(i).io.tag_array_read.resp := tag_array.read(
        load_pipes(i).io.tag_array_read.req.bits,
        load_pipes(i).io.tag_array_read.req.valid
      )
    }
    main_pipe.io.tag_array_read.resp := tag_array.read(
      main_pipe.io.tag_array_read.req.bits,
      main_pipe.io.tag_array_read.req.valid
    )
    when (main_pipe.io.tag_array_write.valid) {
      tag_array.write(
        main_pipe.io.tag_array_write.set,
        VecInit.fill(nWays)(main_pipe.io.tag_array_write.tag),
        UIntToOH(main_pipe.io.tag_array_write.way, nWays).asBools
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
  val data_read_arbiter = if (singlePortedDataArray) {
    Some(Module(new RRArbiter(UInt((dataReadReqWidth + 1).W), nLoadPipes + 1)))
  } else None
  val shared_data_array_read_data = Wire(Vec(nBanks, Vec(nWays, UInt(wordBits.W))))
  shared_data_array_read_data := 0.U.asTypeOf(shared_data_array_read_data)

  if (singlePortedDataArray) {
    val arbiter = data_read_arbiter.get
    val bankBits = log2Ceil(nBanks)
    val wayBits = log2Ceil(nWays)
    val mainReqWidth = indexBits + wayBits

    for (i <- 0 until nLoadPipes) {
      val req = load_pipes(i).io.data_array_read.req.bits
      // The metadata arbiter is the transaction owner.  Restrict the data
      // arbiter to that owner so tag/meta and data cannot be accepted for
      // different requests in one cycle.
      arbiter.io.in(i).valid := load_pipes(i).io.data_array_read.want &&
        meta_read_arbiter.get.io.out.fire &&
        (meta_read_arbiter.get.io.chosen === i.U)
      arbiter.io.in(i).bits := Cat(false.B, req)
      load_pipes(i).io.data_array_read.ready := arbiter.io.in(i).ready
    }

    val main_req = main_pipe.io.data_array_read.req.bits
    arbiter.io.in(nLoadPipes).valid := main_pipe.io.data_array_read.want &&
      meta_read_arbiter.get.io.out.fire &&
      (meta_read_arbiter.get.io.chosen === nLoadPipes.U)
    arbiter.io.in(nLoadPipes).bits := Cat(true.B, 0.U(bankBits.W), main_req)
    main_pipe.io.data_array_read.ready := arbiter.io.in(nLoadPipes).ready
    arbiter.io.out.ready := !main_pipe.io.data_array_write.valid

    val out_is_main = arbiter.io.out.bits(dataReadReqWidth)
    val out_load_req = arbiter.io.out.bits(dataReadReqWidth - 1, 0)
    val out_main_req = arbiter.io.out.bits(mainReqWidth - 1, 0)
    val out_set = Mux(
      out_is_main,
      out_main_req(mainReqWidth - 1, wayBits),
      out_load_req(bankBits + indexBits - 1, bankBits)
    )
    val out_bank = out_load_req(bankBits - 1, 0)

    for (b <- 0 until nBanks) {
      val write_bank_data = main_pipe.io.data_array_write.data((b + 1) * wordBits - 1, b * wordBits)
      val bank_read_enable = arbiter.io.out.fire &&
        (out_is_main || out_bank === b.U)
      shared_data_array_read_data(b) := data_array_banks(b).readWrite(
        Mux(main_pipe.io.data_array_write.valid, main_pipe.io.data_array_write.set, out_set),
        VecInit.fill(nWays)(write_bank_data),
        UIntToOH(main_pipe.io.data_array_write.way, nWays).asBools,
        main_pipe.io.data_array_write.valid || bank_read_enable,
        main_pipe.io.data_array_write.valid
      )
    }
  } else {
    load_pipes.foreach(_.io.data_array_read.ready := true.B)
    main_pipe.io.data_array_read.ready := true.B
  }

  // 连接 LoadPipe
  // 读取 meta ， data
  for (i <- 0 until nLoadPipes) {
    // 请求接口
    load_pipes(i).io.req <> io.load(i)

    // Data 数组读接口：LoadPipe 在 S0 读取一个 bank 的所有 way。
    val lp_bank_idx = load_pipes(i).io.data_array_read.req.bits(log2Ceil(nBanks)-1, 0)
    val lp_set_idx  = load_pipes(i).io.data_array_read.req.bits(log2Ceil(nBanks)+indexBits-1, log2Ceil(nBanks))

    val lp_bank_rdata_all = Wire(Vec(nBanks, Vec(nWays, UInt(wordBits.W))))

    dontTouch(lp_bank_rdata_all)
    dontTouch(lp_set_idx)
    dontTouch(lp_bank_idx)

    // A stalled S1 retains its original tag/meta lookup. A refill can replace
    // that line while the load is waiting for LSU allow. The data address is
    // now from S0, so use the held physical S1 address for this check.
    // Detect the lookup change independently of req.valid: the single port
    // deliberately prevents a data read from firing in the write cycle.
    val s1_lookup_set = load_pipes(i).io.req.to_dcache.s1_paddr(untagBits - 1, offsetBits)
    val lookup_changed =
      (main_pipe.io.data_array_write.valid &&
        s1_lookup_set === main_pipe.io.data_array_write.set) ||
      (main_pipe.io.tag_array_write.valid &&
        s1_lookup_set === main_pipe.io.tag_array_write.set) ||
      (main_pipe.io.meta_array_write.valid &&
        main_pipe.io.meta_array_write.meta === 0.U &&
        s1_lookup_set === main_pipe.io.meta_array_write.set)
    load_pipes(i).io.data_array_conflict := lookup_changed


    // SyncReadMem data returns one cycle after the request. Only bypass the
    // write from the previous cycle; same-cycle write-through would corrupt
    // reads that are supposed to observe the old array contents.
    for (b <- 0 until nBanks) {
      lp_bank_rdata_all(b) := (if (singlePortedDataArray) {
          shared_data_array_read_data(b)
        } else {
          data_array_banks(b).read(
            lp_set_idx,
            load_pipes(i).io.data_array_read.req.valid && (lp_bank_idx === b.U)
          )
        })
    }

    val lp_bank_idx_reg = RegEnable(lp_bank_idx,load_pipes(i).io.data_array_read.req.valid)

    // Select the requested bank but retain all ways for the S1 tag result.
    load_pipes(i).io.data_array_read.resp := VecInit((0 until nWays).map { way =>
      Mux1H(UIntToOH(lp_bank_idx_reg), VecInit((0 until nBanks).map { bank =>
        lp_bank_rdata_all(bank)(way)
      }))
    })

    // Meta 读：两种实现都保持 S0 请求、S1 返回，和 tagArray 对齐。
    if (!useSramMeta) {
      val lp_meta_read_set = Reg(UInt(indexBits.W))
      when (load_pipes(i).io.meta_array_read.req.valid) {
        lp_meta_read_set := load_pipes(i).io.meta_array_read.req.bits
      }
      load_pipes(i).io.meta_array_read.resp := meta_array_reg.get(lp_meta_read_set)
    }

    // PLRU 更新接口
    when (load_pipes(i).io.plru_update.valid) {
      replacer.io.access.valid := true.B
      replacer.io.access.set := load_pipes(i).io.plru_update.set
      replacer.io.access.way := load_pipes(i).io.plru_update.way
    }

    // Flush 信号
    // loadPipes(i).io.flush := io.flush
  }

  // ========== MissQueue 实例化 ==========
  val miss_queue = Module(new MissQueue(params))
  miss_queue.io.debug_snapshot := io.debug_snapshot

  // 连接 LoadPipe 到 MissQueue
  for (i <- 0 until nLoadPipes) {
    miss_queue.io.load_alloc(i) <> load_pipes(i).io.mshr_alloc
    load_pipes(i).io.mshr_id := miss_queue.io.to_load_unit.mshr_id(i)

    // MSHR 前递：将 LoadPipe s2 阶段的物理地址发送给 MissQueue 查询
    // MissQueue 会检查是否有匹配的 refill 数据并返回
    miss_queue.io.forward(i).paddr := load_pipes(i).io.mshr_forward.req_paddr

    // 连接 MissQueue 的前递结果到 LoadPipe
    load_pipes(i).io.mshr_forward.resp_valid := miss_queue.io.forward(i).valid
    load_pipes(i).io.mshr_forward.resp_data := miss_queue.io.forward(i).data
  }


  // Store miss 分配（从 MainPipe 连接）
  // 注意：Store miss 由 MainPipe 检测后分配到 MissQueue
  miss_queue.io.store_alloc <> main_pipe.io.store_miss_alloc
  miss_queue.io.atomic_alloc <> main_pipe.io.atomic_miss_alloc
  main_pipe.io.atomic_miss_alloc_id := miss_queue.io.atomic_mshr_id

  // Flush 信号
  miss_queue.io.flush := coherence_flush

  // 向上层暴露 MissQueue 的 MSHR ready 信息
  io.from_miss_queue.mshr_ready := miss_queue.io.mshr_ready
  io.from_miss_queue.refill_valid := miss_queue.io.mshr_ready.asUInt.orR

  // ========== MainPipe 实例化 ==========

  miss_queue.io.from_main_pipe <> main_pipe.io.to_miss_queue
  main_pipe.io.refill_data := miss_queue.io.refill_data

  // 连接 MissQueue 到 MainPipe
  main_pipe.io.refill_req <> miss_queue.io.refill_req
  miss_queue.io.refill_resp <> main_pipe.io.refill_resp


  // ========== Store 接口连接 ==========
  // 将 Store 请求转换为 MainPipe 格式
  main_pipe.io.store_req.valid := io.store.valid
  main_pipe.io.store_req.bits.vaddr := io.store.bits.vaddr
  main_pipe.io.store_req.bits.paddr := io.store.bits.paddr

  // 将 cache line 数据转换为 word 数组
  val store_data_words = Wire(Vec(wordsPerBlock, UInt(wordBits.W)))
  for (i <- 0 until wordsPerBlock) {
    store_data_words(i) := io.store.bits.data((i+1)*wordBits-1, i*wordBits)
  }
  main_pipe.io.store_req.bits.data := store_data_words
  main_pipe.io.store_req.bits.mask := io.store.bits.mask
  main_pipe.io.store_req.bits.id := io.store.bits.id

  io.store.ready := main_pipe.io.store_req.ready
  main_pipe.io.atomic_req <> io.atomic_req
  main_pipe.io.lrsc_hold := io.lrsc_hold
  io.atomic_resp <> main_pipe.io.atomic_resp

  // Store 响应：向上层返回命中/未命中以及对应 SBuffer id
  io.store_resp <> main_pipe.io.store_resp

  // Flush 信号
  main_pipe.io.flush := pipeline_flush
  main_pipe.io.redirect := io.redirect

  // ========== WritebackQueue 实例化 ==========
  val writeback_queue = Module(new WritebackQueue(params))

  // 连接 MainPipe 到 WritebackQueue
  writeback_queue.io.req <> main_pipe.io.wb_req

  // WBQ 满时：MainPipe 对 store-miss 走 replay（避免死锁/忙等）
  main_pipe.io.wbq_block_miss_req := !writeback_queue.io.req.ready

  // 连接 WritebackQueue 地址冲突检查到 MissQueue
  miss_queue.io.wbq_block_addr := writeback_queue.io.block_addr

  // Flush 信号
  writeback_queue.io.flush := coherence_flush

  // ========== ProbeQueue 实例化 ==========
  val probe_queue = Module(new ProbeQueue(params))

  // 连接 ProbeQueue 到 MainPipe
  main_pipe.io.probe_req.valid := probe_queue.io.pipe_req.valid
  main_pipe.io.probe_req.bits.paddr := probe_queue.io.pipe_req.bits.address
  main_pipe.io.probe_req.bits.source := probe_queue.io.pipe_req.bits.source
  main_pipe.io.probe_req.bits.size := probe_queue.io.pipe_req.bits.size
  main_pipe.io.probe_req.bits.param := probe_queue.io.pipe_req.bits.param
  main_pipe.io.probe_req.bits.id := probe_queue.io.pipe_req.bits.id
  probe_queue.io.pipe_req.ready := main_pipe.io.probe_req.ready
  probe_queue.io.pipe_resp <> main_pipe.io.probe_resp

  // Probe 请求来自 TileLink B 通道，由 ProbeQueue 缓存后送入 MainPipe。
  io.mem.b.ready := probe_queue.io.mem_probe.ready
  probe_queue.io.mem_probe.valid := io.mem.b.valid
  probe_queue.io.mem_probe.bits.address := io.mem.b.bits.address
  probe_queue.io.mem_probe.bits.source := io.mem.b.bits.source
  probe_queue.io.mem_probe.bits.size := io.mem.b.bits.size
  probe_queue.io.mem_probe.bits.param := io.mem.b.bits.param

  // Flush 信号
  probe_queue.io.flush := coherence_flush

  // ========== 连接 MainPipe 到缓存数组 ==========

  // MainPipe 在 S0 预读一个 set 的整行数据，S1 再根据 tag/victim 选择 way。
  // req.bits 仍使用 {set, way} 编码，way 字段在预读请求中为 0。
  val mpWayBits = log2Ceil(nWays)
  val mp_set_idx = main_pipe.io.data_array_read.req.bits(indexBits + mpWayBits - 1, mpWayBits)
  val mp_bank_rdata_all = Wire(Vec(nBanks, Vec(nWays, UInt(wordBits.W))))

  for (b <- 0 until nBanks) {
    val line_data_per_way = if (singlePortedDataArray) {
      shared_data_array_read_data(b)
    } else {
      data_array_banks(b).read(
        mp_set_idx,
        main_pipe.io.data_array_read.req.valid
      ) // Vec(nWays, UInt)
    }
    mp_bank_rdata_all(b) := line_data_per_way
  }

  main_pipe.io.data_array_read.resp := mp_bank_rdata_all

  if (!singlePortedDataArray) {
    when (main_pipe.io.data_array_write.valid) {
      val write_set  = main_pipe.io.data_array_write.set
      for (b <- 0 until nBanks) {
        val bank_data = main_pipe.io.data_array_write.data((b+1)*wordBits-1, b*wordBits)
        val way_mask = UIntToOH(main_pipe.io.data_array_write.way)
        val way_data = VecInit(Seq.fill(nWays)(bank_data))
        data_array_banks(b).write(write_set, way_data, way_mask.asBools)
      }
    }
  }

  if (!useSramMeta) {
    val mp_meta_read_set = Reg(UInt(indexBits.W))
    when (main_pipe.io.meta_array_read.req.valid) {
      mp_meta_read_set := main_pipe.io.meta_array_read.req.bits
    }
    main_pipe.io.meta_array_read.resp := meta_array_reg.get(mp_meta_read_set)
  }

  // Meta 数组写接口
  if (useSramMeta) {
    val meta_write_set = Wire(UInt(indexBits.W))
    val meta_write_data = Wire(Vec(nWays, UInt(2.W)))
    val meta_write_mask = Wire(Vec(nWays, Bool()))
    meta_write_set := main_pipe.io.meta_array_write.set
    meta_write_data := VecInit(Seq.fill(nWays)(main_pipe.io.meta_array_write.meta))
    meta_write_mask := UIntToOH(main_pipe.io.meta_array_write.way, nWays).asBools
    when (meta_resetting) {
      meta_write_set := meta_reset_counter.get(indexBits - 1, 0)
      meta_write_data := VecInit(Seq.fill(nWays)(0.U(2.W)))
      meta_write_mask := VecInit(Seq.fill(nWays)(true.B))
    }
    val meta_write_valid = meta_resetting || main_pipe.io.meta_array_write.valid
    val meta_read_valid = meta_read_arbiter.get.io.out.fire
    val meta_read_write_data = meta_array_sram.get.readWrite(
      Mux(meta_resetting || main_pipe.io.meta_array_write.valid,
        meta_write_set,
        meta_read_arbiter.get.io.out.bits),
      meta_write_data,
      meta_write_mask,
      meta_write_valid || meta_read_valid,
      meta_write_valid
    )
    val safe_meta_read_data = VecInit(meta_read_write_data.map { data =>
      Mux(meta_resetting || meta_resetting_prev.get, 0.U(2.W), data)
    })
    val meta_read_owner = RegInit(0.U(log2Ceil(nLoadPipes + 1).W))
    when (meta_read_arbiter.get.io.out.fire) {
      meta_read_owner := PriorityEncoder(VecInit(meta_read_arbiter.get.io.in.map(_.fire)))
    }
    for (i <- 0 until nLoadPipes) {
      load_pipes(i).io.meta_array_read.resp := Mux(
        meta_read_owner === i.U,
        safe_meta_read_data,
        0.U.asTypeOf(safe_meta_read_data)
      )
    }
    main_pipe.io.meta_array_read.resp := Mux(
      meta_read_owner === nLoadPipes.U,
      safe_meta_read_data,
      0.U.asTypeOf(safe_meta_read_data)
    )
  } else {
    when (main_pipe.io.meta_array_write.valid) {
      meta_array_reg.get(main_pipe.io.meta_array_write.set)(main_pipe.io.meta_array_write.way) :=
        main_pipe.io.meta_array_write.meta
    }
  }


  // 连接 PLRU 到 MainPipe
  main_pipe.io.plru_victim.way := replacer.io.victim.way
  replacer.io.victim.set := main_pipe.io.plru_victim.set

  when (main_pipe.io.plru_update.valid) {
    replacer.io.access.valid := true.B
    replacer.io.access.set := main_pipe.io.plru_update.set
    replacer.io.access.way := main_pipe.io.plru_update.way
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

  miss_queue.io.mem_acquire.ready := false.B
  miss_queue.io.mem_finish.ready := false.B
  miss_queue.io.l2_hint.valid := false.B
  miss_queue.io.l2_hint.bits := DontCare

  val wbq_pending = writeback_queue.io.mem_release.valid
  val wbq_c_opcode = Mux(
    writeback_queue.io.mem_release.bits.is_release,
    TLMessages.ReleaseData,
    Mux(writeback_queue.io.mem_release.bits.has_data, TLMessages.ProbeAckData, TLMessages.ProbeAck)
  )

  val d_is_grant = tl_d.valid && (tl_d.bits.opcode === TLMessages.GrantData || tl_d.bits.opcode === TLMessages.Grant)
  val d_is_releaseack = tl_d.valid && (tl_d.bits.opcode === TLMessages.ReleaseAck)

  val mq_is_grant_resp = d_is_grant
  miss_queue.io.mem_grant.valid := mq_is_grant_resp
  miss_queue.io.mem_grant.bits.data := tl_d.bits.data
  miss_queue.io.mem_grant.bits.sink := tl_d.bits.sink
  miss_queue.io.mem_grant.bits.is_first := mq_resp_beat === 0.U
  miss_queue.io.mem_grant.bits.is_last := (tl_d.bits.opcode === TLMessages.Grant) || (mq_resp_beat === (wordsPerBlock - 1).U)
  miss_queue.io.mem_grant.bits.id := tl_d.bits.source
  dontTouch(miss_queue.io.mem_grant)

  writeback_queue.io.mem_grant.valid := d_is_releaseack
  writeback_queue.io.mem_grant.bits.source := tl_d.bits.source

  writeback_queue.io.mem_release.ready := tl_c.ready
  miss_queue.io.mem_acquire.ready := tl_a.ready
  miss_queue.io.mem_finish.ready := tl_e.ready

  tl_d.ready := Mux(d_is_releaseack, writeback_queue.io.mem_grant.ready,
    Mux(d_is_grant, miss_queue.io.mem_grant.ready, false.B))
  tl_e.valid := miss_queue.io.mem_finish.valid
  tl_e.bits.sink := miss_queue.io.mem_finish.bits.sink

  when (wbq_pending) {
    tl_c.valid := true.B
    tl_c_bits.opcode := wbq_c_opcode
    tl_c_bits.param := writeback_queue.io.mem_release.bits.param
    tl_c_bits.size := writeback_queue.io.mem_release.bits.size
    tl_c_bits.source := writeback_queue.io.mem_release.bits.source
    tl_c_bits.address := writeback_queue.io.mem_release.bits.paddr
    tl_c_bits.data := writeback_queue.io.mem_release.bits.data
    tl_c_bits.corrupt := false.B
  }

  when (miss_queue.io.mem_acquire.valid) {
    tl_a.valid := true.B
    tl_a_bits.opcode := TLMessages.AcquireBlock
    tl_a_bits.param := TLPermissions.NtoT
    tl_a_bits.size := SSTileLink.lineSize.U
    tl_a_bits.source := miss_queue.io.mem_acquire.bits.id
    tl_a_bits.address := miss_queue.io.mem_acquire.bits.paddr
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
  io.perf.load_hit := VecInit(load_pipes.map(_.io.perf.hit)).asUInt
  io.perf.load_miss := VecInit(load_pipes.map(_.io.perf.miss)).asUInt
  superscalar.perf.PerformanceAnalysis.observe("dcache_memory", Seq(
    "acquire_requests" -> miss_queue.io.mem_acquire.fire.asUInt,
    "acquire_blocked_cycles" -> (miss_queue.io.mem_acquire.valid && !miss_queue.io.mem_acquire.ready).asUInt,
    "refill_lines" -> miss_queue.io.refill_req.fire.asUInt,
    "response_beats" -> tl_d.fire.asUInt,
    "response_blocked_cycles" -> (tl_d.valid && !tl_d.ready).asUInt,
    "writeback_or_probe_requests" -> main_pipe.io.wb_req.fire.asUInt
  ))

  // io.perf.store_hit := mainPipe.io.store_resp.valid && mainPipe.io.store_resp.bits.success
  // // replay 不计为真正 miss（未分配 MSHR）
  // io.perf.store_miss := mainPipe.io.store_resp.valid && !mainPipe.io.store_resp.bits.success && !mainPipe.io.store_resp.bits.replay

  // ========== 调试信息 ==========
  for (i <- 0 until nLoadPipes) {
    when (load_pipes(i).io.perf.hit) {
      // printf(p"[DCache] LoadPipe[$i] Hit\n")
    }
    when (load_pipes(i).io.perf.miss) {
      // printf(p"[DCache] LoadPipe[$i] Miss\n")
    }
  }

}

object NonBlockingDCache {
  def apply(params: NonBlockingDCacheParams = NonBlockingDCacheParams())(implicit p: Parameters): NonBlockingDCache = {
    Module(new NonBlockingDCache(params))
  }
}
