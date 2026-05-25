package superscalar.lsu.dcache

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.lsu._

class WritebackEntry(params: NonBlockingDCacheParams)(implicit p: Parameters) extends SSModule {
  val io = IO(new Bundle {
    val req = Flipped(Decoupled(new Bundle {
      val paddr = UInt(PAddrBits.W)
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
      val paddr = UInt(PAddrBits.W)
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

    val block_addr = Output(Valid(UInt(PAddrBits.W)))
    val source_assigned = Output(Valid(UInt(ssParams.idBits.W)))
    val wait_releaseack = Output(Bool())
    val flush = Input(Bool())
  })

  import params._

  val s_invalid :: s_release_req :: s_release_resp :: Nil = Enum(3)
  val state = RegInit(s_invalid)

  val valid = RegInit(false.B)
  val paddr = Reg(UInt(PAddrBits.W))
  val data = Reg(Vec(wordsPerBlock, UInt(wordBits.W)))
  val cmd = Reg(UInt(2.W))
  val hasData = RegInit(false.B)
  val param = Reg(UInt(3.W))
  val size = Reg(UInt(3.W))
  val cSource = Reg(UInt(ssParams.idBits.W))
  val needsReleaseAck = RegInit(false.B)
  val remain = RegInit(VecInit(Seq.fill(wordsPerBlock)(true.B)))

  io.block_addr.valid := valid
  io.block_addr.bits := paddr
  io.source_assigned.valid := valid && needsReleaseAck
  io.source_assigned.bits := io.fixed_source
  io.wait_releaseack := valid && needsReleaseAck && (state === s_release_resp)

  io.req.ready := (state === s_invalid) && !valid
  when (io.req.fire) {
    valid := true.B
    paddr := io.req.bits.paddr
    data := io.req.bits.data
    cmd := io.req.bits.cmd
    hasData := io.req.bits.has_data
    param := io.req.bits.param
    size := io.req.bits.size
    cSource := io.req.bits.c_source
    needsReleaseAck := io.req.bits.needs_release_ack
    remain := VecInit(Seq.fill(wordsPerBlock)(io.req.bits.has_data))
    state := s_release_req
  }

  val beatOH = Mux(hasData, PriorityEncoderOH(remain.asUInt), 1.U(wordsPerBlock.W))
  val beatIdx = Mux(hasData, PriorityEncoder(remain), 0.U)
  val beatData = Mux(hasData, data(beatIdx), 0.U)
  val tlSource = Mux(needsReleaseAck, io.fixed_source, cSource)

  io.mem_release.valid := valid && (state === s_release_req)
  io.mem_release.bits.paddr := paddr
  io.mem_release.bits.data := beatData
  io.mem_release.bits.source := tlSource
  io.mem_release.bits.param := param
  io.mem_release.bits.size := size
  io.mem_release.bits.has_data := hasData
  io.mem_release.bits.first := !hasData || beatOH(0)
  io.mem_release.bits.last := !hasData || (PopCount(remain) === 1.U)
  io.mem_release.bits.is_release := needsReleaseAck && (cmd === 0.U)

  when (state === s_release_req && io.mem_release.fire) {
    when (hasData) {
      remain := VecInit(remain.zip(beatOH.asBools).map { case (r, oh) => r && !oh })
    }
    when (io.mem_release.bits.last) {
      when (needsReleaseAck) {
        state := s_release_resp
      } .otherwise {
        valid := false.B
        hasData := false.B
        needsReleaseAck := false.B
        state := s_invalid
        remain := VecInit(Seq.fill(wordsPerBlock)(true.B))
      }
    }
  }

  io.mem_grant.ready := valid && needsReleaseAck && (state === s_release_resp)
  when (state === s_release_resp && io.mem_grant.fire) {
    valid := false.B
    hasData := false.B
    needsReleaseAck := false.B
    state := s_invalid
    remain := VecInit(Seq.fill(wordsPerBlock)(true.B))
  }

  when (io.flush) {
    valid := false.B
    hasData := false.B
    needsReleaseAck := false.B
    state := s_invalid
    remain := VecInit(Seq.fill(wordsPerBlock)(true.B))
  }
}

class WritebackQueue(params: NonBlockingDCacheParams)(implicit p: Parameters) extends SSModule {
  val io = IO(new Bundle {
    val req = Flipped(Decoupled(new Bundle {
      val paddr = UInt(PAddrBits.W)
      val data = Vec(params.wordsPerBlock, UInt(params.wordBits.W))
      val cmd = UInt(2.W)
      val has_data = Bool()
      val param = UInt(3.W)
      val size = UInt(3.W)
      val c_source = UInt(ssParams.idBits.W)
      val needs_release_ack = Bool()
    }))

    val mem_release = Decoupled(new Bundle {
      val paddr = UInt(PAddrBits.W)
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

    val block_addr = Output(Vec(params.nWBQEntries, Valid(UInt(PAddrBits.W))))
    val flush = Input(Bool())
  })

  import params._
  private val firstWBSource = nMSHRs
  private val totalSources = 1 << ssParams.idBits
  private val nWBSources = totalSources - firstWBSource
  private def getBlockAddr(addr: UInt): UInt = addr(PAddrBits - 1, params.offsetBits)
  require(nWBSources > 0, s"WritebackQueue requires free TileLink source IDs beyond ${firstWBSource - 1}")
  require(nWBQEntries <= nWBSources, s"WritebackQueue has $nWBQEntries entries but only $nWBSources TileLink sources are available")

  val entries = Seq.fill(nWBQEntries)(Module(new WritebackEntry(params)))
  val sendLockValid = RegInit(false.B)
  val sendLockIdx = RegInit(0.U(log2Ceil(nWBQEntries).W))

  val entryReadyVec = VecInit(entries.map(_.io.req.ready))
  val hasFree = entryReadyVec.asUInt.orR
  val freeIdx = PriorityEncoder(entryReadyVec.asUInt)
  val blockConflict = VecInit(entries.map { entry =>
    entry.io.block_addr.valid && getBlockAddr(entry.io.block_addr.bits) === getBlockAddr(io.req.bits.paddr)
  }).asUInt.orR
  io.req.ready := hasFree && !blockConflict

  for (i <- 0 until nWBQEntries) {
    entries(i).io.req.valid := io.req.valid && hasFree && !blockConflict && (freeIdx === i.U)
    entries(i).io.req.bits := io.req.bits
    entries(i).io.fixed_source := (firstWBSource + i).U
    entries(i).io.mem_release.ready := false.B
    entries(i).io.mem_grant.valid := false.B
    entries(i).io.mem_grant.bits.dummy := true.B
    entries(i).io.flush := io.flush
  }

  val releaseBits = Wire(Vec(nWBQEntries, entries.head.io.mem_release.bits.cloneType))
  val releaseValidVec = VecInit(entries.map(_.io.mem_release.valid))
  for (i <- 0 until nWBQEntries) {
    releaseBits(i) := entries(i).io.mem_release.bits
  }

  val arbReleaseIdx = PriorityEncoder(releaseValidVec.asUInt)
  val chosenReleaseIdx = Mux(sendLockValid, sendLockIdx, arbReleaseIdx)
  val chosenReleaseValid = Mux(sendLockValid, releaseValidVec(sendLockIdx), releaseValidVec.asUInt.orR)
  val chosenReleaseBits = WireDefault(0.U.asTypeOf(entries.head.io.mem_release.bits.cloneType))
  for (i <- 0 until nWBQEntries) {
    when (chosenReleaseIdx === i.U) {
      chosenReleaseBits := releaseBits(i)
    }
    entries(i).io.mem_release.ready := io.mem_release.ready && chosenReleaseValid && (chosenReleaseIdx === i.U)
  }
  io.mem_release.valid := chosenReleaseValid
  io.mem_release.bits := chosenReleaseBits

  when (sendLockValid && !releaseValidVec(sendLockIdx)) {
    sendLockValid := false.B
  } .elsewhen (io.mem_release.fire) {
    when (io.mem_release.bits.last) {
      sendLockValid := false.B
    } .otherwise {
      sendLockValid := true.B
      sendLockIdx := chosenReleaseIdx
    }
  }

  val ackMatchVec = VecInit(entries.map { entry =>
    entry.io.wait_releaseack && entry.io.source_assigned.valid &&
      entry.io.source_assigned.bits === io.mem_grant.bits.source
  })
  val grantInRange = io.mem_grant.bits.source >= firstWBSource.U &&
    io.mem_grant.bits.source < (firstWBSource + nWBQEntries).U
  io.mem_grant.ready := grantInRange && ackMatchVec.asUInt.orR
  assert(PopCount(ackMatchVec) <= 1.U, "ReleaseAck matched multiple WBQ entries")

  for (i <- 0 until nWBQEntries) {
    entries(i).io.mem_grant.valid := io.mem_grant.fire && ackMatchVec(i)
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
