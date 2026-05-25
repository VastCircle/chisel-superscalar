package superscalar.lsu.dcache

import chisel3._
import chisel3.util._

/**
 * 非阻塞 DCache 配置参数
 * 
 */
case class NonBlockingDCacheParams(
  nSets: Int = 128,           // 缓存组数
  nWays: Int = 4,             // 路数
  blockBytes: Int = 64,       // 缓存块大小
  nLoadPipes: Int = 1,        // Load 流水线数量
  nMSHRs: Int = 16,           // MSHR 数量
  nWBQEntries: Int = 16,      // WritebackQueue 大小
  nProbeQEntries: Int = 8,    // ProbeQueue 大小
  nBanks: Int = 8             // Data 数组 bank 数量
) {
  require(isPow2(nSets), "nSets must be power of 2")
  require(isPow2(nWays), "nWays must be power of 2")
  require(isPow2(blockBytes), "blockBytes must be power of 2")
  require(nWays == 4, "Only 4-way is supported for PLRU")
  require(nBanks == 8, "Only 8 banks are supported")
  
  val offsetBits = log2Ceil(blockBytes)        // 块内偏移位数（6位）
  val indexBits = log2Ceil(nSets)              // 索引位数（8位）
  val wordsPerBlock = blockBytes / 8           // 每块的字数（8个字）
  val wordBits = 64                            // 字位宽（64位）
  val untagBits = offsetBits + indexBits       // 非标签位数
  val tagBits = 40 - untagBits                 // 标签位数（假设 40 位物理地址）
  val bankBytes = blockBytes / nBanks          // 每个 bank 的字节数（8字节）
  val bankOffsetBits = log2Ceil(bankBytes)     // bank 内偏移位数（3位）
  val pageOffsetBits = 12                      // 当前仅支持 4KB page
  val aliasBits = (untagBits - pageOffsetBits).max(0)

  def getIdx(addr: UInt): UInt = addr(untagBits - 1, offsetBits)

  def getBankIdx(addr: UInt): UInt = addr(offsetBits - 1, bankOffsetBits)

  def getAlias(vaddr: UInt): UInt =
    if (aliasBits > 0) vaddr(untagBits - 1, pageOffsetBits) else 0.U(1.W)

  def isAliasMatch(vaddr0: UInt, vaddr1: UInt): Bool =
    if (aliasBits > 0) getAlias(vaddr0) === getAlias(vaddr1) else true.B
}
