package superscalar.frontend.icache

import chisel3._
import chisel3.util._
import freechips.rocketchip.rocket.Causes
import superscalar.common._

object ICacheUtils {
  def setIndex(cacheConfig: ICacheConfig, vaddr: UInt): UInt =
    vaddr(cacheConfig.untagBits - 1, cacheConfig.offsetBits)

  def rowIndex(cacheConfig: ICacheConfig, vaddr: UInt): UInt =
    vaddr(cacheConfig.offsetBits - 1, log2Ceil(cacheConfig.fetchBytes))

  def rowAddr(cacheConfig: ICacheConfig, setIdx: UInt, rowIdx: UInt): UInt =
    Cat(setIdx, rowIdx)

  def bankIndex(cacheConfig: ICacheConfig, rowIdx: UInt): UInt =
    if (cacheConfig.numBanks == 1) {
      0.U(cacheConfig.bankIdxBits.W)
    } else {
      (rowIdx >> cacheConfig.bankRowShift).asUInt
    }

  def bankRowIndex(cacheConfig: ICacheConfig, rowIdx: UInt): UInt =
    if (cacheConfig.rowsPerBank == 1) {
      0.U(cacheConfig.bankRowBits.W)
    } else {
      rowIdx(cacheConfig.bankRowShift - 1, 0)
    }

  def tagOf(cacheConfig: ICacheConfig, paddr: UInt): UInt =
    paddr(paddr.getWidth - 1, cacheConfig.untagBits)

  def blockAddr(cacheConfig: ICacheConfig, paddr: UInt): UInt =
    paddr(paddr.getWidth - 1, cacheConfig.offsetBits)

  def waiterBit(entryId: UInt, fetchQueueDepth: Int): UInt =
    UIntToOH(entryId, fetchQueueDepth)

  def pageFault(excCause: UInt): Bool =
    excCause === Causes.fetch_page_fault.U

  def incPtr(ptr: UInt, depth: Int): UInt =
    Mux(ptr === (depth - 1).U, 0.U(ptr.getWidth.W), ptr + 1.U)
}
