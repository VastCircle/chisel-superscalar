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

  def rowAddr(cacheConfig: ICacheConfig, set_idx: UInt, row_idx: UInt): UInt =
    Cat(set_idx, row_idx)

  def bankIndex(cacheConfig: ICacheConfig, row_idx: UInt): UInt =
    if (cacheConfig.numBanks == 1) {
      0.U(cacheConfig.bankIdxBits.W)
    } else {
      (row_idx >> cacheConfig.bankRowShift).asUInt
    }

  def bankRowIndex(cacheConfig: ICacheConfig, row_idx: UInt): UInt =
    if (cacheConfig.rowsPerBank == 1) {
      0.U(cacheConfig.bankRowBits.W)
    } else {
      row_idx(cacheConfig.bankRowShift - 1, 0)
    }

  def tagOf(cacheConfig: ICacheConfig, paddr: UInt): UInt =
    paddr(paddr.getWidth - 1, cacheConfig.untagBits)

  def blockAddr(cacheConfig: ICacheConfig, paddr: UInt): UInt =
    paddr(paddr.getWidth - 1, cacheConfig.offsetBits)

  def waiterBit(entry_id: UInt, fetchQueueDepth: Int): UInt =
    UIntToOH(entry_id, fetchQueueDepth)

  def pageFault(exc_cause: UInt): Bool =
    exc_cause === Causes.fetch_page_fault.U

  def incPtr(ptr: UInt, depth: Int): UInt =
    Mux(ptr === (depth - 1).U, 0.U(ptr.getWidth.W), ptr + 1.U)
}
