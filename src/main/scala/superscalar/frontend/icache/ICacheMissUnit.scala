package superscalar.frontend.icache

import bus.tilelink.SSTileLink
import chisel3._
import chisel3.util._
import freechips.rocketchip.tilelink._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._

class ICacheMissUnitIO(cacheConfig: ICacheConfig, nMSHR: Int)(implicit p: Parameters) extends Bundle {
  val mem = new TLBundle(SSTileLink.imemBundleParams(cacheConfig.sourceBits))
  val fencei = Input(Bool())

  val probePblock = Input(UInt((cacheConfig.tagBits + cacheConfig.indexBits).W))
  val probeValid = Input(Bool())
  val probeHit = Output(Bool())
  val allocReq = Flipped(Decoupled(new ICacheMissAllocReq(cacheConfig)))
  val dataWrite = Output(new ICacheDataWrite(cacheConfig))
  val tagWrite = Output(new ICacheTagWrite(cacheConfig))
  val fetchResp = Output(Valid(new ICacheMissResp(cacheConfig)))

  val refillSetValid = Output(Bool())
  val refillSetWay = Output(UInt(log2Ceil(cacheConfig.numWays).W))
  val refillSetSet = Output(UInt(cacheConfig.indexBits.W))
  val busy = Output(Bool())
}

class ICacheMissUnit(cacheConfig: ICacheConfig, nMSHR: Int)(implicit p: Parameters) extends SSModule {
  import cacheConfig._

  val io = IO(new ICacheMissUnitIO(cacheConfig, nMSHR))
  val mshrFile = Module(new ICacheMSHRFile(cacheConfig, nMSHR))
  val mshrs = mshrFile.io.mshrs
  val nextMshrs = WireDefault(mshrs)

  private def emptyMshr: ICacheMshrState = 0.U.asTypeOf(new ICacheMshrState(cacheConfig))

  private def makeMissEntry(req: ICacheMissAllocReq): ICacheMshrState = {
    val entry = WireDefault(emptyMshr)
    entry.valid := true.B
    entry.issued := false.B
    entry.cancelled := false.B
    entry.pblock := ICacheUtils.blockAddr(cacheConfig, req.paddr)
    entry.setIdx := req.setIdx
    entry.tag := req.tag
    entry.replWay := req.replWay
    entry.beatCount := 0.U
    for (beat <- 0 until refillCycles) {
      entry.data(beat) := 0.U
    }
    entry
  }

  when(io.fencei) {
    for (i <- 0 until nMSHR) {
      when(mshrs(i).valid) {
        when(mshrs(i).issued) {
          nextMshrs(i) := mshrs(i)
          nextMshrs(i).cancelled := true.B
        }.otherwise {
          nextMshrs(i) := emptyMshr
        }
      }
    }
  }

  // Refill backend policy:
  // pick one allocated-but-not-issued MSHR, send a Get for the whole line,
  // then use TL source id to route refill beats back into that MSHR.
  val issueMshrMask = VecInit((0 until nMSHR).map(i => mshrs(i).valid && !mshrs(i).issued && !mshrs(i).cancelled))
  val issueMshrValid = issueMshrMask.asUInt.orR
  val issueMshrIdx = if (nMSHR == 1) 0.U(cacheConfig.mshrBits.W) else PriorityEncoder(issueMshrMask)
  val freeMshrMask = VecInit((0 until nMSHR).map(i => !mshrs(i).valid))
  val hasFreeMshr = freeMshrMask.asUInt.orR
  val freeMshrIdx = if (nMSHR == 1) 0.U(cacheConfig.mshrBits.W) else PriorityEncoder(freeMshrMask)
  val liveProbeMask = VecInit((0 until nMSHR).map(i => mshrs(i).valid && !mshrs(i).cancelled && mshrs(i).pblock === io.probePblock))

  io.probeHit := io.probeValid && liveProbeMask.asUInt.orR
  io.allocReq.ready := hasFreeMshr && !io.fencei
  io.busy := mshrs.map(_.valid).reduce(_ || _)

  io.mem.a.valid := issueMshrValid && !io.fencei
  io.mem.a.bits.opcode := TLMessages.Get
  io.mem.a.bits.param := 0.U
  io.mem.a.bits.size := log2Ceil(blockSize).U
  io.mem.a.bits.source := issueMshrIdx
  io.mem.a.bits.address := Cat(mshrs(issueMshrIdx).pblock, 0.U(offsetBits.W))
  io.mem.a.bits.mask := Fill(SSTileLink.beatBytes, 1.U(1.W))
  io.mem.a.bits.data := 0.U
  io.mem.a.bits.corrupt := false.B
  io.mem.a.bits.user := DontCare
  io.mem.a.bits.echo := DontCare

  io.mem.d.ready := true.B

  io.dataWrite.valid := false.B
  io.dataWrite.setIdx := 0.U
  io.dataWrite.data := 0.U.asTypeOf(Vec(refillCycles, UInt(wordBits.W)))
  io.dataWrite.way := 0.U
  io.tagWrite.valid := false.B
  io.tagWrite.setIdx := 0.U
  io.tagWrite.tag := 0.U
  io.tagWrite.way := 0.U
  io.fetchResp.valid := false.B
  io.fetchResp.bits := 0.U.asTypeOf(new ICacheMissResp(cacheConfig))
  io.refillSetValid := false.B
  io.refillSetWay := 0.U
  io.refillSetSet := 0.U

  when(io.allocReq.fire) {
    nextMshrs(freeMshrIdx) := makeMissEntry(io.allocReq.bits)
  }

  when(io.mem.a.fire) {
    // Once the Get leaves, keep this entry resident until the full line returns.
    nextMshrs(issueMshrIdx) := mshrs(issueMshrIdx)
    nextMshrs(issueMshrIdx).issued := true.B
  }

  when(io.mem.d.fire) {
    assert(io.mem.d.bits.opcode === TLMessages.AccessAckData, "ICache refill expects AccessAckData")
    assert(!io.mem.d.bits.denied, "ICache refill should not be denied")
    assert(!io.mem.d.bits.corrupt, "ICache refill should not be corrupt")

    val mshrIdx = io.mem.d.bits.source
    val beatIdx = mshrs(mshrIdx).beatCount
    val refillData = Wire(Vec(refillBeats, UInt((SSTileLink.beatBytes * 8).W)))
    refillData := mshrs(mshrIdx).data.asUInt.asTypeOf(refillData)
    refillData(beatIdx) := io.mem.d.bits.data
    val refillLine = refillData.asUInt.asTypeOf(Vec(refillCycles, UInt(wordBits.W)))
    val lastBeat = beatIdx === (refillBeats - 1).U
    val drainOnly = mshrs(mshrIdx).cancelled || io.fencei
    val nextEntry = WireDefault(mshrs(mshrIdx))

    assert(mshrs(mshrIdx).valid, "ICache refill returned for an invalid MSHR")
    assert(mshrs(mshrIdx).issued, "ICache refill returned before request issue")

    // Reconstruct the full line from the stored beats plus the current beat.
    // The pipe only wakes up when the whole line is available.
    // Pack narrow bus beats into fetch words in increasing address order.
    nextEntry.cancelled := mshrs(mshrIdx).cancelled || io.fencei
    nextEntry.beatCount := beatIdx + 1.U
    when(!drainOnly) {
      for (beat <- 0 until refillCycles) {
        nextEntry.data(beat) := refillLine(beat)
      }
    }

    when(lastBeat) {
      // Last beat:
      // 1. publish tag/vb update to make the line globally hittable
      // 2. return the whole line to the main pipe
      // 3. free the MSHR
      when(!drainOnly) {
        io.dataWrite.valid := true.B
        io.dataWrite.setIdx := mshrs(mshrIdx).setIdx
        io.dataWrite.way := mshrs(mshrIdx).replWay
        for (beat <- 0 until refillCycles) {
          io.dataWrite.data(beat) := refillLine(beat)
        }

        io.tagWrite.valid := true.B
        io.tagWrite.setIdx := mshrs(mshrIdx).setIdx
        io.tagWrite.tag := mshrs(mshrIdx).tag
        io.tagWrite.way := mshrs(mshrIdx).replWay

        io.fetchResp.valid := true.B
        io.fetchResp.bits.pblock := mshrs(mshrIdx).pblock
        io.fetchResp.bits.setIdx := mshrs(mshrIdx).setIdx
        for (beat <- 0 until refillCycles) {
          io.fetchResp.bits.data(beat) := refillLine(beat)
        }

        io.refillSetValid := true.B
        io.refillSetWay := mshrs(mshrIdx).replWay
        io.refillSetSet := mshrs(mshrIdx).setIdx
      }

      nextMshrs(mshrIdx) := emptyMshr
    }.otherwise {
      // Middle beat: keep collecting until the line is complete.
      nextMshrs(mshrIdx) := nextEntry
    }
  }

  mshrFile.io.next := nextMshrs
}
