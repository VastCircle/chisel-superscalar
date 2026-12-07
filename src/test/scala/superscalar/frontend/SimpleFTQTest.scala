package superscalar.frontend

import chisel3._
import chisel3.util._
import chiseltest._
import org.scalatest.flatspec.AnyFlatSpec
import superscalar._
import org.chipsalliance.cde.config.Parameters

class SimpleFTQTest extends AnyFlatSpec with ChiselScalatestTester {
  implicit val config = SuperscalarConfig()
  implicit val p: Parameters = config.toInstance

  "SimpleFTQ" should "allocate and fetch entries correctly" in {
    test(new SimpleFTQ) { dut =>
      // 初始状态检查
      dut.io.debug.num_valid.expect(0.U)
      dut.io.debug.num_fetched.expect(0.U)

      // 测试 BPU 分配
      dut.io.from_bpu.valid.poke(true.B)
      dut.io.from_bpu.bits.start_pc.poke(0x80000000L.U)
      dut.io.from_bpu.bits.nextPC.poke(0x80000004L.U)
      dut.io.from_bpu.bits.taken.poke(false.B)
      dut.io.from_bpu.bits.cfiIndex.valid.poke(false.B)
      dut.io.from_bpu.bits.bpuMeta.poke(0.U)

      dut.io.from_bpu.ready.expect(true.B)
      dut.clock.step()

      // 检查分配后状态
      dut.io.debug.num_valid.expect(1.U)
      dut.io.debug.bpu_ptr.value.expect(1.U)

      // 测试 IFU 请求
      dut.io.to_ifu.ready.poke(true.B)
      dut.io.to_ifu.valid.expect(true.B)
      dut.io.to_ifu.bits.ftq_idx.expect(0.U)
      dut.io.to_ifu.bits.ftqEntry.start_pc.expect(0x80000000L.U)

      dut.clock.step()

      // 检查 IFU 指针移动
      dut.io.debug.ifu_ptr.value.expect(1.U)

      // 模拟 IFU 响应
      dut.io.from_ifu.valid.poke(true.B)
      dut.io.from_ifu.bits.ftq_idx.poke(0.U)
      dut.io.from_ifu.bits.success.poke(true.B)

      dut.clock.step()

      // 检查取指完成
      dut.io.debug.num_fetched.expect(1.U)

      // 测试提交
      dut.io.commit.valid.poke(true.B)
      dut.io.commit.bits.ftq_idx.poke(0.U)

      dut.clock.step()

      // 检查提交后状态
      dut.io.debug.num_valid.expect(0.U)
      dut.io.debug.commit_ptr.value.expect(1.U)

      println("SimpleFTQ basic functionality test passed!")
    }
  }

  "SimpleFTQ" should "handle redirects correctly" in {
    test(new SimpleFTQ) { dut =>
      // 分配多个条目
      for (i <- 0 until 4) {
        dut.io.from_bpu.valid.poke(true.B)
        dut.io.from_bpu.bits.start_pc.poke((0x80000000L + i * 4).U)
        dut.io.from_bpu.bits.nextPC.poke((0x80000000L + (i + 1) * 4).U)
        dut.io.from_bpu.bits.taken.poke(false.B)
        dut.io.from_bpu.bits.cfiIndex.valid.poke(false.B)
        dut.clock.step()
      }

      // 检查分配了4个条目
      dut.io.debug.num_valid.expect(4.U)
      dut.io.debug.bpu_ptr.value.expect(4.U)

      // 触发重定向到第2个条目
      dut.io.redirect.valid.poke(true.B)
      dut.io.redirect.bits.ftq_idx.poke(1.U)
      dut.io.redirect.bits.target.poke(0x80001000L.U)
      dut.io.redirect.bits.isMispredict.poke(true.B)

      dut.clock.step()

      // 检查重定向后状态 - 应该清空第1个条目之后的所有条目
      dut.io.debug.bpu_ptr.value.expect(2.U)
      dut.io.debug.ifu_ptr.value.expect(2.U)

      println("SimpleFTQ redirect test passed!")
    }
  }
}
