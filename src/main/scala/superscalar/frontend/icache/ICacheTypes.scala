package superscalar.frontend.icache

import bus.tilelink.SSTileLink
import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.frontend._

case class ICacheConfig(
  numSets: Int = 64,
  blockSize: Int = 64,
  numWays: Int = 4,
  fetchBytes: Int = 8,
  numBanks: Int = 2,
  nMSHRs: Int = 2
) {
  require(isPow2(numSets), "numSets must be power of 2")
  require(isPow2(blockSize), "blockSize must be power of 2")
  require(isPow2(numWays), "numWays must be power of 2")
  require(numBanks == 1 || numBanks == 2, "numBanks must be 1 or 2")
  require(nMSHRs > 0, "nMSHRs must be positive")

  val offsetBits = log2Ceil(blockSize)
  val indexBits = log2Ceil(numSets)
  require(blockSize >= SSTileLink.beatBytes && blockSize % SSTileLink.beatBytes == 0,
    "cache line must contain a whole number of TileLink beats")
  val refillBeats = blockSize / SSTileLink.beatBytes
  // Array rows hold fetch words; the memory bus can be narrower than a row.
  val refillCycles = blockSize / fetchBytes
  require(refillCycles % numBanks == 0, "numBanks must evenly divide refillCycles")
  val wordBits = fetchBytes * 8
  val untagBits = offsetBits + indexBits
  val tagBits = 32 - untagBits
  val rowsPerBank = refillCycles / numBanks
  val bankBits = rowsPerBank * wordBits
  val bankIdxBits = math.max(1, log2Ceil(numBanks))
  val bankRowBits = math.max(1, log2Ceil(rowsPerBank))
  val bankRowShift = log2Ceil(rowsPerBank)
  val mshrBits = math.max(1, log2Ceil(nMSHRs))
  val sourceBits = mshrBits
  val isDM = numWays == 1
}

object ICacheConfig {
  def fromCore(params: SSCoreParams): ICacheConfig = ICacheConfig(
    fetchBytes = params.fetchBytes,
    nMSHRs = params.icacheMSHRs
  )
}

class ICacheFetchReq(implicit p: Parameters) extends SSBundle {
  val ftq_ptr = new FtqPtr
  val epoch = UInt(8.W)
  val start_pc = UInt(ssParams.vaddrBitsExtended.W)
  val fall_through_pc = UInt(ssParams.vaddrBitsExtended.W)
  val fetch_mask = UInt(ssParams.fetchWidth.W)
  val cfi_idx = Valid(UInt(log2Ceil(ssParams.fetchWidth).W))
  val pred_target = UInt(ssParams.vaddrBitsExtended.W)
  val raw_pred_valid = UInt(ssParams.bankWidth.W)
  val raw_pred_taken = UInt(ssParams.bankWidth.W)
}

class ICacheFetchResp(cacheConfig: ICacheConfig)(implicit p: Parameters) extends SSBundle {
  val ftq_ptr = new FtqPtr
  val epoch = UInt(8.W)
  val start_pc = UInt(ssParams.vaddrBitsExtended.W)
  val fall_through_pc = UInt(ssParams.vaddrBitsExtended.W)
  val fetch_mask = UInt(ssParams.fetchWidth.W)
  val cfi_idx = Valid(UInt(log2Ceil(ssParams.fetchWidth).W))
  val pred_target = UInt(ssParams.vaddrBitsExtended.W)
  val raw_pred_valid = UInt(ssParams.bankWidth.W)
  val raw_pred_taken = UInt(ssParams.bankWidth.W)
  val data = UInt(cacheConfig.wordBits.W)
  val ae = Bool()
  val pf = Bool()
}

class ICacheReq(implicit p: Parameters) extends SSBundle()(p) {
  val addr = UInt(ssParams.xlen.W)
}

class ICacheResp(cacheConfig: ICacheConfig)(implicit p: Parameters) extends SSBundle()(p) {
  val data = UInt(cacheConfig.wordBits.W)
  val replay = Bool()
  val ae = Bool()
  val pf = Bool()
}
