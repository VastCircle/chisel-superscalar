package superscalar.frontend.icache

import bus.tilelink.SSTileLink
import chisel3._
import chisel3.util._
import freechips.rocketchip.tilelink._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._

class ICacheMissUnitIO(cacheConfig: ICacheConfig, nMSHR: Int)(implicit p: Parameters) extends Bundle {
  val mem = new TLBundle(SSTileLink.imemBundleParams(cacheConfig.sourceBits))

  val mshrs = Input(Vec(nMSHR, new ICacheMshrState(cacheConfig)))

  val mshrWrite = Output(new ICacheMshrWrite(cacheConfig, nMSHR))
  val dataWrite = Output(new ICacheDataWrite(cacheConfig))
  val tagWrite = Output(new ICacheTagWrite(cacheConfig))
  val fetchResp = Output(Valid(new ICacheMissResp(cacheConfig)))

  val refillSetValid = Output(Bool())
  val refillSetWay = Output(UInt(log2Ceil(cacheConfig.numWays).W))
  val refillSetSet = Output(UInt(cacheConfig.indexBits.W))
}

class ICacheMissUnit(cacheConfig: ICacheConfig, nMSHR: Int)(implicit p: Parameters) extends SSModule {
  import cacheConfig._

  val io = IO(new ICacheMissUnitIO(cacheConfig, nMSHR))

  // Refill backend policy:
  // pick one allocated-but-not-issued MSHR, send a Get for the whole line,
  // then use TL source id to route refill beats back into that MSHR.
  val issueMshrMask = VecInit((0 until nMSHR).map(i => io.mshrs(i).valid && !io.mshrs(i).issued))
  val issueMshrValid = issueMshrMask.asUInt.orR
  val issueMshrIdx = if (nMSHR == 1) 0.U(cacheConfig.mshrBits.W) else PriorityEncoder(issueMshrMask)

  io.mem.a.valid := issueMshrValid
  io.mem.a.bits.opcode := TLMessages.Get
  io.mem.a.bits.param := 0.U
  io.mem.a.bits.size := log2Ceil(blockSize).U
  io.mem.a.bits.source := issueMshrIdx
  io.mem.a.bits.address := Cat(io.mshrs(issueMshrIdx).pblock, 0.U(offsetBits.W))
  io.mem.a.bits.mask := Fill(SSTileLink.beatBytes, 1.U(1.W))
  io.mem.a.bits.data := 0.U
  io.mem.a.bits.corrupt := false.B
  io.mem.a.bits.user := DontCare
  io.mem.a.bits.echo := DontCare

  io.mem.d.ready := true.B

  io.mshrWrite.valid := false.B
  io.mshrWrite.idx := 0.U
  io.mshrWrite.entry := 0.U.asTypeOf(new ICacheMshrState(cacheConfig))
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

  when(io.mem.a.fire) {
    // Once the Get leaves, keep this entry resident until the full line returns.
    io.mshrWrite.valid := true.B
    io.mshrWrite.idx := issueMshrIdx
    io.mshrWrite.entry := io.mshrs(issueMshrIdx)
    io.mshrWrite.entry.issued := true.B
  }

  when(io.mem.d.fire) {
    assert(io.mem.d.bits.opcode === TLMessages.AccessAckData, "ICache refill expects AccessAckData")
    assert(!io.mem.d.bits.denied, "ICache refill should not be denied")
    assert(!io.mem.d.bits.corrupt, "ICache refill should not be corrupt")

    val mshrIdx = io.mem.d.bits.source
    val beatIdx = io.mshrs(mshrIdx).beatCount
    val refillData = io.mem.d.bits.data
    val refillLine = Wire(Vec(refillCycles, UInt(wordBits.W)))

    // Reconstruct the full line from the stored beats plus the current beat.
    // The pipe only wakes up when the whole line is available.
    for (beat <- 0 until refillCycles) {
      refillLine(beat) := io.mshrs(mshrIdx).data(beat)
    }
    refillLine(beatIdx) := refillData

    io.mshrWrite.valid := true.B
    io.mshrWrite.idx := mshrIdx
    io.mshrWrite.entry := io.mshrs(mshrIdx)
    for (beat <- 0 until refillCycles) {
      io.mshrWrite.entry.data(beat) := refillLine(beat)
    }

    when(beatIdx === (refillCycles - 1).U) {
      // Last beat:
      // 1. publish tag/vb update to make the line globally hittable
      // 2. return the whole line to the main pipe
      // 3. free the MSHR
      io.dataWrite.valid := true.B
      io.dataWrite.setIdx := io.mshrs(mshrIdx).setIdx
      io.dataWrite.way := io.mshrs(mshrIdx).replWay
      for (beat <- 0 until refillCycles) {
        io.dataWrite.data(beat) := refillLine(beat)
      }

      io.tagWrite.valid := true.B
      io.tagWrite.setIdx := io.mshrs(mshrIdx).setIdx
      io.tagWrite.tag := io.mshrs(mshrIdx).tag
      io.tagWrite.way := io.mshrs(mshrIdx).replWay

      io.fetchResp.valid := true.B
      io.fetchResp.bits.pblock := io.mshrs(mshrIdx).pblock
      io.fetchResp.bits.setIdx := io.mshrs(mshrIdx).setIdx
      for (beat <- 0 until refillCycles) {
        io.fetchResp.bits.data(beat) := refillLine(beat)
      }

      io.refillSetValid := true.B
      io.refillSetWay := io.mshrs(mshrIdx).replWay
      io.refillSetSet := io.mshrs(mshrIdx).setIdx

      io.mshrWrite.entry.valid := false.B
      io.mshrWrite.entry.issued := false.B
      io.mshrWrite.entry.beatCount := 0.U
    }.otherwise {
      // Middle beat: keep collecting until the line is complete.
      io.mshrWrite.entry.beatCount := beatIdx + 1.U
    }
  }
}
