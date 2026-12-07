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
    val update = Flipped(Valid(new BranchPredictionUpdate))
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



  // 更新的方式就是饱和计数器，如果taken为true，
  // 则加1，如果taken为false，则减1，如果加1或减1后超过3，则饱和为3，如果减1后小于0，则饱和为0
  def ctrUpdate(v: UInt, taken: Bool): UInt = {
    val old_ctr_sat_taken  = v === 3.U
    val old_ctr_sat_ntaken = v === 0.U
    Mux(old_ctr_sat_taken  &&  taken, 3.U,
      Mux(old_ctr_sat_ntaken && !taken, 0.U,
      Mux(taken, v + 1.U, v - 1.U)))
  }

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

  // The L1 BTB payload is a 1R1W candidate in SRAM mode.  A committed
  // training write owns the port for that cycle; the corresponding
  // prediction response is invalidated rather than reading an undefined
  // value from a single-port macro.
  private val singlePortedBtb = ssParams.storageType.isSram
  val s1_update = RegNext(io.update, 0.U.asTypeOf(io.update))
  val s1_update_meta = s1_update.bits.meta.asTypeOf(new Meta)
  val btb_update_valid = s1_update.valid && s1_update.bits.is_commit_update
  val btb_update_way = s1_update_meta.way
  val invalidation_queue = Module(new Queue(new Bundle {
    val pc = UInt(ssParams.vaddrBitsExtended.W)
    val bank = UInt(log2Ceil(bankWidth).W)
  }, entries = ssParams.ftqSize, pipe = true, flow = false))
  invalidation_queue.io.enq.valid := s1_update.valid && s1_update.bits.invalidate
  invalidation_queue.io.enq.bits.pc := s1_update.bits.pc
  invalidation_queue.io.enq.bits.bank := s1_update.bits.cfi_idx.bits
  assert(!invalidation_queue.io.enq.valid || invalidation_queue.io.enq.ready,
    "L1BTB false-hit invalidation queue overflowed")

  val invalidation_idle :: invalidation_read_response :: invalidation_write :: Nil = Enum(3)
  val invalidation_state = RegInit(invalidation_idle)
  val invalidation_retry_valid = RegInit(false.B)
  val invalidation_retry_pc = Reg(UInt(ssParams.vaddrBitsExtended.W))
  val invalidation_retry_bank = Reg(UInt(log2Ceil(bankWidth).W))
  val invalidation_pc = Reg(UInt(ssParams.vaddrBitsExtended.W))
  val invalidation_bank = Reg(UInt(log2Ceil(bankWidth).W))
  val invalidation_set = Reg(UInt(log2Ceil(nSets).W))
  val invalidation_way_mask = RegInit(0.U(nWays.W))
  val invalidation_write_data = Reg(Vec(nWays, Vec(bankWidth, new L1BTBMeta)))
  val invalidation_pipe_empty = WireDefault(false.B)

  val invalidation_request_available = invalidation_retry_valid || invalidation_queue.io.deq.valid
  val invalidation_read_start = invalidation_state === invalidation_idle &&
    invalidation_request_available && !doing_reset && !btb_update_valid && invalidation_pipe_empty
  invalidation_queue.io.deq.ready := invalidation_read_start && !invalidation_retry_valid
  io.invalidation_busy := io.update.valid && io.update.bits.invalidate ||
    invalidation_queue.io.deq.valid || invalidation_retry_valid ||
    invalidation_state =/= invalidation_idle || invalidation_read_start

  when (invalidation_read_start) {
    assert(!io.stage_fire(0), "L1BTB invalidation read overlapped a new prediction request")
    val request_pc = Mux(invalidation_retry_valid, invalidation_retry_pc, invalidation_queue.io.deq.bits.pc)
    val request_bank = Mux(invalidation_retry_valid, invalidation_retry_bank, invalidation_queue.io.deq.bits.bank)
    invalidation_pc := request_pc
    invalidation_bank := request_bank
    invalidation_set := (request_pc >> fetchBlockShift)(log2Ceil(nSets) - 1, 0)
    invalidation_retry_valid := false.B
    invalidation_state := invalidation_read_response
  }
  val btb_update_addr = WireDefault(0.U(s0_idx.getWidth.W))
  val btb_update_data = WireDefault(0.U.asTypeOf(Vec(bankWidth, UInt(btbEntrySz.W))))
  val btb_update_mask = WireDefault(0.U(bankWidth.W))
  val meta_update_addr = WireDefault(0.U(s0_idx.getWidth.W))
  val meta_update_data = WireDefault(0.U.asTypeOf(Vec(bankWidth, UInt(btbMetaSz.W))))
  val meta_update_mask = WireDefault(0.U(bankWidth.W))

  val s0_fire = io.stage_fire(0)
  val s1_fire = io.stage_fire(1)
  val s2_fire = io.stage_fire(2)


  val s1_idx = RegEnable(s0_idx, 0.U(s0_idx.getWidth.W), s0_fire)
  val invalidation_request_pc = Mux(invalidation_retry_valid,
    invalidation_retry_pc, invalidation_queue.io.deq.bits.pc)
  val invalidation_read_addr = invalidation_request_pc >> fetchBlockShift
  val s0_block_pc = io.bpu_req.s0_vpc &
    (~((ssParams.fetchBytes - 1).U(ssParams.vaddrBitsExtended.W)))
  val s1_pc = RegEnable(s0_block_pc, 0.U(ssParams.vaddrBitsExtended.W), s0_fire)
  val s1_valid = RegInit(false.B)
  when (io.flush) {
    s1_valid := false.B
  }.elsewhen (s0_fire) {
    s1_valid := (if (singlePortedBtb) s0_valid && !btb_update_valid else s0_valid)
  }.elsewhen (s1_fire) {
    s1_valid := false.B
  }


  // 读取的 btb 和 meta, 在第二个周期获取成功
  val s1_req_rbtb_raw  = VecInit(btb.zipWithIndex.map { case (w, index) =>
    if (singlePortedBtb) {
      val write_this_way = doing_reset || (btb_update_valid && btb_update_way === index.U)
      val rw_addr = Mux(write_this_way, Mux(doing_reset, reset_idx, btb_update_addr), s0_idx)
      val rw_data = Mux(doing_reset,
        0.U.asTypeOf(Vec(bankWidth, UInt(btbEntrySz.W))),
        btb_update_data)
      val rw_mask = Mux(doing_reset, Fill(bankWidth, 1.U(1.W)), btb_update_mask).asBools
      w.readWrite(
        rw_addr,
        rw_data,
        rw_mask,
        write_this_way || (s0_fire && !doing_reset && !btb_update_valid),
        write_this_way
      ).asTypeOf(Vec(bankWidth, new L1BTBEntry))
    } else {
      w.read(s0_idx, s0_fire).asTypeOf(Vec(bankWidth, new L1BTBEntry))
    }
  })
  val s1_req_rmeta_raw = VecInit(meta.zipWithIndex.map { case (w, index) =>
    if (singlePortedBtb) {
      val training_write_this_way = btb_update_valid && btb_update_way === index.U
      val invalidation_write_this_way = invalidation_state === invalidation_write &&
        invalidation_way_mask(index) && !btb_update_valid
      val write_this_way = doing_reset || training_write_this_way || invalidation_write_this_way
      val rw_addr = Mux(doing_reset, reset_idx,
        Mux(invalidation_read_start, invalidation_read_addr,
          Mux(invalidation_write_this_way, invalidation_set,
            Mux(training_write_this_way, meta_update_addr, s0_idx))))
      val invalidation_data = VecInit(invalidation_write_data(index).map(_.asUInt))
      val rw_data = Mux(doing_reset,
        0.U.asTypeOf(Vec(bankWidth, UInt(btbMetaSz.W))),
        Mux(invalidation_write_this_way, invalidation_data, meta_update_data))
      val invalidation_mask = UIntToOH(invalidation_bank, bankWidth)
      val rw_mask = Mux(doing_reset, Fill(bankWidth, 1.U(1.W)),
        Mux(invalidation_write_this_way, invalidation_mask, meta_update_mask)).asBools
      w.readWrite(
        rw_addr,
        rw_data,
        rw_mask,
        write_this_way || invalidation_read_start ||
          (s0_fire && !doing_reset && !btb_update_valid && !io.invalidation_busy),
        write_this_way && (!invalidation_write_this_way || !btb_update_valid)
      ).asTypeOf(Vec(bankWidth, new L1BTBMeta))
    } else {
      w.read(Mux(invalidation_read_start, invalidation_read_addr, s0_idx),
        s0_fire || invalidation_read_start).asTypeOf(Vec(bankWidth, new L1BTBMeta))
    }
  })

  val invalidation_tag = invalidation_pc >> (log2Ceil(nSets) + fetchBlockShift)
  val invalidation_matches = VecInit((0 until nWays).map { way =>
    val entry = s1_req_rmeta_raw(way)(invalidation_bank)
    entry.valid && entry.is_cfi && entry.tag === invalidation_tag
  })
  val invalidation_updated_data = Wire(Vec(nWays, Vec(bankWidth, new L1BTBMeta)))
  invalidation_updated_data := s1_req_rmeta_raw
  for (way <- 0 until nWays; bank <- 0 until bankWidth) {
    when (invalidation_state === invalidation_read_response &&
      invalidation_matches(way) && invalidation_bank === bank.U) {
      invalidation_updated_data(way)(bank).valid := false.B
      invalidation_updated_data(way)(bank).is_cfi := false.B
      invalidation_updated_data(way)(bank).is_br := false.B
    }
  }
  when (invalidation_state === invalidation_read_response) {
    when (btb_update_valid) {
      invalidation_retry_valid := true.B
      invalidation_retry_pc := invalidation_pc
      invalidation_retry_bank := invalidation_bank
      invalidation_state := invalidation_idle
    }.elsewhen (invalidation_matches.asUInt.orR) {
      invalidation_way_mask := invalidation_matches.asUInt
      invalidation_write_data := invalidation_updated_data
      invalidation_state := invalidation_write
    }.otherwise {
      invalidation_way_mask := 0.U
      invalidation_state := invalidation_idle
    }
  }.elsewhen (invalidation_state === invalidation_write) {
    when (btb_update_valid) {
      // A committed write may have replaced the row after the tag read.
      // Retry from SRAM after that write so the comparison uses current state.
      invalidation_retry_valid := true.B
      invalidation_retry_pc := invalidation_pc
      invalidation_retry_bank := invalidation_bank
    }
    invalidation_way_mask := 0.U
    invalidation_state := invalidation_idle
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
  invalidation_pipe_empty := !s1_valid && !s1_hold_valid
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


  val max_offset_value = ((BigInt(1) << (offsetSz - 1)) - 1).S
  val min_offset_value = (-(BigInt(1) << (offsetSz - 1))).S
  val new_offset_value = (s1_update.bits.target.asSInt -
    (s1_update.bits.pc + (s1_update.bits.cfi_idx.bits << 1)).asSInt)
  val offset_fits = new_offset_value >= min_offset_value && new_offset_value <= max_offset_value

  // 更新的 wbtb 信号
  val s1_update_wbtb_data     = Wire(new L1BTBEntry)
  s1_update_wbtb_data.offset := new_offset_value

  val s1_update_wbtb_meta     = Wire(Vec(bankWidth, new L1BTBMeta))


  val s1_update_way = s1_update_meta.way

  // 更新meta 数据 ，在update的时候进行更新
  // 更新 tag , br 和 ctr
  for (w <- 0 until bankWidth) {

      // 所有的tag都是一样的
      s1_update_wbtb_meta(w).tag := s1_update.bits.pc >> (log2Ceil(nSets) + log2Ceil(ssParams.fetchWidth) + 1)
      s1_update_wbtb_meta(w).is_cfi := s1_update.bits.br_mask(w) ||
        (s1_update.bits.cfi_idx.valid &&
          (s1_update.bits.cfi_is_jal || s1_update.bits.cfi_is_jalr) &&
          s1_update.bits.cfi_idx.bits === w.U)
      s1_update_wbtb_meta(w).is_br := s1_update.bits.br_mask(w)
      s1_update_wbtb_meta(w).is_rvc := s1_update.bits.rvc_mask(w)
      s1_update_wbtb_meta(w).rvc_known := s1_update.bits.rvc_known_mask(w)
      // This BTB has no extended-target table. Do not publish a wrapped target
      // when a newly taken CFI exceeds the stored signed offset range.
      val selected_taken = s1_update.bits.cfi_idx.valid &&
        s1_update.bits.cfi_idx.bits === w.U && s1_update.bits.cfi_taken
      s1_update_wbtb_meta(w).valid := s1_update_wbtb_meta(w).is_cfi &&
        (!selected_taken || offset_fits)

  }

  val s1_update_idx = s1_update.bits.pc >> (log2Ceil(ssParams.fetchWidth) + 1)

  btb_update_addr := s1_update_idx
  btb_update_data := VecInit(Seq.fill(bankWidth) { s1_update_wbtb_data.asUInt })
  meta_update_addr := s1_update_idx
  meta_update_data := VecInit(s1_update_wbtb_meta.map(_.asUInt))

  // 写掩码:
  //  - btb：只更新实际发生跳转的那个 bank
  //  - meta：更新所有分支指令的预测器状态，无论是否 taken
  val s1_update_wbtb_mask = (UIntToOH(s1_update.bits.cfi_idx.bits) &
    Fill(bankWidth, s1_update.bits.cfi_idx.valid && s1_update.valid && s1_update.bits.cfi_taken && s1_update.bits.is_commit_update))
  btb_update_mask := s1_update_wbtb_mask

  // 写meta的情况
  val s1_update_cfi_mask = s1_update.bits.br_mask |
    (UIntToOH(s1_update.bits.cfi_idx.bits) &
      Fill(bankWidth, s1_update.bits.cfi_idx.valid &&
        (s1_update.bits.cfi_is_jal || s1_update.bits.cfi_is_jalr)))

  // FTQ trains one committed CFI at a time. Every bank stores and checks its
  // own tag, so replacement changes only the banks explicitly written here.
  // In particular, two updates carrying the same old miss metadata must not
  // erase each other, and an old hit must not validate another bank's tag.
  val s1_update_wmeta_mask = (s1_update_cfi_mask | s1_update.bits.rvc_known_mask) &
    Fill(bankWidth, btb_update_valid)
  meta_update_mask := s1_update_wmeta_mask

  val s1_update_way_mask = UIntToOH(s1_update_meta.way)
  // 处理复位的情况
  if (!singlePortedBtb) {
    btb.zipWithIndex.foreach{case (w, index) =>
      // Do not let the unspecified payload of an invalid update select a way.
      // This keeps SRAM write enables deterministic under VCS random init.
      when (doing_reset || (btb_update_valid && index.U === s1_update_way)) {
        w.write(
        Mux(doing_reset,
          reset_idx,
          s1_update_idx),
        Mux(doing_reset,
          VecInit(Seq.fill(bankWidth) { 0.U(btbEntrySz.W) }),
          VecInit(Seq.fill(bankWidth) { s1_update_wbtb_data.asUInt })),
        Mux(doing_reset,
          (~(0.U(bankWidth.W))),
          s1_update_wbtb_mask).asBools
      )}}
  }


  if (!singlePortedBtb) {
    meta.zipWithIndex.foreach{case (w, index) =>
      val invalidation_write_this_way = invalidation_state === invalidation_write &&
        invalidation_way_mask(index) && !btb_update_valid
      val training_write_this_way = btb_update_valid && index.U === s1_update_way
      when (doing_reset || training_write_this_way || invalidation_write_this_way) {
        w.write(
          Mux(doing_reset,
            reset_idx,
            Mux(invalidation_write_this_way, invalidation_set, s1_update_idx)),
          Mux(doing_reset,
            VecInit(Seq.fill(bankWidth) { 0.U(btbMetaSz.W) }),
            Mux(invalidation_write_this_way,
              VecInit(invalidation_write_data(index).map(_.asUInt)),
              VecInit(s1_update_wbtb_meta.map(_.asUInt)))),
          Mux(doing_reset,
            (~(0.U(bankWidth.W))),
            Mux(invalidation_write_this_way, UIntToOH(invalidation_bank, bankWidth),
              s1_update_wmeta_mask)).asBools
        )
      }
    }
  }


}


object L1BTB {
  def apply()(implicit p: Parameters): L1BTB = {
    new L1BTB(L1BTBParams())
  }
}
