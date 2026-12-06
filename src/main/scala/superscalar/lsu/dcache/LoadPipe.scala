package superscalar.lsu.dcache

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.lsu._
import utility.DataHoldBypass

/**
 * LoadPipe - Load 访存流水线
 * 
 * 4 级流水线处理 Load 请求：
 * - Stage 0: 接收虚拟地址，并行发起 tag、meta 和所有 way 的 data 读
 * - Stage 1: 接收物理地址，比较 tag/meta，并从预读的 way 数据中选择命中项
 * - Stage 2: 输出命中数据；如果 miss 则向 MissQueue 发送请求
 * - Stage 3: 更新替换算法状态
 * 
 */
class LoadPipe(params: NonBlockingDCacheParams, perfIndex: Int = 0)(implicit p: Parameters) extends SSModule {
  val io = IO(new Bundle {
    // 来自 LoadUnit 的请求
    val req = Flipped(new DCacheLoadIO(params))
    
    // Tag 数组读接口
    val tagArray_read = new Bundle {
      val want = Output(Bool())
      val ready = Input(Bool())
      val req = Output(new Bundle {
        val valid = Bool()
        val bits = UInt(params.indexBits.W)
      })
      val resp = Input(Vec(params.nWays, UInt(params.tagBits.W)))
    }
    
    // Data 数组读接口
    val dataArray_read = new Bundle {
      val want = Output(Bool())
      val ready = Input(Bool())
      val req = Output(new Bundle {
        val valid = Bool()
        val bits = UInt((params.indexBits + log2Ceil(params.nBanks) + log2Ceil(params.nWays)).W)
      })
      val resp = Input(Vec(params.nWays, UInt(params.wordBits.W)))
    }

    val dataArrayConflict = Input(Bool())
    
    // Meta 数组读：S0 req.valid + req.bits(set)，S1 用 resp（与 tag 一拍对齐）
    val metaArray_read = new Bundle {
      // `want` is the pre-arbitration request. `req.valid` is asserted only
      // after the top-level DCache grants the single SRAM read port.
      val want = Output(Bool())
      val ready = Input(Bool())
      val req = Output(new Bundle {
        val valid = Bool()
        val bits = UInt(params.indexBits.W)
      })
      val resp = Input(Vec(params.nWays, UInt(2.W)))
    }
    
    // PLRU 更新接口
    val plru_update = Output(new Bundle {
      val valid = Bool()
      val set = UInt(params.indexBits.W)
      val way = UInt(log2Ceil(params.nWays).W)
    })
    
    // MissQueue 分配接口
    val mshr_alloc = Decoupled(new Bundle {
      val paddr = UInt(PAddrBits.W)
      val vaddr = UInt(ssParams.vaddrBitsExtended.W)
    })
    
    // MSHR 前递接口
    val mshr_forward = new Bundle {
      val req_paddr = Output(UInt(PAddrBits.W))  // s2 阶段的物理地址
      val resp_valid = Input(Bool())
      val resp_data = Input(UInt(params.wordBits.W))
    }

    val mshr_id = Input(UInt(log2Ceil(params.nMSHRs).W))
    
    // 性能计数器
    val perf = Output(new Bundle {
      val hit = Bool()
      val miss = Bool()
    })
    
    // Flush 信号
    // val flush = Input(Bool())

  })
  
  import params._
  
  // ========== 流水线控制信号 ==========
  val s0_valid = WireInit(false.B)
  val s1_valid = RegInit(false.B)
  val s2_valid = RegInit(false.B)
  val s3_valid = RegInit(false.B)
  
  val s0_ready = WireInit(false.B)
  val s1_ready = WireInit(false.B)
  val s2_ready = WireInit(false.B)
  
  val s0_fire = WireInit(false.B)
  val s1_fire = WireInit(false.B)
  val s2_fire = WireInit(false.B)
  val s3_fire = WireInit(false.B)

  val s1_kill = io.req.toDcache.s1_kill
  val s1_can_advance = s2_ready && !s1_kill && io.req.toDcache.s1_allow
  val s1_data_slot_ready = !s1_valid || s1_can_advance || s1_kill

  dontTouch(s0_fire)
  dontTouch(s1_fire)
  dontTouch(s2_fire)
  dontTouch(s3_fire)
  dontTouch(s0_ready)
  dontTouch(s1_ready)
  dontTouch(s2_ready)
  
  // ========== Stage 0: Tag Access ==========
  s0_valid := io.req.toDcache.s0_valid
  s0_fire := s0_valid && s1_ready && io.metaArray_read.ready &&
    io.tagArray_read.ready && io.dataArray_read.ready
  s0_ready := s1_ready && io.metaArray_read.ready &&
    io.tagArray_read.ready && io.dataArray_read.ready
  io.req.fromDcache.s0_ready := s0_ready

  
  val s0_vaddr = io.req.toDcache.s0_vaddr
  val s0_idx = s0_vaddr(untagBits-1, offsetBits)
  val s0_bank_idx = getBankIdx(s0_vaddr)

  io.metaArray_read.want := s0_valid && s1_ready
  io.tagArray_read.want := s0_valid && s1_ready
  // Data can be granted before tag/meta. S0 remains stable until all three
  // arrays grant the same lookup, so only the grant on s0_fire is consumed.
  io.dataArray_read.want := s0_valid && s1_data_slot_ready

  val s0_data_idx = Cat(0.U(log2Ceil(nWays).W), s0_idx, s0_bank_idx)
  io.dataArray_read.req.valid := io.dataArray_read.want && io.dataArray_read.ready
  io.dataArray_read.req.bits := s0_data_idx
  
  // 读取 tag 数组
  io.tagArray_read.req.valid := s0_fire
  io.tagArray_read.req.bits := s0_idx

  io.metaArray_read.req.valid := s0_fire
  io.metaArray_read.req.bits := s0_idx
  
  // ========== Stage 1: Tag Compare and Data Access ==========
  // 这里不加flush 因为可以直接控制req.valid的
  when (s0_fire) {
    s1_valid := true.B
  } .elsewhen (s1_fire) {
    s1_valid := false.B
  } .elsewhen (io.req.toDcache.s1_kill) {
    s1_valid := false.B
  }
  
  val s1_vaddr = RegEnable(s0_vaddr, 0.U.asTypeOf(s0_vaddr), s0_fire)
  val s1_paddr = io.req.toDcache.s1_paddr

  // The meta SRAM is shared with MainPipe. Its response mux can change
  // while this pipe's S1 stage is stalled, so retain the response belonging
  // to the accepted S0 request just as we do for the tag array.
  val s1_meta_rdata = DataHoldBypass(io.metaArray_read.resp, RegNext(s0_fire))
  
  val s1_idx = getIdx(s1_vaddr)
  val s1_tag = s1_paddr(PAddrBits-1, untagBits)
  val s1_bank_idx = getBankIdx(s1_vaddr)

  dontTouch(s1_idx)
  dontTouch(s1_tag)
  dontTouch(s1_bank_idx)
  
  // Tag 比较
  val s1_tag_rdata = DataHoldBypass(io.tagArray_read.resp, RegNext(s0_fire))
  val s1_tag_hit = Wire(Vec(nWays, Bool()))

  // 行有效由 meta 表示：2'b00 为 invalid；resp 对应 S0 对 s0_idx 的读，与 tag_rdata 同拍
  for (i <- 0 until nWays) {
    s1_tag_hit(i) := (s1_meta_rdata(i) =/= 0.U(2.W)) && s1_tag_rdata(i) === s1_tag && !s1_kill
  }
  
  val s1_hit = s1_tag_hit.reduce(_||_)
  val s1_hit_way = OHToUInt(s1_tag_hit)
  val s1_data_ways = DataHoldBypass(
    io.dataArray_read.resp,
    RegNext(io.dataArray_read.req.valid, false.B)
  )
  val s1_cache_data = Mux1H(s1_tag_hit.asUInt, s1_data_ways)

  // A denied data-port grant is a replay, not an S1 stall. Only LSU
  // backpressure holds this lookup; the arbiter grant must not feed ready.
  s1_fire := s1_valid && s1_can_advance
  s1_ready := !s1_valid || s1_can_advance || s1_kill
  io.req.fromDcache.s1_ready := s1_ready

  // Remember a replaced/invalidated lookup throughout an S1 stall. Checking
  // only the eventual read cycle misses a refill that took the port one or
  // more cycles earlier. Replay in S2 rather than lengthening the S1 ready
  // path or returning data selected by a stale hit-way snapshot.
  val s1_array_conflict = RegInit(false.B)
  when (s0_fire || s1_kill || s1_fire) {
    s1_array_conflict := false.B
  } .elsewhen (s1_valid && io.dataArrayConflict) {
    s1_array_conflict := true.B
  }
  
  // ========== Stage 2: Data Response and Miss Handling ==========

  when (s1_fire) {
    s2_valid := true.B
  } .elsewhen (s2_fire) {
    s2_valid := false.B
  } .elsewhen (io.req.toDcache.s2_kill) {
    s2_valid := false.B
  }

  s2_fire := s2_valid && !io.req.toDcache.s2_kill
  
  val s2_hit = RegEnable(s1_hit, false.B, s1_fire)
  val s2_paddr = RegEnable(s1_paddr, 0.U, s1_fire)
  val s2_vaddr = RegEnable(s1_vaddr, 0.U.asTypeOf(s1_vaddr), s1_fire)
  val s2_tag_hit = RegEnable(s1_tag_hit, 0.U.asTypeOf(s1_tag_hit), s1_fire)
  val s2_hit_way = RegEnable(s1_hit_way, 0.U, s1_fire)
  val s2_data_array_conflict = RegEnable(
    s1_array_conflict || io.dataArrayConflict,
    false.B,
    s1_fire
  )
  
  // 输出 s2_paddr 用于 MSHR 前递查询
  io.mshr_forward.req_paddr := s2_paddr
  
  val s2_cache_data = RegEnable(s1_cache_data, 0.U(params.wordBits.W), s1_fire)
  
  // MSHR 前递：如果 cache miss 但 MSHR 有数据，则使用 MSHR 数据
  val s2_mshr_hit = io.mshr_forward.resp_valid
  val s2_final_hit = s2_hit || s2_mshr_hit
  val s2_data = Mux(s2_mshr_hit, io.mshr_forward.resp_data, s2_cache_data)
  
  // Load 响应
  io.req.fromDcache.s2_hit := s2_final_hit
  io.req.fromDcache.s2_miss := s2_valid && !s2_final_hit
  io.req.fromDcache.s2_data := s2_data
  io.req.fromDcache.s2_mshr_id := io.mshr_id
  io.req.fromDcache.s2_replay := s2_fire && !s2_hit && !s2_mshr_hit && !io.mshr_alloc.ready
  // A refill during an S1 stall invalidates a miss snapshot too. Replaying
  // that lookup must not launch a second miss that can overwrite dirty data.
  io.req.fromDcache.s2_data_array_conflict := s2_fire && s2_data_array_conflict
  
  // Miss 处理：向 MissQueue 分配 MSHR
  // 只有在 cache miss 且 MSHR 也 miss 时才分配新的 MSHR
  io.mshr_alloc.valid := s2_fire && !s2_hit && !s2_mshr_hit && !s2_data_array_conflict
  io.mshr_alloc.bits.paddr := s2_paddr
  io.mshr_alloc.bits.vaddr := s2_vaddr

  s2_ready := true.B  // s2 总是 ready

  
  // // ========== Stage 3: Update Replacement ==========
  // when (io.flush) {
  //   s3_valid := false.B
  // } .elsewhen (s2_fire) {
  //   s3_valid := true.B
  // } .elsewhen (s3_fire) {
  //   s3_valid := false.B
  // }
  
  // s3_fire := s3_valid && !io.flush
  
  // val s3_hit = RegEnable(s2_hit, false.B, s2_fire)
  // val s3_idx = RegEnable(s2_paddr(untagBits-1, offsetBits), 0.U, s2_fire)
  // val s3_hit_way = RegEnable(s2_hit_way, 0.U, s2_fire)
  
  // // 更新 PLRU（仅在 hit 时）
  io.plru_update.valid := s2_fire && s2_hit && !s2_data_array_conflict
  io.plru_update.set := getIdx(s2_vaddr)
  io.plru_update.way := s2_hit_way
  
  // // ========== 性能计数器 ==========
  io.perf.hit := s2_fire && s2_hit && !s2_data_array_conflict
  io.perf.miss := s2_fire && !s2_hit
  // Invalidated SRAM responses are replay attempts, not usable tag lookups.
  // Reissued loads count again; this is not a per-uop first-access metric.
  val perfClassified = s2_fire && !s2_data_array_conflict
  val s1_hold = s1_valid && !s1_kill && !s1_can_advance
  val s1_hold_s2_not_ready = s1_hold && !s2_ready
  val s1_hold_store_forward = s1_hold && io.req.toDcache.s1_block_store_forward
  val s1_hold_flush = s1_hold && io.req.toDcache.s1_block_flush
  val s1_hold_other = s1_hold && !s1_hold_s2_not_ready &&
    !s1_hold_store_forward && !s1_hold_flush
  superscalar.perf.PerformanceAnalysis.observe(s"dcache_load$perfIndex", Seq(
    "probe_accepts" -> s0_fire.asUInt,
    "attempts" -> s2_fire.asUInt,
    "classified" -> perfClassified.asUInt,
    "tag_hits" -> (perfClassified && s2_hit).asUInt,
    "tag_misses" -> (perfClassified && !s2_hit).asUInt,
    "mshr_forwarded_misses" -> (perfClassified && !s2_hit && s2_mshr_hit).asUInt,
    "array_hit_and_mshr_forward" -> (perfClassified && s2_hit && s2_mshr_hit).asUInt,
    "array_replays" -> (s2_fire && s2_data_array_conflict).asUInt,
    "mshr_requests" -> io.mshr_alloc.valid.asUInt,
    "mshr_accepted" -> io.mshr_alloc.fire.asUInt,
    "mshr_full_replays" -> (perfClassified && !s2_hit && !s2_mshr_hit && !io.mshr_alloc.ready).asUInt,
    "s0_blocked_cycles" -> (s0_valid && !s0_ready).asUInt,
    "s1_held_cycles" -> s1_hold.asUInt,
    "s1_hold_s2_not_ready" -> s1_hold_s2_not_ready.asUInt,
    "s1_hold_store_forward" -> s1_hold_store_forward.asUInt,
    "s1_hold_flush" -> s1_hold_flush.asUInt,
    "s1_hold_other" -> s1_hold_other.asUInt
  ))
  
  // ========== 调试信息 ==========
  when (s2_fire && s2_hit) {
    // printf(p"[LoadPipe] Hit: paddr=0x${Hexadecimal(s2_paddr)}, data=0x${Hexadecimal(s2_data)}\n")
  }
  
  when (s2_fire && !s2_hit) {
    // printf(p"[LoadPipe] Miss: paddr=0x${Hexadecimal(s2_paddr)}\n")
  }

  // ========== 断言 ==========
  // 确保最多只有一路命中
  assert(PopCount(s1_tag_hit) <= 1.U || !s1_valid, "Multiple ways hit in LoadPipe")

}

object LoadPipe {
  def apply(params: NonBlockingDCacheParams)(implicit p: Parameters): LoadPipe = {
    Module(new LoadPipe(params))
  }
}
