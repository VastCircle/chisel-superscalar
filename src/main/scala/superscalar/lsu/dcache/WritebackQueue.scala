package superscalar.lsu.dcache

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.lsu._

class WritebackEntry(params: NonBlockingDCacheParams)(implicit p: Parameters) extends SSModule {
  val io = IO(new Bundle {
    val req = Flipped(Decoupled(new Bundle {
      val paddr = UInt(pAddrBits.W)
      val data = Vec(params.wordsPerBlock, UInt(params.wordBits.W))
      val cmd = UInt(2.W)
      val has_data = Bool()
      val param = UInt(3.W)
      val size = UInt(3.W)
      val c_source = UInt(ssParams.idBits.W)
      val needs_release_ack = Bool()
    }))

    val fixed_source = Input(UInt(ssParams.idBits.W))

    val mem_release = Decoupled(new Bundle {
      val paddr = UInt(pAddrBits.W)
      val data = UInt(params.wordBits.W)
      val source = UInt(ssParams.idBits.W)
      val param = UInt(3.W)
      val size = UInt(3.W)
      val has_data = Bool()
      val last = Bool()
      val first = Bool()
      val is_release = Bool()
    })

    val mem_grant = Flipped(Decoupled(new Bundle {
      val dummy = Bool()
    }))

    val block_addr = Output(Valid(UInt(pAddrBits.W)))
    val source_assigned = Output(Valid(UInt(ssParams.idBits.W)))
    val wait_releaseack = Output(Bool())
    val flush = Input(Bool())
  })

  import params._

  val s_invalid :: s_release_req :: s_release_resp :: Nil = Enum(3)
  val state = RegInit(s_invalid)

  val valid = RegInit(false.B)
  val paddr = Reg(UInt(pAddrBits.W))
  val data = Reg(Vec(wordsPerBlock, UInt(wordBits.W)))
  val cmd = Reg(UInt(2.W))
  val has_data = RegInit(false.B)
  val param = Reg(UInt(3.W))
  val size = Reg(UInt(3.W))
  val c_source = Reg(UInt(ssParams.idBits.W))
  val needs_release_ack = RegInit(false.B)
  val remain = RegInit(VecInit(Seq.fill(wordsPerBlock)(true.B)))

  io.block_addr.valid := valid
  io.block_addr.bits := paddr
  io.source_assigned.valid := valid && needs_release_ack
  io.source_assigned.bits := io.fixed_source
  io.wait_releaseack := valid && needs_release_ack && (state === s_release_resp)

  io.req.ready := (state === s_invalid) && !valid
  when (io.req.fire) {
    valid := true.B
    paddr := io.req.bits.paddr
    data := io.req.bits.data
    cmd := io.req.bits.cmd
    has_data := io.req.bits.has_data
    param := io.req.bits.param
    size := io.req.bits.size
    c_source := io.req.bits.c_source
    needs_release_ack := io.req.bits.needs_release_ack
    remain := VecInit(Seq.fill(wordsPerBlock)(io.req.bits.has_data))
    state := s_release_req
  }

  val beat_oh = Mux(has_data, PriorityEncoderOH(remain.asUInt), 1.U(wordsPerBlock.W))
  val beat_idx = Mux(has_data, PriorityEncoder(remain), 0.U)
  val beat_data = Mux(has_data, data(beat_idx), 0.U)
  val tl_source = Mux(needs_release_ack, io.fixed_source, c_source)

  io.mem_release.valid := valid && (state === s_release_req)
  io.mem_release.bits.paddr := paddr
  io.mem_release.bits.data := beat_data
  io.mem_release.bits.source := tl_source
  io.mem_release.bits.param := param
  io.mem_release.bits.size := size
  io.mem_release.bits.has_data := has_data
  io.mem_release.bits.first := !has_data || beat_oh(0)
  io.mem_release.bits.last := !has_data || (PopCount(remain) === 1.U)
  io.mem_release.bits.is_release := needs_release_ack && (cmd === 0.U)

  when (state === s_release_req && io.mem_release.fire) {
    when (has_data) {
      remain := VecInit(remain.zip(beat_oh.asBools).map { case (r, oh) => r && !oh })
    }
    when (io.mem_release.bits.last) {
      when (needs_release_ack) {
        state := s_release_resp
      } .otherwise {
        valid := false.B
        has_data := false.B
        needs_release_ack := false.B
        state := s_invalid
        remain := VecInit(Seq.fill(wordsPerBlock)(true.B))
      }
    }
  }

  io.mem_grant.ready := valid && needs_release_ack && (state === s_release_resp)
  when (state === s_release_resp && io.mem_grant.fire) {
    valid := false.B
    has_data := false.B
    needs_release_ack := false.B
    state := s_invalid
    remain := VecInit(Seq.fill(wordsPerBlock)(true.B))
  }

  when (io.flush) {
    valid := false.B
    has_data := false.B
    needs_release_ack := false.B
    state := s_invalid
    remain := VecInit(Seq.fill(wordsPerBlock)(true.B))
  }
}

class WritebackQueue(params: NonBlockingDCacheParams)(implicit p: Parameters) extends SSModule {
  val io = IO(new Bundle {
    val req = Flipped(Decoupled(new Bundle {
      val paddr = UInt(pAddrBits.W)
      val data = Vec(params.wordsPerBlock, UInt(params.wordBits.W))
      val cmd = UInt(2.W)
      val has_data = Bool()
      val param = UInt(3.W)
      val size = UInt(3.W)
      val c_source = UInt(ssParams.idBits.W)
      val needs_release_ack = Bool()
    }))

    val mem_release = Decoupled(new Bundle {
      val paddr = UInt(pAddrBits.W)
      val data = UInt(params.wordBits.W)
      val source = UInt(ssParams.idBits.W)
      val param = UInt(3.W)
      val size = UInt(3.W)
      val has_data = Bool()
      val last = Bool()
      val first = Bool()
      val is_release = Bool()
    })

    val mem_grant = Flipped(Decoupled(new Bundle {
      val source = UInt(ssParams.idBits.W)
    }))

    val block_addr = Output(Vec(params.nWBQEntries, Valid(UInt(pAddrBits.W))))
    val flush = Input(Bool())
  })

  import params._
  private val firstWBSource = nMSHRs
  private val totalSources = 1 << ssParams.idBits
  private val nWBSources = totalSources - firstWBSource
  private def getBlockAddr(addr: UInt): UInt = addr(pAddrBits - 1, params.offsetBits)
  require(nWBSources > 0, s"WritebackQueue requires free TileLink source IDs beyond ${firstWBSource - 1}")
  require(nWBQEntries <= nWBSources, s"WritebackQueue has $nWBQEntries entries but only $nWBSources TileLink sources are available")

  val entries = Seq.fill(nWBQEntries)(Module(new WritebackEntry(params)))
  val send_lock_valid = RegInit(false.B)
  val send_lock_idx = RegInit(0.U(log2Ceil(nWBQEntries).W))

  val entry_ready_vec = VecInit(entries.map(_.io.req.ready))
  val has_free = entry_ready_vec.asUInt.orR
  val free_idx = PriorityEncoder(entry_ready_vec.asUInt)
  val block_conflict = VecInit(entries.map { entry =>
    entry.io.block_addr.valid && getBlockAddr(entry.io.block_addr.bits) === getBlockAddr(io.req.bits.paddr)
  }).asUInt.orR
  io.req.ready := has_free && !block_conflict

  for (i <- 0 until nWBQEntries) {
    entries(i).io.req.valid := io.req.valid && has_free && !block_conflict && (free_idx === i.U)
    entries(i).io.req.bits := io.req.bits
    entries(i).io.fixed_source := (firstWBSource + i).U
    entries(i).io.mem_release.ready := false.B
    entries(i).io.mem_grant.valid := false.B
    entries(i).io.mem_grant.bits.dummy := true.B
    entries(i).io.flush := io.flush
  }

  val release_bits = Wire(Vec(nWBQEntries, entries.head.io.mem_release.bits.cloneType))
  val release_valid_vec = VecInit(entries.map(_.io.mem_release.valid))
  for (i <- 0 until nWBQEntries) {
    release_bits(i) := entries(i).io.mem_release.bits
  }

  val arb_release_idx = PriorityEncoder(release_valid_vec.asUInt)
  val chosen_release_idx = Mux(send_lock_valid, send_lock_idx, arb_release_idx)
  val chosen_release_valid = Mux(send_lock_valid, release_valid_vec(send_lock_idx), release_valid_vec.asUInt.orR)
  val chosen_release_bits = WireDefault(0.U.asTypeOf(entries.head.io.mem_release.bits.cloneType))
  for (i <- 0 until nWBQEntries) {
    when (chosen_release_idx === i.U) {
      chosen_release_bits := release_bits(i)
    }
    entries(i).io.mem_release.ready := io.mem_release.ready && chosen_release_valid && (chosen_release_idx === i.U)
  }
  io.mem_release.valid := chosen_release_valid
  io.mem_release.bits := chosen_release_bits

  when (send_lock_valid && !release_valid_vec(send_lock_idx)) {
    send_lock_valid := false.B
  } .elsewhen (io.mem_release.fire) {
    when (io.mem_release.bits.last) {
      send_lock_valid := false.B
    } .otherwise {
      send_lock_valid := true.B
      send_lock_idx := chosen_release_idx
    }
  }

  val ack_match_vec = VecInit(entries.map { entry =>
    entry.io.wait_releaseack && entry.io.source_assigned.valid &&
      entry.io.source_assigned.bits === io.mem_grant.bits.source
  })
  val grant_in_range = io.mem_grant.bits.source >= firstWBSource.U &&
    io.mem_grant.bits.source < (firstWBSource + nWBQEntries).U
  io.mem_grant.ready := grant_in_range && ack_match_vec.asUInt.orR
  assert(PopCount(ack_match_vec) <= 1.U, "ReleaseAck matched multiple WBQ entries")

  for (i <- 0 until nWBQEntries) {
    entries(i).io.mem_grant.valid := io.mem_grant.fire && ack_match_vec(i)
  }

  for (i <- 0 until nWBQEntries) {
    io.block_addr(i) := entries(i).io.block_addr
  }
}

object WritebackQueue {
  def apply(params: NonBlockingDCacheParams)(implicit p: Parameters): WritebackQueue = {
    Module(new WritebackQueue(params))
  }
}
