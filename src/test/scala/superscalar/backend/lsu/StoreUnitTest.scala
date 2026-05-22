package superscalar.backend.lsu

import chisel3._
import chiseltest._
import org.scalatest.flatspec.AnyFlatSpec
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.backend.exu.MemoryRequest
import freechips.rocketchip.rocket.{M_XWR}

/**
 * StoreUnit 基本功能测试
 * 
 * 测试 StoreUnit 的基本流水线功能：
 * - TLB 访问
 * - RAW 违例检查
 * - StoreQueue 更新
 * - 写回
 * 
 * Requirements: 2.1-2.7, 5.2, 12.8-12.11
 */
class StoreUnitTest extends AnyFlatSpec with ChiselScalatestTester {
  implicit val p: Parameters = new DefaultConfig
  
  behavior of "StoreUnit"
  
  it should "accept store request and generate TLB request" in {
    test(new StoreUnit) { dut =>
      // 初始化
      dut.io.flush.poke(false.B)
      dut.io.redirect.poke(false.B)
      dut.io.replay.valid.poke(false.B)
      dut.io.sq.replay.ready.poke(false.B)
      dut.io.tlb.resp.paddr.poke(0x1000.U)
      dut.io.tlb.resp.miss.poke(false.B)
      dut.io.tlb.resp.exception.poke(false.B)
      dut.io.lq_raw.check.resp.violation.poke(false.B)
      
      // 发送 Store 请求
      dut.io.memReq.valid.poke(true.B)
      dut.io.memReq.bits.addr.poke(0x1000.U)
      dut.io.memReq.bits.data.poke(0x12345678.U)
      dut.io.memReq.bits.cmd.poke(M_XWR)
      dut.io.memReq.bits.size.poke(2.U)  // Word
      dut.io.memReq.bits.signed.poke(false.B)
      dut.io.memReq.bits.uop.sqIdx.poke(0.U)
      
      dut.clock.step(1)
      
      // 检查 TLB 请求
      dut.io.tlb.req.valid.expect(true.B)
      dut.io.tlb.req.bits.vaddr.expect(0x1000.U)
      
      dut.io.memReq.valid.poke(false.B)
      dut.clock.step(1)
      
      // 检查 RAW 检查
      dut.io.lq_raw.check.valid.expect(true.B)
      
      dut.clock.step(1)
      
      // 检查 StoreQueue 更新
      dut.io.sq.update_addr.valid.expect(true.B)
      dut.io.sq.update_addr.bits.paddr.expect(0x1000.U)
      
      dut.clock.step(1)
      
      // 检查写回
      dut.io.writeBack.valid.expect(true.B)
    }
  }
  
  it should "generate correct write mask for different sizes" in {
    test(new StoreUnit) { dut =>
      // 初始化
      dut.io.flush.poke(false.B)
      dut.io.redirect.poke(false.B)
      dut.io.replay.valid.poke(false.B)
      dut.io.sq.replay.ready.poke(false.B)
      dut.io.tlb.resp.paddr.poke(0x1000.U)
      dut.io.tlb.resp.miss.poke(false.B)
      dut.io.tlb.resp.exception.poke(false.B)
      dut.io.lq_raw.check.resp.violation.poke(false.B)
      
      // 测试 Byte (SB)
      dut.io.memReq.valid.poke(true.B)
      dut.io.memReq.bits.addr.poke(0x1000.U)
      dut.io.memReq.bits.data.poke(0x12.U)
      dut.io.memReq.bits.cmd.poke(M_XWR)
      dut.io.memReq.bits.size.poke(0.U)  // Byte
      dut.io.memReq.bits.uop.sqIdx.poke(0.U)
      
      dut.clock.step(3)
      
      // 检查写掩码 (应该是 0b00000001)
      dut.io.sq.update_addr.valid.expect(true.B)
      dut.io.sq.update_addr.bits.mask.expect(0x01.U)
      
      dut.io.memReq.valid.poke(false.B)
      dut.clock.step(2)
      
      // 测试 Half (SH)
      dut.io.memReq.valid.poke(true.B)
      dut.io.memReq.bits.addr.poke(0x1000.U)
      dut.io.memReq.bits.size.poke(1.U)  // Half
      
      dut.clock.step(3)
      
      // 检查写掩码 (应该是 0b00000011)
      dut.io.sq.update_addr.valid.expect(true.B)
      dut.io.sq.update_addr.bits.mask.expect(0x03.U)
      
      dut.io.memReq.valid.poke(false.B)
      dut.clock.step(2)
      
      // 测试 Word (SW)
      dut.io.memReq.valid.poke(true.B)
      dut.io.memReq.bits.addr.poke(0x1000.U)
      dut.io.memReq.bits.size.poke(2.U)  // Word
      
      dut.clock.step(3)
      
      // 检查写掩码 (应该是 0b00001111)
      dut.io.sq.update_addr.valid.expect(true.B)
      dut.io.sq.update_addr.bits.mask.expect(0x0F.U)
      
      dut.io.memReq.valid.poke(false.B)
      dut.clock.step(2)
      
      // 测试 Double (SD)
      dut.io.memReq.valid.poke(true.B)
      dut.io.memReq.bits.addr.poke(0x1000.U)
      dut.io.memReq.bits.size.poke(3.U)  // Double
      
      dut.clock.step(3)
      
      // 检查写掩码 (应该是 0b11111111)
      dut.io.sq.update_addr.valid.expect(true.B)
      dut.io.sq.update_addr.bits.mask.expect(0xFF.U)
    }
  }
  
  it should "handle TLB miss correctly" in {
    test(new StoreUnit) { dut =>
      // 初始化
      dut.io.flush.poke(false.B)
      dut.io.redirect.poke(false.B)
      dut.io.replay.valid.poke(false.B)
      dut.io.sq.replay.ready.poke(false.B)
      dut.io.tlb.resp.paddr.poke(0x1000.U)
      dut.io.tlb.resp.miss.poke(true.B)  // TLB miss
      dut.io.tlb.resp.exception.poke(false.B)
      dut.io.lq_raw.check.resp.violation.poke(false.B)
      
      // 发送 Store 请求
      dut.io.memReq.valid.poke(true.B)
      dut.io.memReq.bits.addr.poke(0x1000.U)
      dut.io.memReq.bits.data.poke(0x12345678.U)
      dut.io.memReq.bits.cmd.poke(M_XWR)
      dut.io.memReq.bits.size.poke(2.U)
      dut.io.memReq.bits.uop.sqIdx.poke(0.U)
      
      dut.clock.step(3)
      
      // 检查重发请求
      dut.io.sq.replay.valid.expect(true.B)
      dut.io.sq.replay.bits.addr.expect(0x1000.U)
      
      // 不应该写回
      dut.clock.step(1)
      dut.io.writeBack.valid.expect(false.B)
    }
  }
  
  it should "handle RAW violation correctly" in {
    test(new StoreUnit) { dut =>
      // 初始化
      dut.io.flush.poke(false.B)
      dut.io.redirect.poke(false.B)
      dut.io.replay.valid.poke(false.B)
      dut.io.sq.replay.ready.poke(false.B)
      dut.io.tlb.resp.paddr.poke(0x1000.U)
      dut.io.tlb.resp.miss.poke(false.B)
      dut.io.tlb.resp.exception.poke(false.B)
      dut.io.lq_raw.check.resp.violation.poke(false.B)
      
      // 发送 Store 请求
      dut.io.memReq.valid.poke(true.B)
      dut.io.memReq.bits.addr.poke(0x1000.U)
      dut.io.memReq.bits.data.poke(0x12345678.U)
      dut.io.memReq.bits.cmd.poke(M_XWR)
      dut.io.memReq.bits.size.poke(2.U)
      dut.io.memReq.bits.uop.sqIdx.poke(0.U)
      
      dut.clock.step(1)
      dut.io.memReq.valid.poke(false.B)
      
      // 在 s1 阶段注入 RAW 违例
      dut.io.lq_raw.check.resp.violation.poke(true.B)
      dut.io.lq_raw.check.resp.lqIdx.poke(5.U)
      
      dut.clock.step(1)
      
      // 恢复正常
      dut.io.lq_raw.check.resp.violation.poke(false.B)
      
      dut.clock.step(1)
      
      // 检查重定向请求
      dut.io.sq.redirect.valid.expect(true.B)
      
      dut.clock.step(1)
      
      // 不应该写回
      dut.io.writeBack.valid.expect(false.B)
    }
  }
  
  it should "handle flush signal correctly" in {
    test(new StoreUnit) { dut =>
      // 初始化
      dut.io.flush.poke(false.B)
      dut.io.redirect.poke(false.B)
      dut.io.replay.valid.poke(false.B)
      dut.io.sq.replay.ready.poke(false.B)
      dut.io.tlb.resp.paddr.poke(0x1000.U)
      dut.io.tlb.resp.miss.poke(false.B)
      dut.io.tlb.resp.exception.poke(false.B)
      dut.io.lq_raw.check.resp.violation.poke(false.B)
      
      // 发送 Store 请求
      dut.io.memReq.valid.poke(true.B)
      dut.io.memReq.bits.addr.poke(0x1000.U)
      dut.io.memReq.bits.data.poke(0x12345678.U)
      dut.io.memReq.bits.cmd.poke(M_XWR)
      dut.io.memReq.bits.size.poke(2.U)
      dut.io.memReq.bits.uop.sqIdx.poke(0.U)
      
      dut.clock.step(1)
      
      // 在 s1 阶段发起 flush
      dut.io.flush.poke(true.B)
      dut.io.memReq.valid.poke(false.B)
      
      dut.clock.step(1)
      
      // 检查流水线被清空
      dut.io.lq_raw.check.valid.expect(false.B)
      
      dut.clock.step(1)
      dut.io.sq.update_addr.valid.expect(false.B)
      
      dut.clock.step(1)
      dut.io.writeBack.valid.expect(false.B)
    }
  }
}
