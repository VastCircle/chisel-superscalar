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

  val probe_pblock = Input(UInt((cacheConfig.tagBits + cacheConfig.indexBits).W))
  val probe_valid = Input(Bool())
  val probe_hit = Output(Bool())
  val alloc_req = Flipped(Decoupled(new ICacheMissAllocReq(cacheConfig)))
  val data_write = Output(new ICacheDataWrite(cacheConfig))
  val tag_write = Output(new ICacheTagWrite(cacheConfig))
  val fetch_resp = Output(Valid(new ICacheMissResp(cacheConfig)))

  val refill_set_valid = Output(Bool())
  val refill_set_way = Output(UInt(log2Ceil(cacheConfig.numWays).W))
  val refill_set_set = Output(UInt(cacheConfig.indexBits.W))
  val busy = Output(Bool())
}

class ICacheMissUnit(cacheConfig: ICacheConfig, nMSHR: Int)(implicit p: Parameters) extends SSModule {
  import cacheConfig._

  val io = IO(new ICacheMissUnitIO(cacheConfig, nMSHR))
  val mshr_file = Module(new ICacheMSHRFile(cacheConfig, nMSHR))
  val mshrs = mshr_file.io.mshrs
  val next_mshrs = WireDefault(mshrs)

  private def empty_mshr: ICacheMshrState = 0.U.asTypeOf(new ICacheMshrState(cacheConfig))

  private def makeMissEntry(req: ICacheMissAllocReq): ICacheMshrState = {
    val entry = WireDefault(empty_mshr)
    entry.valid := true.B
    entry.issued := false.B
    entry.cancelled := false.B
    entry.pblock := ICacheUtils.blockAddr(cacheConfig, req.paddr)
    entry.set_idx := req.set_idx
    entry.tag := req.tag
    entry.repl_way := req.repl_way
    entry.beat_count := 0.U
    for (beat <- 0 until refillCycles) {
      entry.data(beat) := 0.U
    }
    entry
  }

  when(io.fencei) {
    for (i <- 0 until nMSHR) {
      when(mshrs(i).valid) {
        when(mshrs(i).issued) {
          next_mshrs(i) := mshrs(i)
          next_mshrs(i).cancelled := true.B
        }.otherwise {
          next_mshrs(i) := empty_mshr
        }
      }
    }
  }

  // Refill backend policy:
  // pick one allocated-but-not-issued MSHR, send a Get for the whole line,
  // then use TL source id to route refill beats back into that MSHR.
  val issue_mshr_mask = VecInit((0 until nMSHR).map(i => mshrs(i).valid && !mshrs(i).issued && !mshrs(i).cancelled))
  val issue_mshr_valid = issue_mshr_mask.asUInt.orR
  val issue_mshr_idx = if (nMSHR == 1) 0.U(cacheConfig.mshrBits.W) else PriorityEncoder(issue_mshr_mask)
  val free_mshr_mask = VecInit((0 until nMSHR).map(i => !mshrs(i).valid))
  val has_free_mshr = free_mshr_mask.asUInt.orR
  val free_mshr_idx = if (nMSHR == 1) 0.U(cacheConfig.mshrBits.W) else PriorityEncoder(free_mshr_mask)
  val live_probe_mask = VecInit((0 until nMSHR).map(i => mshrs(i).valid && !mshrs(i).cancelled && mshrs(i).pblock === io.probe_pblock))

  io.probe_hit := io.probe_valid && live_probe_mask.asUInt.orR
  io.alloc_req.ready := has_free_mshr && !io.fencei
  io.busy := mshrs.map(_.valid).reduce(_ || _)

  io.mem.a.valid := issue_mshr_valid && !io.fencei
  io.mem.a.bits.opcode := TLMessages.Get
  io.mem.a.bits.param := 0.U
  io.mem.a.bits.size := log2Ceil(blockSize).U
  io.mem.a.bits.source := issue_mshr_idx
  io.mem.a.bits.address := Cat(mshrs(issue_mshr_idx).pblock, 0.U(offsetBits.W))
  io.mem.a.bits.mask := Fill(SSTileLink.beatBytes, 1.U(1.W))
  io.mem.a.bits.data := 0.U
  io.mem.a.bits.corrupt := false.B
  io.mem.a.bits.user := DontCare
  io.mem.a.bits.echo := DontCare

  io.mem.d.ready := true.B

  io.data_write.valid := false.B
  io.data_write.set_idx := 0.U
  io.data_write.data := 0.U.asTypeOf(Vec(refillCycles, UInt(wordBits.W)))
  io.data_write.way := 0.U
  io.tag_write.valid := false.B
  io.tag_write.set_idx := 0.U
  io.tag_write.tag := 0.U
  io.tag_write.way := 0.U
  io.fetch_resp.valid := false.B
  io.fetch_resp.bits := 0.U.asTypeOf(new ICacheMissResp(cacheConfig))
  io.refill_set_valid := false.B
  io.refill_set_way := 0.U
  io.refill_set_set := 0.U

  when(io.alloc_req.fire) {
    next_mshrs(free_mshr_idx) := makeMissEntry(io.alloc_req.bits)
  }

  when(io.mem.a.fire) {
    // Once the Get leaves, keep this entry resident until the full line returns.
    next_mshrs(issue_mshr_idx) := mshrs(issue_mshr_idx)
    next_mshrs(issue_mshr_idx).issued := true.B
  }

  when(io.mem.d.fire) {
    assert(io.mem.d.bits.opcode === TLMessages.AccessAckData, "ICache refill expects AccessAckData")
    assert(!io.mem.d.bits.denied, "ICache refill should not be denied")
    assert(!io.mem.d.bits.corrupt, "ICache refill should not be corrupt")

    val mshr_idx = io.mem.d.bits.source
    val beat_idx = mshrs(mshr_idx).beat_count
    val refill_data = Wire(Vec(refillBeats, UInt((SSTileLink.beatBytes * 8).W)))
    refill_data := mshrs(mshr_idx).data.asUInt.asTypeOf(refill_data)
    refill_data(beat_idx) := io.mem.d.bits.data
    val refill_line = refill_data.asUInt.asTypeOf(Vec(refillCycles, UInt(wordBits.W)))
    val last_beat = beat_idx === (refillBeats - 1).U
    val drain_only = mshrs(mshr_idx).cancelled || io.fencei
    val next_entry = WireDefault(mshrs(mshr_idx))

    assert(mshrs(mshr_idx).valid, "ICache refill returned for an invalid MSHR")
    assert(mshrs(mshr_idx).issued, "ICache refill returned before request issue")

    // Reconstruct the full line from the stored beats plus the current beat.
    // The pipe only wakes up when the whole line is available.
    // Pack narrow bus beats into fetch words in increasing address order.
    next_entry.cancelled := mshrs(mshr_idx).cancelled || io.fencei
    next_entry.beat_count := beat_idx + 1.U
    when(!drain_only) {
      for (beat <- 0 until refillCycles) {
        next_entry.data(beat) := refill_line(beat)
      }
    }

    when(last_beat) {
      // Last beat:
      // 1. publish tag/vb update to make the line globally hittable
      // 2. return the whole line to the main pipe
      // 3. free the MSHR
      when(!drain_only) {
        io.data_write.valid := true.B
        io.data_write.set_idx := mshrs(mshr_idx).set_idx
        io.data_write.way := mshrs(mshr_idx).repl_way
        for (beat <- 0 until refillCycles) {
          io.data_write.data(beat) := refill_line(beat)
        }

        io.tag_write.valid := true.B
        io.tag_write.set_idx := mshrs(mshr_idx).set_idx
        io.tag_write.tag := mshrs(mshr_idx).tag
        io.tag_write.way := mshrs(mshr_idx).repl_way

        io.fetch_resp.valid := true.B
        io.fetch_resp.bits.pblock := mshrs(mshr_idx).pblock
        io.fetch_resp.bits.set_idx := mshrs(mshr_idx).set_idx
        for (beat <- 0 until refillCycles) {
          io.fetch_resp.bits.data(beat) := refill_line(beat)
        }

        io.refill_set_valid := true.B
        io.refill_set_way := mshrs(mshr_idx).repl_way
        io.refill_set_set := mshrs(mshr_idx).set_idx
      }

      next_mshrs(mshr_idx) := empty_mshr
    }.otherwise {
      // Middle beat: keep collecting until the line is complete.
      next_mshrs(mshr_idx) := next_entry
    }
  }

  mshr_file.io.next := next_mshrs
}
