package superscalar.frontend.icache

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._

class ICacheMshrState(cacheConfig: ICacheConfig)(implicit p: Parameters) extends SSBundle {
  import cacheConfig._

  // This MSHR only tracks backend refill progress for one cache line.
  // Frontend waiters are not stored here anymore; the main pipe is blocking.
  val valid = Bool()
  val issued = Bool()
  val pblock = UInt((PAddrBits - offsetBits).W)
  val setIdx = UInt(indexBits.W)
  val tag = UInt(tagBits.W)
  val replWay = UInt(log2Ceil(numWays).W)
  val beatCount = UInt(log2Ceil(refillCycles).W)
  val data = Vec(refillCycles, UInt(wordBits.W))
}

class ICacheMSHRFileIO(cacheConfig: ICacheConfig, nMSHR: Int)(implicit p: Parameters) extends Bundle {
  val mainWrite = Input(new ICacheMshrWrite(cacheConfig, nMSHR))
  val missWrite = Input(new ICacheMshrWrite(cacheConfig, nMSHR))

  val mshrs = Output(Vec(nMSHR, new ICacheMshrState(cacheConfig)))
}

class ICacheMSHRFile(cacheConfig: ICacheConfig, nMSHR: Int)(implicit p: Parameters) extends SSModule {
  val io = IO(new ICacheMSHRFileIO(cacheConfig, nMSHR))

  val mshrs = RegInit(VecInit(Seq.fill(nMSHR)(0.U.asTypeOf(new ICacheMshrState(cacheConfig)))))
  val nextMshrs = WireDefault(mshrs)

  // `mainWrite` comes from the demand pipe (allocate/wait-slot transition),
  // `missWrite` comes from the refill engine (issue/Get response/update/free).
  // If both write in one cycle, miss-side update wins.
  when(io.mainWrite.valid) {
    nextMshrs(io.mainWrite.idx) := io.mainWrite.entry
  }

  when(io.missWrite.valid) {
    nextMshrs(io.missWrite.idx) := io.missWrite.entry
  }

  mshrs := nextMshrs
  io.mshrs := mshrs
}
