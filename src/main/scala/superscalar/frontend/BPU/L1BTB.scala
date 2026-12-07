package superscalar.frontend.BPU

import chisel3._
import chisel3.util._
import superscalar._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.frontend.BPU.{BranchPredictionUpdate, BranchPrediction}

import chisel3.util.random._


// L1 BTB 参数（可根据需要调整容量/路数）
case class L1BTBParams(
  nSets: Int = 256,
  nWays: Int = 2,
  offsetSz: Int = 13
)

// s0 阶段 （ 请求/索引计算阶段）
// s1阶段  （匹配/命中检测阶段）
// s2阶段  （输出返回的结果）
// s3阶段  （继续输出结果）



/**
 * L1BTB - Level-1 Branch Target Buffer
 *
 * 作为 uBTB 之后的更大 BTB，用于提高命中率。
 * 核心结构基于原来的 rBTB，实现两级流水：
 * - S0：接收请求，计算索引并发起对 meta / btb 的读
 * - S1：根据读出结果做 tag 匹配，生成预测结果（方向 + 目标地址）
 *
 * Each bank has its own tag. Prediction, masked training and way selection
 * must preserve that independent-bank contract, including after replacement.
 */
class L1BTB(params: L1BTBParams)(implicit p: Parameters) extends SSModule {
  val io = IO(new Bundle {
    // 预测请求
    val bpu_req = new Bundle {
      val s0_valid = Input(Bool())
      val s0_vpc = Input(UInt(ssParams.vaddrBitsExtended.W))
    }
    val update = Flipped(Decoupled(new BranchPredictionUpdate))
    val lookup_ready = Output(Bool())
    val bpu_resp = Vec(ssParams.bankWidth, new BranchPrediction)

    val meta  = Output(UInt((ssParams.bankWidth * 2).W))
    val doing_reset = Output(Bool())
    val invalidation_busy = Output(Bool())

    val stage_fire = Input(Vec(3, Bool()))
    val flush = Input(Bool())

  })

  val bankWidth = ssParams.bankWidth
  private val fetchBlockShift = log2Ceil(ssParams.fetchWidth) + 1
  val nSets         = params.nSets
  val nWays         = params.nWays
  // 一个表项存放的是 bankWidth 个 bank 的 meta 和 entry
  // tag 的总位数: 1 是由于两字节对齐, fetchWidth 区分 bank, nSets 区分 set, 剩下作为 tag
  val tagSz         = ssParams.vaddrBitsExtended - log2Ceil(nSets) - log2Ceil(ssParams.fetchWidth) - 1
  val offsetSz      = params.offsetSz
  val nWrBypassEntries = 2

  val btbMetaSz = tagSz + 2 + 1 + 2
  val btbEntrySz = offsetSz

  require(nSets > 1 && isPow2(nSets), "L1BTB sets must be a power of two greater than one")
  require(nWays > 1 && isPow2(nWays), "L1BTB ways must be a power of two greater than one")



  // offset
  // btb 存放的数据
  class L1BTBEntry extends Bundle {
    val offset = SInt(params.offsetSz.W)
  }

  class L1BTBMeta extends Bundle {
    val valid = Bool()     // 表项是否已经被初始化/写入
    val is_cfi = Bool()   // 是否是控制流指令
    val is_br = Bool()   // 是否是分支指令
    val is_rvc = Bool()
    val rvc_known = Bool()
    val tag = UInt(tagSz.W)
  }

  class Meta extends Bundle {
    val way = UInt(log2Ceil(nWays).W)
  }

  // 复位逻辑
  val doing_reset = RegInit(true.B)
  val reset_idx   = RegInit(0.U(log2Ceil(nSets).W))
  reset_idx := reset_idx + doing_reset
  when (reset_idx === (nSets-1).U) { doing_reset := false.B }

  io.doing_reset := doing_reset

  val meta = Seq.fill(nWays) { SyncReadMem(nSets, Vec(bankWidth, UInt(btbMetaSz.W))) }
  val btb = Seq.fill(nWays) { SyncReadMem(nSets, Vec(bankWidth, UInt(btbEntrySz.W))) }


  val s0_idx = io.bpu_req.s0_vpc >> (log2Ceil(ssParams.fetchWidth) + 1) // 其实就是移动了 fetchBytes , 按照取指块为粒度
  val s0_valid = io.bpu_req.s0_valid && !doing_reset // 握手成功

  private val singlePortedBtb = ssParams.storageType.isSram
  val update_queue = Module(new Queue(new BranchPredictionUpdate, 8, pipe = true))
  update_queue.io.enq <> io.update

  // Training and invalidation share one ordered mutation pipeline. The SRAM
  // response belongs to this transaction, never to prediction-time way meta.
  val s_idle :: s_read_response :: s_write :: Nil = Enum(3)
  val update_state = RegInit(s_idle)
  val update_req = Reg(new BranchPredictionUpdate)
  val update_set = Reg(UInt(log2Ceil(nSets).W))
  val update_way_mask = RegInit(0.U(nWays.W))
  val update_meta_data = Reg(Vec(nWays, Vec(bankWidth, new L1BTBMeta)))
  val update_target_way = Reg(UInt(log2Ceil(nWays).W))
  val update_target_valid = RegInit(false.B)
  val update_target_data = Reg(new L1BTBEntry)

  val update_read_start = update_state === s_idle && update_queue.io.deq.valid && !doing_reset
  update_queue.io.deq.ready := update_state === s_idle && !doing_reset
  val update_read_addr = (update_queue.io.deq.bits.pc >> fetchBlockShift)(log2Ceil(nSets) - 1, 0)
  val update_write = update_state === s_write
  val prediction_set = s0_idx(log2Ceil(nSets) - 1, 0)
  val write_conflicts_prediction = update_write &&
    (if (singlePortedBtb) true.B else prediction_set === update_set)
  io.lookup_ready := !doing_reset && !update_read_start && !write_conflicts_prediction
  // Kept for existing debug consumers: now includes every ordered mutation.
  io.invalidation_busy := update_queue.io.deq.valid || update_state =/= s_idle

  when (update_read_start) {
    update_req := update_queue.io.deq.bits
    update_set := update_read_addr
    update_state := s_read_response
  }.elsewhen (update_write) {
    update_state := s_idle
  }

  val s0_fire = io.stage_fire(0)
  val s1_fire = io.stage_fire(1)
  val s2_fire = io.stage_fire(2)


  val s1_idx = RegEnable(s0_idx, 0.U(s0_idx.getWidth.W), s0_fire)
  val s0_block_pc = io.bpu_req.s0_vpc &
    (~((ssParams.fetchBytes - 1).U(ssParams.vaddrBitsExtended.W)))
  val s1_pc = RegEnable(s0_block_pc, 0.U(ssParams.vaddrBitsExtended.W), s0_fire)
  val s1_valid = RegInit(false.B)
  when (io.flush) {
    s1_valid := false.B
  }.elsewhen (s0_fire) {
    s1_valid := s0_valid && io.lookup_ready
  }.elsewhen (s1_fire) {
    s1_valid := false.B
  }


  val prediction_read = s0_fire && s0_valid && io.lookup_ready
  when (s0_fire && s0_valid) {
    assert(io.lookup_ready, "L1BTB lookup fired without its SRAM port")
  }
  val memory_read = prediction_read || update_read_start
  val memory_read_addr = Mux(update_read_start, update_read_addr, prediction_set)

  val s1_req_rbtb_raw = VecInit(btb.zipWithIndex.map { case (mem, way) =>
    val write_target = update_write && update_target_valid && update_target_way === way.U
    val write_enable = doing_reset || write_target
    val write_addr = Mux(doing_reset, reset_idx, update_set)
    val write_data = Mux(doing_reset, 0.U.asTypeOf(Vec(bankWidth, UInt(btbEntrySz.W))),
      VecInit(Seq.fill(bankWidth)(update_target_data.asUInt)))
    val write_mask = Mux(doing_reset, Fill(bankWidth, 1.U(1.W)),
      UIntToOH(update_req.cfi_idx.bits, bankWidth)).asBools
    if (singlePortedBtb) {
      mem.readWrite(Mux(write_enable, write_addr, memory_read_addr), write_data,
        write_mask, write_enable || memory_read, write_enable)
        .asTypeOf(Vec(bankWidth, new L1BTBEntry))
    } else {
      when (write_enable) { mem.write(write_addr, write_data, write_mask) }
      mem.read(memory_read_addr, memory_read).asTypeOf(Vec(bankWidth, new L1BTBEntry))
    }
  })
  val s1_req_rmeta_raw = VecInit(meta.zipWithIndex.map { case (mem, way) =>
    val write_enable = doing_reset || (update_write && update_way_mask(way))
    val write_addr = Mux(doing_reset, reset_idx, update_set)
    val write_data = Mux(doing_reset, 0.U.asTypeOf(Vec(bankWidth, UInt(btbMetaSz.W))),
      VecInit(update_meta_data(way).map(_.asUInt)))
    val write_mask = Mux(doing_reset, Fill(bankWidth, 1.U(1.W)),
      UIntToOH(update_req.cfi_idx.bits, bankWidth)).asBools
    if (singlePortedBtb) {
      mem.readWrite(Mux(write_enable, write_addr, memory_read_addr), write_data,
        write_mask, write_enable || memory_read, write_enable)
        .asTypeOf(Vec(bankWidth, new L1BTBMeta))
    } else {
      when (write_enable) { mem.write(write_addr, write_data, write_mask) }
      mem.read(memory_read_addr, memory_read).asTypeOf(Vec(bankWidth, new L1BTBMeta))
    }
  })

  val update_bank = update_req.cfi_idx.bits
  val update_tag = update_req.pc >> (log2Ceil(nSets) + fetchBlockShift)
  val update_matches = VecInit(s1_req_rmeta_raw.map { row =>
    row(update_bank).valid && row(update_bank).tag === update_tag
  })
  val update_has_match = update_matches.asUInt.orR
  val update_empty = VecInit(s1_req_rmeta_raw.map(row => !row(update_bank).valid))
  val replacement_way = LFSR(16, update_state === s_read_response)(log2Ceil(nWays) - 1, 0)
  val update_alloc_way = Mux(update_empty.asUInt.orR, PriorityEncoder(update_empty), replacement_way)
  val update_selected_way = Mux(update_has_match, PriorityEncoder(update_matches), update_alloc_way)
  val update_offset = update_req.target.asSInt -
    (update_req.pc + (update_bank << 1)).asSInt
  val offset_fits = update_offset >= (-(BigInt(1) << (offsetSz - 1))).S &&
    update_offset <= ((BigInt(1) << (offsetSz - 1)) - 1).S
  val update_is_cfi = update_req.cfi_is_br || update_req.br_mask(update_bank) ||
    update_req.cfi_is_jal || update_req.cfi_is_jalr
  val update_has_target = update_req.cfi_taken && offset_fits
  val update_can_modify = update_req.is_commit_update && update_req.cfi_idx.valid &&
    update_is_cfi && (update_has_match || update_has_target)
  val merged_meta = WireInit(s1_req_rmeta_raw)
  for (way <- 0 until nWays) {
    val entry = merged_meta(way)(update_bank)
    when (update_matches(way)) {
      // Remove duplicates as part of the same transaction, and use exact tag
      // matching for false-hit repair. No neighbour bank is rewritten.
      entry.valid := false.B
      entry.is_cfi := false.B
    }
    when (update_can_modify && update_selected_way === way.U && !update_req.invalidate) {
      entry.tag := update_tag
      entry.is_cfi := true.B
      entry.is_br := update_req.cfi_is_br || update_req.br_mask(update_bank)
      entry.valid := Mux(update_req.cfi_taken, offset_fits, update_has_match)
      entry.is_rvc := Mux(update_req.rvc_known_mask(update_bank),
        update_req.rvc_mask(update_bank),
        Mux(update_has_match, s1_req_rmeta_raw(way)(update_bank).is_rvc, false.B))
      entry.rvc_known := update_req.rvc_known_mask(update_bank) ||
        (update_has_match && s1_req_rmeta_raw(way)(update_bank).rvc_known)
    }
  }
  val mutation_candidate_mask = Mux(update_req.invalidate, update_matches.asUInt,
    Mux(update_can_modify, update_matches.asUInt | UIntToOH(update_selected_way, nWays), 0.U))
  // Compare only the bank owned by this transaction. Target and metadata
  // have independent write enables: either may change while the other does not.
  val mutation_way_mask = VecInit((0 until nWays).map { way =>
    mutation_candidate_mask(way) &&
      (merged_meta(way)(update_bank).asUInt =/= s1_req_rmeta_raw(way)(update_bank).asUInt)
  }).asUInt
  val merged_target = Wire(new L1BTBEntry)
  merged_target.offset := update_offset
  val mutation_target_needed = update_can_modify && !update_req.invalidate && update_has_target &&
    (!update_has_match ||
      merged_target.asUInt =/= s1_req_rbtb_raw(update_selected_way)(update_bank).asUInt)
  val mutation_needs_write = mutation_way_mask.orR || mutation_target_needed
  val mutation_unchanged = mutation_candidate_mask.orR && !mutation_needs_write
  when (update_state === s_read_response) {
    update_meta_data := merged_meta
    update_way_mask := mutation_way_mask
    update_target_way := update_selected_way
    update_target_valid := mutation_target_needed
    update_target_data := merged_target
    update_state := Mux(mutation_needs_write, s_write, s_idle)
  }

  // Keep the complete SRAM response with the accepted request while S1 is
  // blocked. The raw output can become undefined after a disabled read or a
  // training write, so valid alone is insufficient.
  val s1_hold_valid = RegInit(false.B)
  val s1_hold_rbtb = RegInit(0.U.asTypeOf(Vec(nWays, Vec(bankWidth, new L1BTBEntry))))
  val s1_hold_rmeta = RegInit(0.U.asTypeOf(Vec(nWays, Vec(bankWidth, new L1BTBMeta))))
  when (io.flush) {
    s1_hold_valid := false.B
  }.elsewhen (s1_fire) {
    s1_hold_valid := false.B
  }.elsewhen (s1_valid && !s1_hold_valid) {
    s1_hold_rbtb := s1_req_rbtb_raw
    s1_hold_rmeta := s1_req_rmeta_raw
    s1_hold_valid := true.B
  }
  val s1_effective_rbtb = Mux(s1_hold_valid, s1_hold_rbtb, s1_req_rbtb_raw)
  val s1_effective_rmeta = Mux(s1_hold_valid, s1_hold_rmeta, s1_req_rmeta_raw)
  val s1_req_tag   = s1_idx >> log2Ceil(nSets)


  // A masked write can leave different tags in different banks of a way.
  // Match and select each bank separately; matching one bank never validates
  // its neighbours. A saved prediction hit is not a current training hit.
  val s1_tag_hits = VecInit((0 until bankWidth).map { bank =>
    VecInit((0 until nWays).map { way =>
      val entry = s1_effective_rmeta(way)(bank)
      // Instruction-length metadata is auxiliary state. It never validates
      // a BTB row by itself; otherwise an old RVC bit can open the final
      // parcel after the corresponding CFI entry has been replaced.
      s1_valid && !doing_reset && entry.valid &&
        entry.tag === s1_req_tag
    })
  })
  val s1_bank_hits = VecInit((0 until bankWidth).map { bank =>
    VecInit((0 until nWays).map { way =>
      s1_tag_hits(bank)(way) && s1_effective_rmeta(way)(bank).valid &&
        s1_effective_rmeta(way)(bank).is_cfi
    })
  })
  val s1_hits = VecInit(s1_bank_hits.map(_.asUInt.orR))
  val s1_hit_way_masks = VecInit((0 until nWays).map { way =>
    VecInit((0 until bankWidth).map(bank => s1_bank_hits(bank)(way))).asUInt.orR
  })
  val s1_hit = s1_hits.asUInt.orR
  val s1_hit_meta = VecInit((0 until bankWidth).map { bank =>
    VecInit(s1_effective_rmeta.map(_(bank)))(PriorityEncoder(s1_tag_hits(bank)))
  })
  val s1_hit_btb = VecInit((0 until bankWidth).map { bank =>
    VecInit(s1_effective_rbtb.map(_(bank)))(PriorityEncoder(s1_tag_hits(bank)))
  })
  val s1_tag_hit = VecInit(s1_tag_hits.map(_.asUInt.orR))

  val s2_valid = RegInit(false.B)
  val s2_hits = RegEnable(s1_hits, VecInit(Seq.fill(bankWidth)(false.B)), s1_fire)
  val s2_tag_hits = RegEnable(s1_tag_hit, VecInit(Seq.fill(bankWidth)(false.B)), s1_fire)
  when (io.flush) {
    s2_valid := false.B
  }.elsewhen (s1_fire) {
    s2_valid := s1_valid
  }.elsewhen (s2_fire) {
    s2_valid := false.B
  }
  val s2_hit_meta = RegEnable(s1_hit_meta, s1_fire)
  val s2_hit_btb  = RegEnable(s1_hit_btb, s1_fire)
  val s2_pc       = RegEnable(s1_pc, s1_fire)


  val reply_way = LFSR(16, s1_fire)(log2Ceil(nWays)-1, 0)
  // Prefer an invalid way on a miss. If the set is full, fall back to the
  // pseudo-random replacement choice. This makes the returned miss metadata
  // useful for cold fills instead of repeatedly evicting way zero.
  val way_valid = VecInit(s1_effective_rmeta.map(_.map(meta => s1_valid && meta.valid).reduce(_ || _)))
  val has_empty_way = !way_valid.asUInt.andR
  val empty_way = PriorityEncoder(VecInit(way_valid.map(v => !v)))
  val alloc_way = Mux(has_empty_way, empty_way, reply_way)

  val s1_meta = Wire(new Meta)
  s1_meta.way := Mux(s1_hit, PriorityEncoder(s1_hit_way_masks), alloc_way)

  val s2_meta = RegEnable(s1_meta, s1_fire)



  // 按照取指块为粒度进行划分
  // 命中时输出预测结果
  for (i <- 0 until bankWidth) {
      val metadata_hit = s2_valid && s2_tag_hits(i)
      val hit = metadata_hit && s2_hits(i) && s2_hit_meta(i).valid &&
        s2_hit_meta(i).is_cfi && !doing_reset
      io.bpu_resp(i) := 0.U.asTypeOf(new BranchPrediction)
      io.bpu_resp(i).stage := 2.U
      when (metadata_hit) {
        io.bpu_resp(i).is_rvc := s2_hit_meta(i).is_rvc
        io.bpu_resp(i).rvc_known := s2_hit_meta(i).rvc_known
      }
      when (hit) {
        io.bpu_resp(i).valid := true.B
        io.bpu_resp(i).is_br := s2_hit_meta(i).is_br
        io.bpu_resp(i).is_jal := !s2_hit_meta(i).is_br
        io.bpu_resp(i).is_rvc := s2_hit_meta(i).is_rvc
        io.bpu_resp(i).rvc_known := s2_hit_meta(i).rvc_known
        io.bpu_resp(i).taken := !s2_hit_meta(i).is_br
        io.bpu_resp(i).predicted_pc :=
          (s2_pc.asSInt + (i << 1).S + s2_hit_btb(i).offset).asUInt
      }
  }

  // meta 在后续用来训练分支预测器
  io.meta := Mux(
    s2_valid,
    s2_meta.asUInt.pad(ssParams.bpuMaxMetaLength),
    0.U(ssParams.bpuMaxMetaLength.W)
  )


  superscalar.perf.PerformanceAnalysis.observe("l1btb_update", Seq(
    "accepted" -> io.update.fire.asUInt,
    "completed" -> (update_write || (update_state === s_read_response && !mutation_needs_write)).asUInt,
    "queue_full_cycles" -> (!io.update.ready).asUInt,
    "queue_occupancy_sum" -> update_queue.io.count,
    "read_cycles" -> update_read_start.asUInt,
    "write_cycles" -> update_write.asUInt,
    "metadata_write_cycles" -> (update_write && update_way_mask.orR).asUInt,
    "target_write_cycles" -> (update_write && update_target_valid).asUInt,
    "unchanged_skips" -> (update_state === s_read_response && mutation_unchanged).asUInt,
    "current_hits" -> (update_state === s_read_response && update_has_match).asUInt,
    "allocations" -> (update_state === s_read_response && update_can_modify &&
      !update_has_match && !update_req.invalidate).asUInt,
    "duplicate_matches" -> (update_state === s_read_response && PopCount(update_matches) > 1.U).asUInt,
    "unknown_target_skips" -> (update_state === s_read_response && update_req.is_commit_update &&
      !update_has_match && !update_req.cfi_taken).asUInt
  ))

  // The update response has its own state and SRAM ownership; prediction
  // flushes intentionally do not cancel accepted committed mutations.
}


object L1BTB {
  def apply()(implicit p: Parameters): L1BTB = {
    new L1BTB(L1BTBParams())
  }
}
