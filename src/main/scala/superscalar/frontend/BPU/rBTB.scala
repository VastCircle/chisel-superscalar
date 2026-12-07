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
    val bpuReq = new Bundle {
      val s0_valid = Input(Bool())
      val s0_vpc = Input(UInt(ssParams.vaddrBitsExtended.W))
    }
    val update = Flipped(Valid(new BranchPredictionUpdate))
    val bpuResp = Vec(ssParams.bankWidth, new BranchPrediction)

    val meta  = Output(UInt((ssParams.bankWidth * 2).W)) 
    val doing_reset = Output(Bool())
    val invalidationBusy = Output(Bool())

    val stageFire = Input(Vec(3, Bool()))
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
    val isRVC = Bool()
    val rvcKnown = Bool()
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


  val s0_idx = io.bpuReq.s0_vpc >> (log2Ceil(ssParams.fetchWidth) + 1) // 其实就是移动了 fetchBytes , 按照取指块为粒度
  val s0_valid = io.bpuReq.s0_valid && !doing_reset // 握手成功

  // The L1 BTB payload is a 1R1W candidate in SRAM mode.  A committed
  // training write owns the port for that cycle; the corresponding
  // prediction response is invalidated rather than reading an undefined
  // value from a single-port macro.
  private val singlePortedBtb = ssParams.storageType.isSram
  val s1_update = RegNext(io.update, 0.U.asTypeOf(io.update))
  val s1_update_meta = s1_update.bits.meta.asTypeOf(new Meta)
  val btbUpdateValid = s1_update.valid && s1_update.bits.is_commit_update
  val btbUpdateWay = s1_update_meta.way
  val invalidationQueue = Module(new Queue(new Bundle {
    val pc = UInt(ssParams.vaddrBitsExtended.W)
    val bank = UInt(log2Ceil(bankWidth).W)
  }, entries = ssParams.ftqSize, pipe = true, flow = false))
  invalidationQueue.io.enq.valid := s1_update.valid && s1_update.bits.invalidate
  invalidationQueue.io.enq.bits.pc := s1_update.bits.pc
  invalidationQueue.io.enq.bits.bank := s1_update.bits.cfi_idx.bits
  assert(!invalidationQueue.io.enq.valid || invalidationQueue.io.enq.ready,
    "L1BTB false-hit invalidation queue overflowed")

  val invalidationIdle :: invalidationReadResponse :: invalidationWrite :: Nil = Enum(3)
  val invalidationState = RegInit(invalidationIdle)
  val invalidationRetryValid = RegInit(false.B)
  val invalidationRetryPc = Reg(UInt(ssParams.vaddrBitsExtended.W))
  val invalidationRetryBank = Reg(UInt(log2Ceil(bankWidth).W))
  val invalidationPc = Reg(UInt(ssParams.vaddrBitsExtended.W))
  val invalidationBank = Reg(UInt(log2Ceil(bankWidth).W))
  val invalidationSet = Reg(UInt(log2Ceil(nSets).W))
  val invalidationWayMask = RegInit(0.U(nWays.W))
  val invalidationWriteData = Reg(Vec(nWays, Vec(bankWidth, new L1BTBMeta)))
  val invalidationPipeEmpty = WireDefault(false.B)

  val invalidationRequestAvailable = invalidationRetryValid || invalidationQueue.io.deq.valid
  val invalidationReadStart = invalidationState === invalidationIdle &&
    invalidationRequestAvailable && !doing_reset && !btbUpdateValid && invalidationPipeEmpty
  invalidationQueue.io.deq.ready := invalidationReadStart && !invalidationRetryValid
  io.invalidationBusy := io.update.valid && io.update.bits.invalidate ||
    invalidationQueue.io.deq.valid || invalidationRetryValid ||
    invalidationState =/= invalidationIdle || invalidationReadStart

  when (invalidationReadStart) {
    assert(!io.stageFire(0), "L1BTB invalidation read overlapped a new prediction request")
    val requestPc = Mux(invalidationRetryValid, invalidationRetryPc, invalidationQueue.io.deq.bits.pc)
    val requestBank = Mux(invalidationRetryValid, invalidationRetryBank, invalidationQueue.io.deq.bits.bank)
    invalidationPc := requestPc
    invalidationBank := requestBank
    invalidationSet := (requestPc >> fetchBlockShift)(log2Ceil(nSets) - 1, 0)
    invalidationRetryValid := false.B
    invalidationState := invalidationReadResponse
  }
  val btbUpdateAddr = WireDefault(0.U(s0_idx.getWidth.W))
  val btbUpdateData = WireDefault(0.U.asTypeOf(Vec(bankWidth, UInt(btbEntrySz.W))))
  val btbUpdateMask = WireDefault(0.U(bankWidth.W))
  val metaUpdateAddr = WireDefault(0.U(s0_idx.getWidth.W))
  val metaUpdateData = WireDefault(0.U.asTypeOf(Vec(bankWidth, UInt(btbMetaSz.W))))
  val metaUpdateMask = WireDefault(0.U(bankWidth.W))

  val s0_fire = io.stageFire(0)
  val s1_fire = io.stageFire(1)
  val s2_fire = io.stageFire(2)


  val s1_idx = RegEnable(s0_idx, 0.U(s0_idx.getWidth.W), s0_fire)
  val invalidationRequestPc = Mux(invalidationRetryValid,
    invalidationRetryPc, invalidationQueue.io.deq.bits.pc)
  val invalidationReadAddr = invalidationRequestPc >> fetchBlockShift
  val s0_block_pc = io.bpuReq.s0_vpc &
    (~((ssParams.fetchBytes - 1).U(ssParams.vaddrBitsExtended.W)))
  val s1_pc = RegEnable(s0_block_pc, 0.U(ssParams.vaddrBitsExtended.W), s0_fire)
  val s1_valid = RegInit(false.B)
  when (io.flush) {
    s1_valid := false.B
  }.elsewhen (s0_fire) {
    s1_valid := (if (singlePortedBtb) s0_valid && !btbUpdateValid else s0_valid)
  }.elsewhen (s1_fire) {
    s1_valid := false.B
  }


  // 读取的 btb 和 meta, 在第二个周期获取成功
  val s1_req_rbtb_raw  = VecInit(btb.zipWithIndex.map { case (w, index) =>
    if (singlePortedBtb) {
      val writeThisWay = doing_reset || (btbUpdateValid && btbUpdateWay === index.U)
      val rwAddr = Mux(writeThisWay, Mux(doing_reset, reset_idx, btbUpdateAddr), s0_idx)
      val rwData = Mux(doing_reset,
        0.U.asTypeOf(Vec(bankWidth, UInt(btbEntrySz.W))),
        btbUpdateData)
      val rwMask = Mux(doing_reset, Fill(bankWidth, 1.U(1.W)), btbUpdateMask).asBools
      w.readWrite(
        rwAddr,
        rwData,
        rwMask,
        writeThisWay || (s0_fire && !doing_reset && !btbUpdateValid),
        writeThisWay
      ).asTypeOf(Vec(bankWidth, new L1BTBEntry))
    } else {
      w.read(s0_idx, s0_fire).asTypeOf(Vec(bankWidth, new L1BTBEntry))
    }
  })
  val s1_req_rmeta_raw = VecInit(meta.zipWithIndex.map { case (w, index) =>
    if (singlePortedBtb) {
      val trainingWriteThisWay = btbUpdateValid && btbUpdateWay === index.U
      val invalidationWriteThisWay = invalidationState === invalidationWrite &&
        invalidationWayMask(index) && !btbUpdateValid
      val writeThisWay = doing_reset || trainingWriteThisWay || invalidationWriteThisWay
      val rwAddr = Mux(doing_reset, reset_idx,
        Mux(invalidationReadStart, invalidationReadAddr,
          Mux(invalidationWriteThisWay, invalidationSet,
            Mux(trainingWriteThisWay, metaUpdateAddr, s0_idx))))
      val invalidationData = VecInit(invalidationWriteData(index).map(_.asUInt))
      val rwData = Mux(doing_reset,
        0.U.asTypeOf(Vec(bankWidth, UInt(btbMetaSz.W))),
        Mux(invalidationWriteThisWay, invalidationData, metaUpdateData))
      val invalidationMask = UIntToOH(invalidationBank, bankWidth)
      val rwMask = Mux(doing_reset, Fill(bankWidth, 1.U(1.W)),
        Mux(invalidationWriteThisWay, invalidationMask, metaUpdateMask)).asBools
      w.readWrite(
        rwAddr,
        rwData,
        rwMask,
        writeThisWay || invalidationReadStart ||
          (s0_fire && !doing_reset && !btbUpdateValid && !io.invalidationBusy),
        writeThisWay && (!invalidationWriteThisWay || !btbUpdateValid)
      ).asTypeOf(Vec(bankWidth, new L1BTBMeta))
    } else {
      w.read(Mux(invalidationReadStart, invalidationReadAddr, s0_idx),
        s0_fire || invalidationReadStart).asTypeOf(Vec(bankWidth, new L1BTBMeta))
    }
  })

  val invalidationTag = invalidationPc >> (log2Ceil(nSets) + fetchBlockShift)
  val invalidationMatches = VecInit((0 until nWays).map { way =>
    val entry = s1_req_rmeta_raw(way)(invalidationBank)
    entry.valid && entry.is_cfi && entry.tag === invalidationTag
  })
  val invalidationUpdatedData = Wire(Vec(nWays, Vec(bankWidth, new L1BTBMeta)))
  invalidationUpdatedData := s1_req_rmeta_raw
  for (way <- 0 until nWays; bank <- 0 until bankWidth) {
    when (invalidationState === invalidationReadResponse &&
      invalidationMatches(way) && invalidationBank === bank.U) {
      invalidationUpdatedData(way)(bank).valid := false.B
      invalidationUpdatedData(way)(bank).is_cfi := false.B
      invalidationUpdatedData(way)(bank).is_br := false.B
    }
  }
  when (invalidationState === invalidationReadResponse) {
    when (btbUpdateValid) {
      invalidationRetryValid := true.B
      invalidationRetryPc := invalidationPc
      invalidationRetryBank := invalidationBank
      invalidationState := invalidationIdle
    }.elsewhen (invalidationMatches.asUInt.orR) {
      invalidationWayMask := invalidationMatches.asUInt
      invalidationWriteData := invalidationUpdatedData
      invalidationState := invalidationWrite
    }.otherwise {
      invalidationWayMask := 0.U
      invalidationState := invalidationIdle
    }
  }.elsewhen (invalidationState === invalidationWrite) {
    when (btbUpdateValid) {
      // A committed write may have replaced the row after the tag read.
      // Retry from SRAM after that write so the comparison uses current state.
      invalidationRetryValid := true.B
      invalidationRetryPc := invalidationPc
      invalidationRetryBank := invalidationBank
    }
    invalidationWayMask := 0.U
    invalidationState := invalidationIdle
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
  invalidationPipeEmpty := !s1_valid && !s1_hold_valid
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
  val wayValid = VecInit(s1_effective_rmeta.map(_.map(meta => s1_valid && meta.valid).reduce(_ || _)))
  val hasEmptyWay = !wayValid.asUInt.andR
  val emptyWay = PriorityEncoder(VecInit(wayValid.map(v => !v)))
  val allocWay = Mux(hasEmptyWay, emptyWay, reply_way)

  val s1_meta = Wire(new Meta)
  s1_meta.way := Mux(s1_hit, PriorityEncoder(s1_hit_way_masks), allocWay)

  val s2_meta = RegEnable(s1_meta, s1_fire)

  

  // 按照取指块为粒度进行划分
  // 命中时输出预测结果
  for (i <- 0 until bankWidth) {
      val metadataHit = s2_valid && s2_tag_hits(i)
      val hit = metadataHit && s2_hits(i) && s2_hit_meta(i).valid &&
        s2_hit_meta(i).is_cfi && !doing_reset
      io.bpuResp(i) := 0.U.asTypeOf(new BranchPrediction)
      io.bpuResp(i).stage := 2.U
      when (metadataHit) {
        io.bpuResp(i).isRVC := s2_hit_meta(i).isRVC
        io.bpuResp(i).rvcKnown := s2_hit_meta(i).rvcKnown
      }
      when (hit) {
        io.bpuResp(i).valid := true.B
        io.bpuResp(i).is_br := s2_hit_meta(i).is_br
        io.bpuResp(i).is_jal := !s2_hit_meta(i).is_br
        io.bpuResp(i).isRVC := s2_hit_meta(i).isRVC
        io.bpuResp(i).rvcKnown := s2_hit_meta(i).rvcKnown
        io.bpuResp(i).taken := !s2_hit_meta(i).is_br
        io.bpuResp(i).predicted_pc :=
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
  val offsetFits = new_offset_value >= min_offset_value && new_offset_value <= max_offset_value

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
      s1_update_wbtb_meta(w).isRVC := s1_update.bits.rvcMask(w)
      s1_update_wbtb_meta(w).rvcKnown := s1_update.bits.rvcKnownMask(w)
      // This BTB has no extended-target table. Do not publish a wrapped target
      // when a newly taken CFI exceeds the stored signed offset range.
      val selectedTaken = s1_update.bits.cfi_idx.valid &&
        s1_update.bits.cfi_idx.bits === w.U && s1_update.bits.cfi_taken
      s1_update_wbtb_meta(w).valid := s1_update_wbtb_meta(w).is_cfi &&
        (!selectedTaken || offsetFits)

  }

  val s1_update_idx = s1_update.bits.pc >> (log2Ceil(ssParams.fetchWidth) + 1)

  btbUpdateAddr := s1_update_idx
  btbUpdateData := VecInit(Seq.fill(bankWidth) { s1_update_wbtb_data.asUInt })
  metaUpdateAddr := s1_update_idx
  metaUpdateData := VecInit(s1_update_wbtb_meta.map(_.asUInt))

  // 写掩码:
  //  - btb：只更新实际发生跳转的那个 bank
  //  - meta：更新所有分支指令的预测器状态，无论是否 taken
  val s1_update_wbtb_mask = (UIntToOH(s1_update.bits.cfi_idx.bits) &
    Fill(bankWidth, s1_update.bits.cfi_idx.valid && s1_update.valid && s1_update.bits.cfi_taken && s1_update.bits.is_commit_update))
  btbUpdateMask := s1_update_wbtb_mask

  // 写meta的情况
  val s1_update_cfi_mask = s1_update.bits.br_mask |
    (UIntToOH(s1_update.bits.cfi_idx.bits) &
      Fill(bankWidth, s1_update.bits.cfi_idx.valid &&
        (s1_update.bits.cfi_is_jal || s1_update.bits.cfi_is_jalr)))

  // FTQ trains one committed CFI at a time. Every bank stores and checks its
  // own tag, so replacement changes only the banks explicitly written here.
  // In particular, two updates carrying the same old miss metadata must not
  // erase each other, and an old hit must not validate another bank's tag.
  val s1_update_wmeta_mask = (s1_update_cfi_mask | s1_update.bits.rvcKnownMask) &
    Fill(bankWidth, btbUpdateValid)
  metaUpdateMask := s1_update_wmeta_mask

  val s1_update_way_mask = UIntToOH(s1_update_meta.way) 
  // 处理复位的情况
  if (!singlePortedBtb) {
    btb.zipWithIndex.foreach{case (w, index) =>
      // Do not let the unspecified payload of an invalid update select a way.
      // This keeps SRAM write enables deterministic under VCS random init.
      when (doing_reset || (btbUpdateValid && index.U === s1_update_way)) {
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
      val invalidationWriteThisWay = invalidationState === invalidationWrite &&
        invalidationWayMask(index) && !btbUpdateValid
      val trainingWriteThisWay = btbUpdateValid && index.U === s1_update_way
      when (doing_reset || trainingWriteThisWay || invalidationWriteThisWay) {
        w.write(
          Mux(doing_reset,
            reset_idx,
            Mux(invalidationWriteThisWay, invalidationSet, s1_update_idx)),
          Mux(doing_reset,
            VecInit(Seq.fill(bankWidth) { 0.U(btbMetaSz.W) }),
            Mux(invalidationWriteThisWay,
              VecInit(invalidationWriteData(index).map(_.asUInt)),
              VecInit(s1_update_wbtb_meta.map(_.asUInt)))),
          Mux(doing_reset,
            (~(0.U(bankWidth.W))),
            Mux(invalidationWriteThisWay, UIntToOH(invalidationBank, bankWidth),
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
