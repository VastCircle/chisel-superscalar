package superscalar.frontend.icache

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._

class ICacheMshrWrite(cacheConfig: ICacheConfig, nMSHR: Int)(implicit p: Parameters) extends SSBundle {
  val valid = Bool()
  val idx = UInt(cacheConfig.mshrBits.W)
  val entry = new ICacheMshrState(cacheConfig)
}

class ICacheMissAllocReq(cacheConfig: ICacheConfig)(implicit p: Parameters) extends SSBundle {
  val paddr = UInt(pAddrBits.W)
  val set_idx = UInt(cacheConfig.indexBits.W)
  val tag = UInt(cacheConfig.tagBits.W)
  val repl_way = UInt(log2Ceil(cacheConfig.numWays).W)
}

class ICachePipeReadReq(cacheConfig: ICacheConfig)(implicit p: Parameters) extends SSBundle {
  val valid = Bool()
  val set_idx = UInt(cacheConfig.indexBits.W)
  val row_idx = UInt(log2Ceil(cacheConfig.refillCycles).W)
}

class ICacheMissResp(cacheConfig: ICacheConfig)(implicit p: Parameters) extends SSBundle {
  import cacheConfig._

  val pblock = UInt((pAddrBits - offsetBits).W)
  val set_idx = UInt(indexBits.W)
  val data = Vec(refillCycles, UInt(wordBits.W))
}

class ICacheDataWrite(cacheConfig: ICacheConfig)(implicit p: Parameters) extends SSBundle {
  val valid = Bool()
  val set_idx = UInt(cacheConfig.indexBits.W)
  val data = Vec(cacheConfig.refillCycles, UInt(cacheConfig.wordBits.W))
  val way = UInt(log2Ceil(cacheConfig.numWays).W)
}

class ICacheTagWrite(cacheConfig: ICacheConfig)(implicit p: Parameters) extends SSBundle {
  val valid = Bool()
  val set_idx = UInt(cacheConfig.indexBits.W)
  val tag = UInt(cacheConfig.tagBits.W)
  val way = UInt(log2Ceil(cacheConfig.numWays).W)
}
