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
  val cancelled = Bool()
  val pblock = UInt((pAddrBits - offsetBits).W)
  val set_idx = UInt(indexBits.W)
  val tag = UInt(tagBits.W)
  val repl_way = UInt(log2Ceil(numWays).W)
  val beat_count = UInt(math.max(1, log2Ceil(refillBeats)).W)
  val data = Vec(refillCycles, UInt(wordBits.W))
}

class ICacheMSHRFileIO(cacheConfig: ICacheConfig, nMSHR: Int)(implicit p: Parameters) extends Bundle {
  val next = Input(Vec(nMSHR, new ICacheMshrState(cacheConfig)))
  val mshrs = Output(Vec(nMSHR, new ICacheMshrState(cacheConfig)))
}

class ICacheMSHRFile(cacheConfig: ICacheConfig, nMSHR: Int)(implicit p: Parameters) extends SSModule {
  val io = IO(new ICacheMSHRFileIO(cacheConfig, nMSHR))

  val mshrs = RegInit(VecInit(Seq.fill(nMSHR)(0.U.asTypeOf(new ICacheMshrState(cacheConfig)))))
  mshrs := io.next
  io.mshrs := mshrs
}
