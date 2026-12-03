package superscalar.lsu.dcache

import chisel3._
import chisel3.util._
import freechips.rocketchip.rocket.{AMOALU, LoadGen, StoreGen}
import freechips.rocketchip.rocket.constants.MemoryOpConstants
import freechips.rocketchip.tilelink.TLPermissions
import org.chipsalliance.cde.config.Parameters
import bus.tilelink._
import superscalar.backend.BackendParams
import superscalar.backend.rob.RobPtr
import superscalar.common._
import superscalar.lsu._
import superscalar.RedirectBundle
import utility.DataHoldBypass

/**
 * MainPipe IO 定义
 *
 * 单独抽成 Bundle，便于在其他模块中复用和阅读
 */
class MainPipeIO(params: NonBlockingDCacheParams)(implicit p: Parameters) extends SSBundle {
  import params._
  private val backendParams = BackendParams()

    // 输入请求
    val store_req = Flipped(Decoupled(new Bundle {
      val vaddr = UInt(ssParams.vaddrBitsExtended.W)
      val paddr = UInt(PAddrBits.W)
      val data = Vec(params.wordsPerBlock, UInt(params.wordBits.W))
      val mask = UInt(params.blockBytes.W)
      val id = UInt(log2Ceil(backendParams.sbufferSize).W)
    }))

    val atomic_req = Flipped(Decoupled(new DCacheAtomicReq))
    
    val refill_req = Flipped(Decoupled(new Bundle {
      val paddr = UInt(PAddrBits.W)
      val vaddr = UInt(ssParams.vaddrBitsExtended.W)
      val mshr_id = UInt(log2Ceil(params.nMSHRs).W)
      val is_store = Bool()
      val store_id = UInt(log2Ceil(BackendParams().sbufferSize).W)
    }))

    val refill_data = Input(UInt((params.blockBytes * 8).W))
    
    val probe_req = Flipped(Decoupled(new Bundle {
      val paddr = UInt(PAddrBits.W)
      val source = UInt(ssParams.idBits.W)
      val size = UInt(3.W)
      val param = UInt(3.W)
      val id = UInt(log2Ceil(params.nProbeQEntries).W)
    }))
    
    // 输出响应
    val store_resp = Valid(new Bundle {
      // store hit or store refill done (miss_success) => success
      // replay => success=false, replay=true
      val hit = Bool()
      val refill_success = Bool()
      val replay = Bool()
      val id = UInt(log2Ceil(backendParams.sbufferSize).W)
    })
    
    val refill_resp = Valid(new Bundle {
      val mshr_id = UInt(log2Ceil(params.nMSHRs).W)
      val is_store = Bool()
      val store_id = UInt(log2Ceil(BackendParams().sbufferSize).W)
    })
    
    val probe_resp = Valid(new Bundle {
      val success = Bool()
      val id = UInt(log2Ceil(params.nProbeQEntries).W)
    })

    val atomic_resp = Valid(new DCacheAtomicResp(params))
    val lrscHold = Input(Bool())
    val redirect = Input(Valid(new RedirectBundle))
    
    // Tag 数组读写接口
    val tagArray_read = new Bundle {
      val want = Output(Bool())
      val ready = Input(Bool())
      val req = Output(new Bundle {
        val valid = Bool()
        val bits = UInt(params.indexBits.W)
      })
      val resp = Input(Vec(params.nWays, UInt(params.tagBits.W)))
    }
    
    val tagArray_write = Output(new Bundle {
      val valid = Bool()
      val set = UInt(params.indexBits.W)
      val way = UInt(log2Ceil(params.nWays).W)
      val tag = UInt(params.tagBits.W)
    })
    
    // Data 数组读写接口
    // S0 先按 set 预读所有 way，S1 完成 tag/victim 选择后再从返回行中选择 way。
    // req.bits 保留 way 字段以兼容现有 dataReadArbiter 编码；预读时该字段为 0。
    val dataArray_read = new Bundle {
      val want = Output(Bool())
      val ready = Input(Bool())
      val req = Output(new Bundle {
        val valid = Bool()
        // {set, way}
        val bits = UInt((params.indexBits + log2Ceil(params.nWays)).W)
      })
      // [bank][way] 上一整行的数据
      val resp = Input(Vec(params.nBanks, Vec(params.nWays, UInt(params.wordBits.W))))
    }
    
    val dataArray_write = Output(new Bundle {
      val valid = Bool()
      val set = UInt(params.indexBits.W)
      val bank = UInt(log2Ceil(params.nBanks).W)
      val way = UInt(log2Ceil(params.nWays).W)
      val data = UInt((8 * params.wordBits).W)
    })
    
    // Meta 数组读：S0 发 req（与 tag 同拍），S1 用 resp（顶层锁存 set 后组合读 metaArray，一拍对齐 tag SyncReadMem）
    val metaArray_read = new Bundle {
      // `want` is visible before arbitration; `req.valid` denotes an
      // accepted read after the single-port grant is applied.
      val want = Output(Bool())
      val ready = Input(Bool())
      val req = Output(new Bundle {
        val valid = Bool()
        val bits = UInt(params.indexBits.W)
      })
      val resp = Input(Vec(params.nWays, UInt(2.W)))
    }
    
    val metaArray_write = Output(new Bundle {
      val valid = Bool()
      val set = UInt(params.indexBits.W)
      val way = UInt(log2Ceil(params.nWays).W)
      val meta = UInt(2.W)
    })
    
    
    // PLRU 接口
    val plru_victim = new Bundle {
      val set = Output(UInt(params.indexBits.W))
      val way = Input(UInt(log2Ceil(params.nWays).W))
    }
    
    val plru_update = Output(new Bundle {
      val valid = Bool()
      val set = UInt(params.indexBits.W)
      val way = UInt(log2Ceil(params.nWays).W)
    })
    
    // WritebackQueue 接口
    val wb_req = Decoupled(new Bundle {
      val paddr = UInt(PAddrBits.W)
      val data = Vec(params.wordsPerBlock, UInt(params.wordBits.W))
      val cmd = UInt(2.W)  // 0: Release, 1: ProbeAck
      val has_data = Bool()
      val param = UInt(3.W)
      val size = UInt(3.W)
      val c_source = UInt(ssParams.idBits.W)
      val needs_release_ack = Bool()
    })

    // Store miss 分配到 MissQueue
    val store_miss_alloc = Decoupled(new Bundle {
      val paddr = UInt(PAddrBits.W)
      val vaddr = UInt(ssParams.vaddrBitsExtended.W)
      val data = UInt((params.blockBytes * 8).W)
      val mask = UInt(params.blockBytes.W)
      val id = UInt(log2Ceil(BackendParams().sbufferSize).W)
    })

    val atomic_miss_alloc = Decoupled(new Bundle {
      val paddr = UInt(PAddrBits.W)
      val vaddr = UInt(ssParams.vaddrBitsExtended.W)
    })
    val atomic_miss_alloc_id = Input(UInt(log2Ceil(params.nMSHRs).W))

    val toMissQueue = Output(new Bundle {
      val s2_valid = Bool()
      val s2_mshr_id  = UInt(log2Ceil(params.nMSHRs).W)
    })

    // WBQ 是否阻塞 store-miss 发送（用于 replay）
    val wbq_block_miss_req = Input(Bool())
    
    // Flush 信号
    val flush = Input(Bool())
}

/**
 * MainPipe - 主流水线
 * 
 * 4 级流水线处理 Store、Refill、Probe 和原子操作：
 * - Stage 0: 仲裁请求，读取 tag 和 meta
 * - Stage 1: Tag 比较，读取 data，PLRU 替换选择
 * - Stage 2: 数据合并，Miss 处理
 * - Stage 3: 写入 cache，发送 writeback 请求
 * 
 * 优先级：probe_req > refill_req > store_req > amo_req
 * 
 */
class MainPipe(params: NonBlockingDCacheParams)(implicit p: Parameters) extends SSModule
  with MemoryOpConstants {
  val io = IO(new MainPipeIO(params))
  
  import params._

  private def getBlockAddr(addr: UInt): UInt = addr(PAddrBits - 1, offsetBits)
  
  // ========== 流水线控制信号 ==========
  val s0_valid = WireInit(false.B)
  val s1_valid = RegInit(false.B)
  val s2_valid = RegInit(false.B)
  val s3_valid = RegInit(false.B)
  // A cache-hit AMO is an RMW operation.  Keep its line in S3 while the
  // registered AMO result is produced so the SRAM write does not share the
  // SRAM-Q -> AMOALU -> S3 setup path with ordinary stores.
  val s3_amo_wait = RegInit(false.B)
  
  val s0_ready,s1_ready,s2_ready,s3_ready,s4_ready = WireInit(false.B)
  
  val s0_fire,s1_fire,s2_fire,s3_fire = WireInit(false.B)


  dontTouch(s0_fire)
  dontTouch(s1_fire)
  dontTouch(s2_fire)
  dontTouch(s3_fire)
  dontTouch(s0_ready)
  dontTouch(s1_ready)
  dontTouch(s2_ready)
  dontTouch(s3_ready)
  
  // ========== Stage 0: 仲裁和 Tag 访问 ==========
  // 请求类型
  val REQ_STORE = 0.U(2.W)
  val REQ_REFILL = 1.U(2.W)
  val REQ_PROBE = 2.U(2.W)
  val REQ_ATOMIC = 3.U(2.W)
  
  // 优先级仲裁：probe > refill > atomic > store
  val s0_req_type = WireInit(REQ_STORE)
  val s0_req_vaddr = WireInit(0.U(ssParams.vaddrBitsExtended.W))
  val s0_req_paddr = WireInit(0.U(PAddrBits.W))
  val s0_req_valid = WireInit(false.B)
  
  when (io.probe_req.valid) {
    s0_req_type := REQ_PROBE
    s0_req_vaddr := io.probe_req.bits.paddr.asTypeOf(UInt(ssParams.vaddrBitsExtended.W))
    s0_req_paddr := io.probe_req.bits.paddr
    s0_req_valid := true.B
  } .elsewhen (io.refill_req.valid) {
    s0_req_type := REQ_REFILL
    s0_req_vaddr := io.refill_req.bits.vaddr
    s0_req_paddr := io.refill_req.bits.paddr
    s0_req_valid := true.B
  } .elsewhen (io.atomic_req.valid) {
    s0_req_type := REQ_ATOMIC
    s0_req_vaddr := io.atomic_req.bits.vaddr
    s0_req_paddr := io.atomic_req.bits.paddr
    s0_req_valid := true.B
  } .elsewhen (io.store_req.valid) {
    s0_req_type := REQ_STORE
    s0_req_vaddr := io.store_req.bits.vaddr
    s0_req_paddr := io.store_req.bits.paddr
    s0_req_valid := true.B
  }
  
  s0_valid := s0_req_valid
  
  // Set 冲突检查
  val s0_idx = getIdx(s0_req_vaddr)
  val s1_idx = WireInit(0.U(indexBits.W))
  val s2_idx = WireInit(0.U(indexBits.W))
  val s3_idx = WireInit(0.U(indexBits.W))
  
  val s0_s1_conflict = s1_valid && (s0_idx === s1_idx)
  val s0_s2_conflict = s2_valid && (s0_idx === s2_idx)
  val s0_s3_conflict = s3_valid && (s0_idx === s3_idx)
  val s0_set_conflict = s0_s1_conflict || s0_s2_conflict || s0_s3_conflict
  
  s0_ready := s1_ready && !s0_set_conflict &&
    io.metaArray_read.ready && io.tagArray_read.ready && io.dataArray_read.ready
  s0_fire := s0_valid && s1_ready && !s0_set_conflict &&
    io.metaArray_read.ready && io.tagArray_read.ready && io.dataArray_read.ready
  
  // 握手信号
  io.probe_req.ready := s0_ready && (s0_req_type === REQ_PROBE)
  io.refill_req.ready := s0_ready && (s0_req_type === REQ_REFILL)
  io.atomic_req.ready := s0_ready && (s0_req_type === REQ_ATOMIC)
  io.store_req.ready := s0_ready && (s0_req_type === REQ_STORE)
  
  // 读取 tag 数组
  io.tagArray_read.req.valid := s0_fire
  io.tagArray_read.req.bits := s0_idx
  io.tagArray_read.want := s0_valid && s1_ready && !s0_set_conflict

  // S0 发起 meta 读（set = s0_idx），S1 见 resp
  io.metaArray_read.want := s0_valid && s1_ready && !s0_set_conflict
  io.metaArray_read.req.valid := s0_fire
  io.metaArray_read.req.bits := s0_idx

  // 预读整行。way 字段只是保留给共享 arbiter 的请求编码，物理 SRAM
  // 一次读出该 set 的所有 way，真正的 way 选择在 S1 完成。
  io.dataArray_read.want := s0_valid && s1_ready && !s0_set_conflict
  io.dataArray_read.req.valid := s0_fire
  io.dataArray_read.req.bits := Cat(s0_idx, 0.U(log2Ceil(nWays).W))
  
  // ========== Stage 1: Tag 比较和预读数据选择 ==========
  when (s0_fire) {
    s1_valid := true.B
  } .elsewhen (s1_fire) {
    s1_valid := false.B
  }

  s1_fire := s1_valid && s2_ready
  s1_ready := !s1_valid || s2_ready
  
  val s1_req_type = RegEnable(s0_req_type, 0.U, s0_fire)
  val s1_vaddr = RegEnable(s0_req_vaddr, 0.U(ssParams.vaddrBitsExtended.W), s0_fire)
  val s1_paddr = RegEnable(s0_req_paddr, 0.U, s0_fire)
  val s1_store_data = RegEnable(io.store_req.bits.data, 0.U.asTypeOf(io.store_req.bits.data), s0_fire)
  val s1_store_mask = RegEnable(io.store_req.bits.mask, 0.U, s0_fire)
  val s1_store_id = RegEnable(io.store_req.bits.id, 0.U, s0_fire)
  val s1_atomic_cmd = RegEnable(io.atomic_req.bits.cmd, 0.U(M_SZ.W), s0_fire)
  val s1_atomic_size = RegEnable(io.atomic_req.bits.size, 0.U, s0_fire)
  val s1_atomic_data = RegEnable(io.atomic_req.bits.data, 0.U, s0_fire)
  val s1_atomic_rob_ptr = RegEnable(io.atomic_req.bits.robPtr, 0.U.asTypeOf(new RobPtr), s0_fire)
  val s1_refill_mshr_id = RegEnable(io.refill_req.bits.mshr_id, 0.U, s0_fire)
  val s1_refill_is_store = RegEnable(io.refill_req.bits.is_store, false.B, s0_fire)
  val s1_refill_store_id = RegEnable(io.refill_req.bits.store_id, 0.U, s0_fire)
  val s1_probe_source = RegEnable(io.probe_req.bits.source, 0.U, s0_fire)
  val s1_probe_size = RegEnable(io.probe_req.bits.size, 0.U, s0_fire)
  val s1_probe_param = RegEnable(io.probe_req.bits.param, 0.U, s0_fire)
  val s1_probe_id = RegEnable(io.probe_req.bits.id, 0.U, s0_fire)

  val s1_meta_resp = DataHoldBypass(io.metaArray_read.resp,RegNext(s0_fire))

  
  s1_idx := RegEnable(s0_idx, 0.U, s0_fire)
  val s1_tag = s1_paddr(PAddrBits-1, untagBits)
  
  // Tag 比较
  val s1_tag_rdata = DataHoldBypass(io.tagArray_read.resp,RegNext(s0_fire))

  val s1_tag_hit = Wire(Vec(nWays, Bool()))
  
  // 行有效：meta != 0（2'b00 为 Nothing/invalid）；命中需 tag 一致且该行有效（meta 为 S0 请求、S1 返回）
  for (i <- 0 until nWays) {
    s1_tag_hit(i) := (s1_meta_resp(i) =/= 0.U(2.W)) && (s1_tag_rdata(i) === s1_tag)
  }

  
  val s1_hit = s1_tag_hit.reduce(_||_)
  val s1_hit_way = OHToUInt(s1_tag_hit)
  
  // PLRU 替换选择（该 set 四路均有效时使用）
  io.plru_victim.set := s1_idx
  val s1_plru_way = io.plru_victim.way

  // Miss 时优先使用 meta==0 的空路，否则按 PLRU 替换
  // Use the response captured for this S1 transaction. The shared SRAM
  // response mux may already be serving another requester by this cycle.
  val s1_invalid_mask = VecInit((0 until nWays).map(i => s1_meta_resp(i) === 0.U(2.W)))
  val s1_has_invalid_way = s1_invalid_mask.asUInt.orR
  val s1_first_invalid_way = PriorityEncoder(s1_invalid_mask.asUInt)
  val s1_victim_way = Mux(!s1_hit && s1_has_invalid_way, s1_first_invalid_way, s1_plru_way)

  // Keep a one-hot form for the data mux. The hit vector is already one-hot,
  // so avoid the OHToUInt -> UIntToOH round trip on the tag-Q to data path.
  val s1_first_invalid_way_oh = PriorityEncoderOH(s1_invalid_mask.asUInt)
  val s1_plru_way_oh = UIntToOH(s1_plru_way, nWays)
  val s1_victim_way_oh = Mux(
    !s1_hit && s1_has_invalid_way,
    s1_first_invalid_way_oh,
    s1_plru_way_oh
  )

  // Refill miss 的写回地址只会使用“全 ways 有效、未命中”时的 victim tag；
  // 这一路一定由 PLRU 给出。若存在 invalid way，则不会产生 victim writeback，
  // 命中时也不会使用 victim tag，因此这里不必把 tag Q 再经过 hit/invalid 优先级
  // 选择后才送到 S2。直接按 PLRU 选择 tag，切掉 tag Q -> victim-way 组合路径。
  val s1_victim_line_tag = Mux1H(
    UIntToOH(s1_plru_way, nWays),
    s1_tag_rdata
  )
  
  // 选择要访问的路（hit 时用 hit_way，miss 时用 victim_way）
  val s1_access_way = Mux(s1_hit, s1_hit_way, s1_victim_way)
  val s1_access_way_oh = Mux(s1_hit, s1_tag_hit.asUInt, s1_victim_way_oh)

  // Data SRAM 在 S0 已经返回整行；这里的 Mux1H 只影响 S1/S2 数据选择，
  // 不再参与 data SRAM 的读使能路径。
  val s1_data_ways = DataHoldBypass(io.dataArray_read.resp, RegNext(s0_fire))
  val s1_old_data = VecInit((0 until nBanks).map { bank =>
    Mux1H(s1_access_way_oh, s1_data_ways(bank))
  })
  
  // ========== Stage 2: 数据合并和 Miss 处理 ==========
  when (s1_fire) {
    s2_valid := true.B
  } .elsewhen (s2_fire) {
    s2_valid := false.B
  }

  s2_ready := s3_ready || !s2_valid
  
  val s2_req_type = RegEnable(s1_req_type, 0.U, s1_fire)
  val s2_vaddr = RegEnable(s1_vaddr, 0.U(ssParams.vaddrBitsExtended.W), s1_fire)
  val s2_paddr = RegEnable(s1_paddr, 0.U, s1_fire)
  val s2_hit = RegEnable(s1_hit, false.B, s1_fire)
  val s2_hit_way = RegEnable(s1_hit_way, 0.U, s1_fire)
  val s2_victim_way = RegEnable(s1_victim_way, 0.U, s1_fire)
  val s2_access_way = RegEnable(s1_access_way, 0.U, s1_fire)
  val s2_store_data = RegEnable(s1_store_data, 0.U.asTypeOf(s1_store_data), s1_fire)
  val s2_store_mask = RegEnable(s1_store_mask, 0.U, s1_fire)
  val s2_store_id = RegEnable(s1_store_id, 0.U, s1_fire)
  val s2_atomic_cmd = RegEnable(s1_atomic_cmd, 0.U(M_SZ.W), s1_fire)
  val s2_atomic_size = RegEnable(s1_atomic_size, 0.U, s1_fire)
  val s2_atomic_data = RegEnable(s1_atomic_data, 0.U, s1_fire)
  val s2_atomic_rob_ptr = RegEnable(s1_atomic_rob_ptr, 0.U.asTypeOf(new RobPtr), s1_fire)
  val s2_refill_mshr_id = RegEnable(s1_refill_mshr_id, 0.U, s1_fire)
  val s2_refill_is_store = RegEnable(s1_refill_is_store, false.B, s1_fire)
  val s2_refill_store_id = RegEnable(s1_refill_store_id, 0.U, s1_fire)
  val s2_probe_source = RegEnable(s1_probe_source, 0.U, s1_fire)
  val s2_probe_size = RegEnable(s1_probe_size, 0.U, s1_fire)
  val s2_probe_param = RegEnable(s1_probe_param, 0.U, s1_fire)
  val s2_probe_id = RegEnable(s1_probe_id, 0.U, s1_fire)
  val s2_victim_line_tag = RegEnable(s1_victim_line_tag, 0.U(tagBits.W), s1_fire)
  val s2_meta_vec = RegEnable(s1_meta_resp, 0.U.asTypeOf(io.metaArray_read.resp), s1_fire)

  val s2_store_miss = s2_req_type === REQ_STORE && !s2_hit

  s2_idx := RegEnable(s1_idx, 0.U, s1_fire)
  val s2_tag = s2_paddr(PAddrBits-1, untagBits)
  
  val s2_old_data = RegEnable(
    s1_old_data,
    0.U.asTypeOf(s1_old_data),
    s1_fire
  )

  val s2_atomic_word_idx = s2_paddr(offsetBits - 1, 3)
  val s2_atomic_old_word = s2_old_data(s2_atomic_word_idx)
  val s2_atomic_storegen = new StoreGen(s2_atomic_size, s2_paddr(2, 0), s2_atomic_data, wordBits / 8)
  val s2_atomic_loadgen = new LoadGen(s2_atomic_size, true.B, s2_paddr(2, 0), s2_atomic_old_word, false.B, wordBits / 8)
  val s2_atomic_mask = s2_atomic_storegen.mask
  val s2_atomic_store_word = s2_atomic_storegen.data
  val s2_atomic_store_wmask = FillInterleaved(8, s2_atomic_mask)

  val lrscValid = RegInit(false.B)
  val lrscAddr = Reg(UInt((PAddrBits - offsetBits).W))
  val lrscCount = RegInit(0.U(log2Ceil(81).W))
  // The reservation belongs to the LR instruction, not to the whole pipeline.
  // A redirect only invalidates it when that LR is on the flushed (younger) side.
  val lrscRobPtr = RegInit(0.U.asTypeOf(new RobPtr))

  when (lrscValid && !io.lrscHold) {
    when (lrscCount === 0.U) {
      lrscValid := false.B
    } .otherwise {
      lrscCount := lrscCount - 1.U
    }
  }

  when (lrscValid && lrscRobPtr.needFlush(io.redirect)) {
    lrscValid := false.B
    lrscCount := 0.U
  }

  val s2_sc_fail = s2_req_type === REQ_ATOMIC && s2_atomic_cmd === M_XSC &&
    !(lrscValid && lrscAddr === getBlockAddr(s2_paddr))
  val s2_atomic_miss = s2_req_type === REQ_ATOMIC && !s2_sc_fail && !s2_hit
  val s2_amo_exec = s2_req_type === REQ_ATOMIC && s2_hit && !s2_sc_fail &&
    s2_atomic_cmd =/= M_XLR && s2_atomic_cmd =/= M_XSC

  s2_fire := s2_valid && s3_ready 
  // Store miss: 如果 MissQueue 不 ready 或 WBQ 阻塞 miss req，则走 replay 路径（不分配 MSHR，让 SBuffer 之后重发）
  // 如果 wbq 接不住这个写回请求也不能发
  val s2_store_replay = s2_valid && s2_store_miss && (!io.store_miss_alloc.ready || io.wbq_block_miss_req)
  val s2_atomic_replay = s2_valid && s2_atomic_miss


  val miss_ready = Mux(
    s2_store_miss && !s2_store_replay,
    io.store_miss_alloc.ready,
    Mux(s2_atomic_miss, io.atomic_miss_alloc.ready, true.B)
  )

  // Keep the current S3 request until its writeback is accepted. A younger
  // request must neither overwrite it nor allocate a miss repeatedly in S2.
  val s3_can_accept = (!s3_valid || s4_ready) && !s3_amo_wait
  s3_ready := s3_can_accept && (!s3_valid || miss_ready)

  io.toMissQueue.s2_valid := s2_valid
  io.toMissQueue.s2_mshr_id := s2_refill_mshr_id

  // Store miss 分配到 MissQueue
  io.store_miss_alloc.valid := s2_valid && s3_can_accept && s2_store_miss && !io.wbq_block_miss_req
  io.store_miss_alloc.bits.paddr := s2_paddr
  io.store_miss_alloc.bits.vaddr := s2_vaddr
  io.store_miss_alloc.bits.data := s2_store_data.asUInt
  io.store_miss_alloc.bits.mask := s2_store_mask
  io.store_miss_alloc.bits.id := s2_store_id
  io.atomic_miss_alloc.valid := s2_valid && s3_can_accept && s2_atomic_miss
  io.atomic_miss_alloc.bits.paddr := s2_paddr
  io.atomic_miss_alloc.bits.vaddr := s2_vaddr

  when (io.store_miss_alloc.fire) {
    // printf(p"[MainPipe] store miss alloc paddr=0x${Hexadecimal(s2_paddr)} id=${s2_store_id}\n")
  }
  
  // 数据合并
  val s2_new_data = Wire(Vec(wordsPerBlock, UInt(wordBits.W)))

  
  when (s2_req_type === REQ_STORE) {
    val data_buffer = Wire(Vec(blockBytes, UInt(8.W)))
    for (i <- 0 until blockBytes) {
      data_buffer(i) := Mux(s2_store_mask(i), s2_store_data.asTypeOf(data_buffer)(i), s2_old_data.asTypeOf(data_buffer)(i))
    }

    s2_new_data := data_buffer.asUInt.asTypeOf(s2_new_data)

  } .elsewhen (s2_req_type === REQ_ATOMIC) {
    val atomic_line = WireInit(s2_old_data)
    val atomic_new_word = Mux(
      s2_atomic_cmd === M_XSC,
      (s2_atomic_old_word & ~s2_atomic_store_wmask) | (s2_atomic_store_word & s2_atomic_store_wmask),
      // AMOALU executes from the registered S3 line below.  Keep the S2
      // payload as the old line; it is replaced before the SRAM write.
      s2_atomic_old_word
    )
    atomic_line(s2_atomic_word_idx) := atomic_new_word
    s2_new_data := atomic_line
  } .elsewhen (s2_req_type === REQ_REFILL) {
    // Refill: 使用 MSHR 前递的数据
    s2_new_data := io.refill_data.asTypeOf(s2_new_data)
  } .otherwise {
    // Probe: 不修改数据
    s2_new_data := s2_old_data
  }
  
  // ========== Stage 3: 写入 Cache 和 Writeback ==========
  when (s2_fire) {
    s3_valid := true.B
    s3_amo_wait := s2_amo_exec
  } .elsewhen (s3_fire) {
    s3_valid := false.B
    s3_amo_wait := false.B
  } .elsewhen (s3_amo_wait) {
    // The AMO result is captured at this edge.  The following cycle may
    // perform the S3 write and response.
    s3_amo_wait := false.B
  }

  val s3_need_wb = WireInit(false.B)

  s4_ready := io.wb_req.ready || !s3_need_wb

  
  s3_fire := s3_valid && s4_ready && !s3_amo_wait
  
  val s3_req_type = RegEnable(s2_req_type, 0.U, s2_fire)
  val s3_vaddr = RegEnable(s2_vaddr, 0.U(ssParams.vaddrBitsExtended.W), s2_fire)
  val s3_paddr = RegEnable(s2_paddr, 0.U, s2_fire)
  val s3_hit = RegEnable(s2_hit, false.B, s2_fire)
  val s3_hit_way = RegEnable(s2_hit_way, 0.U, s2_fire)
  val s3_victim_way = RegEnable(s2_victim_way, 0.U, s2_fire)
  val s3_access_way = RegEnable(s2_access_way, 0.U, s2_fire)
  val s3_new_data = RegEnable(s2_new_data, 0.U.asTypeOf(s2_new_data), s2_fire)
  val s3_old_data = RegEnable(s2_old_data, 0.U.asTypeOf(s2_old_data), s2_fire)
  val s3_store_id = RegEnable(s2_store_id, 0.U, s2_fire)
  val s3_atomic_cmd = RegEnable(s2_atomic_cmd, 0.U(M_SZ.W), s2_fire)
  val s3_atomic_size = RegEnable(s2_atomic_size, 0.U, s2_fire)
  val s3_atomic_data = RegEnable(s2_atomic_data, 0.U, s2_fire)
  val s3_atomic_rob_ptr = RegEnable(s2_atomic_rob_ptr, 0.U.asTypeOf(new RobPtr), s2_fire)
  val s3_atomic_ret_data = RegEnable(s2_atomic_loadgen.data, 0.U, s2_fire)
  val s3_atomic_sc_fail = RegEnable(s2_sc_fail, false.B, s2_fire)
  val s3_atomic_replay = RegEnable(s2_atomic_replay, false.B, s2_fire)
  val s3_atomic_mshr_valid = RegEnable(io.atomic_miss_alloc.fire, false.B, s2_fire)
  val s3_atomic_mshr_id = RegEnable(io.atomic_miss_alloc_id, 0.U, s2_fire)
  val s3_refill_mshr_id = RegEnable(s2_refill_mshr_id, 0.U, s2_fire)
  val s3_refill_is_store = RegEnable(s2_refill_is_store, false.B, s2_fire)
  val s3_refill_store_id = RegEnable(s2_refill_store_id, 0.U, s2_fire)
  val s3_probe_source = RegEnable(s2_probe_source, 0.U, s2_fire)
  val s3_probe_size = RegEnable(s2_probe_size, 0.U, s2_fire)
  val s3_probe_param = RegEnable(s2_probe_param, 0.U, s2_fire)
  val s3_probe_id = RegEnable(s2_probe_id, 0.U, s2_fire)
  val s3_victim_line_tag = RegEnable(s2_victim_line_tag, 0.U(tagBits.W), s2_fire)
  val s3_meta_vec = RegEnable(s2_meta_vec, 0.U.asTypeOf(s2_meta_vec), s2_fire)
  val s3_store_repaly = RegEnable(s2_store_replay, false.B, s2_fire)

  
  s3_idx := RegEnable(s2_idx, 0.U, s2_fire)
  val s3_tag = s3_paddr(PAddrBits-1, untagBits)
  /** Refill miss 时写回 victim：物理块地址 = victim_tag || set_idx || block_offset(0) */
  val s3_victim_wb_paddr = Cat(s3_victim_line_tag, s3_idx, 0.U(offsetBits.W))
  val s3_victim_meta = s3_meta_vec(s3_victim_way)
  val s3_victim_valid = s3_victim_meta =/= 0.U
  val s3_victim_dirty = s3_victim_meta === 3.U
  val s3_probe_meta = Mux(s3_hit, s3_meta_vec(s3_hit_way), 0.U(2.W))
  val s3_probe_has_line = s3_hit
  val s3_probe_dirty = s3_probe_meta === 3.U
  val s3_atomic_word_idx = s3_paddr(offsetBits - 1, 3)
  val s3_atomic_storegen = new StoreGen(s3_atomic_size, s3_paddr(2, 0), s3_atomic_data, wordBits / 8)
  val s3_atomic_mask = s3_atomic_storegen.mask
  val s3_atomic_store_word = s3_atomic_storegen.data
  val s3_amo_exec = s3_req_type === REQ_ATOMIC && s3_hit && !s3_atomic_replay &&
    !s3_atomic_sc_fail && s3_atomic_cmd =/= M_XLR && s3_atomic_cmd =/= M_XSC
  val s3_amoalu = Module(new AMOALU(wordBits))
  s3_amoalu.io.mask := s3_atomic_mask
  s3_amoalu.io.cmd := s3_atomic_cmd
  s3_amoalu.io.lhs := s3_old_data(s3_atomic_word_idx)
  s3_amoalu.io.rhs := s3_atomic_store_word
  val s3_amo_result = RegInit(0.U(wordBits.W))
  when (s3_amo_wait) {
    s3_amo_result := s3_amoalu.io.out
  }
  val s3_amo_line = WireInit(s3_old_data)
  when (s3_amo_exec) {
    s3_amo_line(s3_atomic_word_idx) := s3_amo_result
  }
  val s3_atomic_hit_write = s3_req_type === REQ_ATOMIC &&
    !s3_atomic_replay &&
    !s3_atomic_sc_fail &&
    (s3_atomic_cmd =/= M_XLR)
  
  // 写入 Tag 数组
  io.tagArray_write.valid := s3_fire && (s3_req_type === REQ_REFILL)
  io.tagArray_write.set := s3_idx
  io.tagArray_write.way := s3_access_way
  io.tagArray_write.tag := s3_tag

  dontTouch(io.tagArray_write)
  
  // 写入 Data 数组（所有 bank）
  io.dataArray_write.valid := s3_fire &&
    !(s3_req_type === REQ_STORE && !s3_hit) &&
    (s3_req_type =/= REQ_PROBE) &&
    !(s3_req_type === REQ_ATOMIC && (!s3_atomic_hit_write || !s3_hit))
  io.dataArray_write.set := s3_idx
  io.dataArray_write.bank := 0.U
  io.dataArray_write.way := s3_access_way
  io.dataArray_write.data := Mux(s3_amo_exec, s3_amo_line.asUInt, s3_new_data.asUInt)

  dontTouch(io.dataArray_write)

  // // 先不管mata了
  // // 写入 Meta 数组
  val s3_new_meta = WireInit(0.U(2.W))
  val s3_probe_report_param = WireInit(TLPermissions.NtoN)
  val s3_probe_need_data = WireInit(false.B)
  val s3_probe_next_meta = WireInit(0.U(2.W))
  when (s3_req_type === REQ_STORE) {
    s3_new_meta := 3.U  // Dirty
  } .elsewhen (s3_req_type === REQ_ATOMIC) {
    s3_new_meta := 3.U
  } .elsewhen (s3_req_type === REQ_REFILL) {
    s3_new_meta := Mux(s3_refill_is_store, 3.U, 2.U)  // store refill -> Dirty
  } .elsewhen (s3_req_type === REQ_PROBE) {
    switch (s3_probe_param) {
      is (TLPermissions.toT) {
        switch (s3_probe_meta) {
          is (3.U) {
            s3_probe_need_data := true.B
            s3_probe_report_param := TLPermissions.TtoT
            s3_probe_next_meta := 2.U
          }
          is (2.U) {
            s3_probe_report_param := TLPermissions.TtoT
            s3_probe_next_meta := 2.U
          }
          is (1.U) {
            s3_probe_report_param := TLPermissions.BtoB
            s3_probe_next_meta := 1.U
          }
          is (0.U) {
            s3_probe_report_param := TLPermissions.NtoN
            s3_probe_next_meta := 0.U
          }
        }
      }
      is (TLPermissions.toB) {
        switch (s3_probe_meta) {
          is (3.U) {
            s3_probe_need_data := true.B
            s3_probe_report_param := TLPermissions.TtoB
            s3_probe_next_meta := 1.U
          }
          is (2.U) {
            s3_probe_report_param := TLPermissions.TtoB
            s3_probe_next_meta := 1.U
          }
          is (1.U) {
            s3_probe_report_param := TLPermissions.BtoB
            s3_probe_next_meta := 1.U
          }
          is (0.U) {
            s3_probe_report_param := TLPermissions.NtoN
            s3_probe_next_meta := 0.U
          }
        }
      }
      is (TLPermissions.toN) {
        switch (s3_probe_meta) {
          is (3.U) {
            s3_probe_need_data := true.B
            s3_probe_report_param := TLPermissions.TtoN
            s3_probe_next_meta := 0.U
          }
          is (2.U) {
            s3_probe_report_param := TLPermissions.TtoN
            s3_probe_next_meta := 0.U
          }
          is (1.U) {
            s3_probe_report_param := TLPermissions.BtoN
            s3_probe_next_meta := 0.U
          }
          is (0.U) {
            s3_probe_report_param := TLPermissions.NtoN
            s3_probe_next_meta := 0.U
          }
        }
      }
    }
    s3_new_meta := s3_probe_next_meta
  }
  
  val s3_probe_meta_change = s3_probe_has_line && (s3_probe_next_meta =/= s3_probe_meta)
  io.metaArray_write.valid := s3_fire &&
    (Mux(
      s3_req_type === REQ_PROBE,
      s3_probe_meta_change,
      Mux(
        s3_req_type === REQ_ATOMIC,
        s3_atomic_hit_write && s3_hit,
        !(s3_req_type === REQ_STORE && !s3_hit)
      )
    ))
  io.metaArray_write.set := s3_idx
  io.metaArray_write.way := Mux(s3_req_type === REQ_PROBE, s3_hit_way, s3_access_way)
  io.metaArray_write.meta := s3_new_meta

  
  // 更新 PLRU
  io.plru_update.valid := s3_fire && s3_hit && (s3_req_type =/= REQ_PROBE) && !(s3_req_type === REQ_ATOMIC && s3_atomic_replay)
  io.plru_update.set := s3_idx
  io.plru_update.way := s3_hit_way
  
  // 发送 Writeback 请求
  val s3_wb_cmd = WireInit(0.U(2.W))
  val s3_wb_has_data = WireInit(false.B)
  val s3_wb_param = WireInit(0.U(3.W))
  val s3_wb_size = WireInit(SSTileLink.lineSize.U(3.W))
  val s3_wb_c_source = WireInit(0.U(ssParams.idBits.W))
  val s3_wb_needs_release_ack = WireInit(false.B)
  val s3_wb_data = WireInit(s3_old_data)
  
  when (s3_req_type === REQ_REFILL && !s3_hit && s3_victim_valid && s3_victim_dirty) {
    // Refill miss: victim 行有效且为 Dirty 时才写回
    s3_need_wb := true.B
    s3_wb_cmd := 0.U  // Release
    s3_wb_has_data := true.B
    s3_wb_param := 0.U
    s3_wb_needs_release_ack := true.B
  } .elsewhen (s3_req_type === REQ_PROBE) {
    s3_need_wb := true.B
    s3_wb_cmd := 1.U  // ProbeAck
    s3_wb_has_data := s3_probe_has_line && s3_probe_need_data
    s3_wb_param := Mux(s3_probe_has_line, s3_probe_report_param, TLPermissions.NtoN)
    s3_wb_size := s3_probe_size
    s3_wb_c_source := s3_probe_source
  }
  
  io.wb_req.valid := s3_valid && !s3_amo_wait && s3_need_wb
  // Refill 替换写回：必须用 victim 行的 tag；请求 paddr 对应的是即将装入的新行
  io.wb_req.bits.paddr := Mux(s3_req_type === REQ_REFILL && !s3_hit, s3_victim_wb_paddr, s3_paddr)
  io.wb_req.bits.data := s3_wb_data
  io.wb_req.bits.cmd := s3_wb_cmd
  io.wb_req.bits.has_data := s3_wb_has_data
  io.wb_req.bits.param := s3_wb_param
  io.wb_req.bits.size := s3_wb_size
  io.wb_req.bits.c_source := s3_wb_c_source
  io.wb_req.bits.needs_release_ack := s3_wb_needs_release_ack
  
  // 响应信号
  val s3_store_replay_fire = s3_fire && s3_store_repaly
  val s3_store_hit_fire = s3_fire && (s3_req_type === REQ_STORE) && s3_hit
  superscalar.perf.PerformanceAnalysis.observe("dcache_store", Seq(
    "lookup_attempts" -> (s2_fire && s2_req_type === REQ_STORE).asUInt,
    "tag_hits" -> (s2_fire && s2_req_type === REQ_STORE && s2_hit).asUInt,
    "tag_misses" -> (s2_fire && s2_req_type === REQ_STORE && !s2_hit).asUInt,
    "miss_accepted" -> io.store_miss_alloc.fire.asUInt,
    "replay_results" -> s3_store_replay_fire.asUInt,
    "hit_responses" -> s3_store_hit_fire.asUInt,
    "s2_held_cycles" -> (s2_valid && s2_req_type === REQ_STORE && !s2_fire).asUInt
  ))
  val refill_store_fire = io.refill_resp.valid && io.refill_resp.bits.is_store
  val s3_atomic_fire = s3_fire && (s3_req_type === REQ_ATOMIC)

  when (s3_store_replay_fire) {
    // printf(p"[MainPipe] store replay paddr=0x${Hexadecimal(s3_paddr)} miss_alloc_ready=${io.store_miss_alloc.ready} wbq_block=${io.wbq_block_miss_req}\n")
  }

  io.store_resp.valid := s3_store_hit_fire || refill_store_fire || s3_store_replay_fire
  io.store_resp.bits.replay := s3_store_replay_fire
  io.store_resp.bits.refill_success := refill_store_fire
  io.store_resp.bits.hit := s3_store_hit_fire 

  io.store_resp.bits.id := Mux(
    refill_store_fire,
    io.refill_resp.bits.store_id,
    s3_store_id
  )
  
  io.refill_resp.valid := s3_fire && (s3_req_type === REQ_REFILL)
  io.refill_resp.bits.mshr_id := s3_refill_mshr_id
  io.refill_resp.bits.is_store := s3_refill_is_store
  io.refill_resp.bits.store_id := s3_refill_store_id
  
  io.probe_resp.valid := s3_fire && (s3_req_type === REQ_PROBE)
  io.probe_resp.bits.success := true.B
  io.probe_resp.bits.id := s3_probe_id
  io.atomic_resp.valid := s3_atomic_fire
  io.atomic_resp.bits.data := Mux(s3_atomic_cmd === M_XSC, Mux(s3_atomic_sc_fail, 1.U, 0.U), s3_atomic_ret_data)
  io.atomic_resp.bits.scFail := s3_atomic_sc_fail
  io.atomic_resp.bits.replay := s3_atomic_replay
  io.atomic_resp.bits.mshrIdValid := s3_atomic_mshr_valid
  io.atomic_resp.bits.mshrId := s3_atomic_mshr_id

  val s3_atomic_flush = s3_atomic_rob_ptr.needFlush(io.redirect)

  when (s3_fire && s3_req_type === REQ_ATOMIC && !s3_atomic_flush) {
    when (s3_atomic_cmd === M_XLR && s3_hit && !s3_atomic_replay) {
      lrscValid := true.B
      lrscAddr := getBlockAddr(s3_paddr)
      lrscCount := 79.U
      lrscRobPtr := s3_atomic_rob_ptr
    } .elsewhen (s3_atomic_cmd === M_XSC && !s3_atomic_replay) {
      lrscValid := false.B
      lrscCount := 0.U
    }
  }

  when (!io.flush && s3_fire && s3_req_type === REQ_STORE && s3_hit && lrscValid && lrscAddr === getBlockAddr(s3_paddr)) {
    lrscValid := false.B
    lrscCount := 0.U
  }
  when (s3_fire && s3_req_type === REQ_ATOMIC && !s3_atomic_flush && !s3_atomic_replay &&
    lrscValid && lrscAddr === getBlockAddr(s3_paddr) &&
    s3_atomic_cmd =/= M_XLR && s3_atomic_cmd =/= M_XSC) {
    lrscValid := false.B
    lrscCount := 0.U
  }
  when (!io.flush && s3_fire && s3_req_type === REQ_REFILL && !s3_hit && s3_victim_valid && lrscValid && lrscAddr === getBlockAddr(s3_victim_wb_paddr)) {
    lrscValid := false.B
    lrscCount := 0.U
  }
  when (!io.flush && s3_fire && s3_req_type === REQ_PROBE && s3_probe_has_line && lrscValid && lrscAddr === getBlockAddr(s3_paddr)) {
    lrscValid := false.B
    lrscCount := 0.U
  }
  
  // ========== 调试信息 ==========
  when (s3_fire) {
    when (s3_req_type === REQ_STORE) {
      when (s3_hit) {
        // printf(p"[MainPipe] Store hit: paddr=0x${Hexadecimal(s3_paddr)}\n")
      } .otherwise {
        // printf(p"[MainPipe] Store miss: paddr=0x${Hexadecimal(s3_paddr)}\n")
      }
    } .elsewhen (s3_req_type === REQ_REFILL) {
      // printf(p"[MainPipe] Refill: paddr=0x${Hexadecimal(s3_paddr)}, mshr_id=$s3_refill_mshr_id\n")
    } .elsewhen (s3_req_type === REQ_PROBE) {
      // printf(p"[MainPipe] Probe: paddr=0x${Hexadecimal(s3_paddr)}\n")
    }
  }
}

object MainPipe {
  def apply(params: NonBlockingDCacheParams)(implicit p: Parameters): MainPipe = {
    Module(new MainPipe(params))
  }
}
