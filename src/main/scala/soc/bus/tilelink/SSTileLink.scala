package bus.tilelink

import chisel3.util.log2Ceil

import freechips.rocketchip.tilelink.{TLBundleParameters, TLCacheCorkParams}

import superscalar.common._
import superscalar.lsu.dcache.NonBlockingDCacheParams

object SSTileLink extends HasSuperScalarCoreParameter {
  private val dcacheParams = NonBlockingDCacheParams()
  val corkSinkIds: Int = TLCacheCorkParams().sinkIds
  val corkSinkBits: Int = math.max(log2Ceil(corkSinkIds), 1)

  val beatBytes: Int = dataBytes
  val beatSize: Int = log2Ceil(beatBytes)
  val maxTransferBytes: Int = dcacheParams.blockBytes
  val maxTransferBeats: Int = maxTransferBytes / beatBytes
  val lineSize: Int = log2Ceil(maxTransferBytes)

  def imemBundleParams(sourceBits: Int): TLBundleParameters = TLBundleParameters(
    addressBits = pAddrBits,
    dataBits = coreDataBits,
    sourceBits = math.max(sourceBits, 1),
    sinkBits = 1,
    sizeBits = log2Ceil(lineSize + 1),
    echoFields = Nil,
    requestFields = Nil,
    responseFields = Nil,
    hasBCE = false
  )

  def dmemBundleParams(sourceBits: Int): TLBundleParameters = TLBundleParameters(
    addressBits = pAddrBits,
    dataBits = coreDataBits,
    sourceBits = math.max(sourceBits, 1),
    sinkBits = corkSinkBits,
    sizeBits = log2Ceil(lineSize + 1),
    echoFields = Nil,
    requestFields = Nil,
    responseFields = Nil,
    hasBCE = true
  )

  def uncacheBundleParams(sourceBits: Int): TLBundleParameters = TLBundleParameters(
    addressBits = pAddrBits,
    dataBits = coreDataBits,
    sourceBits = math.max(sourceBits, 1),
    sinkBits = 1,
    sizeBits = log2Ceil(lineSize + 1),
    echoFields = Nil,
    requestFields = Nil,
    responseFields = Nil,
    hasBCE = false
  )

  def ptwBundleParams(sourceBits: Int): TLBundleParameters = uncacheBundleParams(sourceBits)
}
