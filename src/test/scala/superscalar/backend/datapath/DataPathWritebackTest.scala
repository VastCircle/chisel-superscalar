package superscalar.backend.datapath

import chisel3._
import chiseltest._
import org.chipsalliance.cde.config.Parameters
import org.scalatest.flatspec.AnyFlatSpec
import superscalar.common._

class DataPathWritebackTest extends AnyFlatSpec with ChiselScalatestTester {
  implicit val p: Parameters = Parameters.empty.alterPartial {
    case SSCoreParamsKey => SSCoreParams()
  }

  private def zero(data: Data): Unit = data match {
    case value: Bool => value.poke(false.B)
    case value: UInt => value.poke(0.U)
    case value: SInt => value.poke(0.S)
    case record: Record => record.elements.values.foreach(zero)
    case vector: Vec[_] => vector.foreach(zero)
  }

  private def init(dut: DataPath): Unit = {
    zero(dut.io.redirect)
    dut.io.write_back.foreach(zero)
    dut.io.from_issue_queues.foreach(_.foreach { port =>
      port.valid.poke(false.B)
      zero(port.bits)
    })
    dut.io.to_exe_units.foreach(_.foreach(_.ready.poke(true.B)))
    dut.io.arch_reg_read.foreach(_.addr.poke(0.U))
    dut.clock.step()
  }

  private def write(dut: DataPath, port: Int, addr: Int, data: BigInt,
                    rob: Int = 10, flag: Boolean = false): Unit = {
    val wb = dut.io.write_back(port)
    zero(wb.bits)
    wb.valid.poke(true.B)
    wb.bits.pdest.poke(addr.U)
    wb.bits.data.poke(data.U)
    wb.bits.rob_ptr.value.poke(rob.U)
    wb.bits.rob_ptr.flag.poke(flag.B)
  }

  private def redirect(dut: DataPath, rob: Int, flushItself: Boolean = false,
                       flag: Boolean = false): Unit = {
    zero(dut.io.redirect)
    dut.io.redirect.valid.poke(true.B)
    dut.io.redirect.bits.rob_ptr.value.poke(rob.U)
    dut.io.redirect.bits.rob_ptr.flag.poke(flag.B)
    dut.io.redirect.bits.flush_itself.poke(flushItself.B)
  }

  behavior of "DataPath final RF write stage"

  it should "register address data and enable together and sustain every write port" in {
    test(new DataPath) { dut =>
      init(dut)
      val ports = dut.io.write_back.length
      for (i <- 0 until ports) {
        dut.io.arch_reg_read(i).addr.poke((i + 1).U)
        dut.io.arch_reg_read(i + ports).addr.poke((i + ports + 1).U)
        write(dut, i, i + 1, BigInt(0x100 + i))
      }
      dut.clock.step() // Capture the first packet, without writing the RF yet.
      for (i <- 0 until ports) {
        dut.io.arch_reg_read(i).data.expect(0.U)
        write(dut, i, i + ports + 1, BigInt(0x200 + i))
      }
      dut.clock.step() // Write the first packet and capture the next packet.
      dut.io.write_back.foreach(_.valid.poke(false.B))
      for (i <- 0 until ports) dut.io.arch_reg_read(i).data.expect(0.U)
      dut.clock.step() // Read the first packet and write the second packet.
      for (i <- 0 until ports) {
        dut.io.arch_reg_read(i).data.expect((0x100 + i).U)
        dut.io.arch_reg_read(i + ports).data.expect(0.U)
      }
      dut.clock.step()
      for (i <- 0 until ports) {
        dut.io.arch_reg_read(i + ports).data.expect((0x200 + i).U)
      }
    }
  }

  it should "cancel younger and self-flushed inputs while retaining older results across wrap" in {
    test(new DataPath) { dut =>
      init(dut)
      for (i <- 0 until 4) dut.io.arch_reg_read(i).addr.poke((i + 1).U)
      val last = p(SSCoreParamsKey).robEntries - 1
      redirect(dut, rob = 0, flushItself = true, flag = true)
      write(dut, 0, 1, 0x11, rob = last, flag = false) // Older across wrap.
      write(dut, 1, 2, 0x22, rob = 0, flag = true) // Redirect itself.
      write(dut, 2, 3, 0x33, rob = 1, flag = true) // Younger across wrap.
      dut.clock.step()
      dut.io.write_back.foreach(_.valid.poke(false.B))
      dut.io.redirect.valid.poke(false.B)
      dut.clock.step(2)
      dut.io.arch_reg_read(0).data.expect(0x11.U)
      dut.io.arch_reg_read(1).data.expect(0.U)
      dut.io.arch_reg_read(2).data.expect(0.U)

      redirect(dut, rob = 4, flushItself = false, flag = true)
      write(dut, 0, 4, 0x44, rob = 4, flag = true)
      dut.clock.step()
      dut.io.write_back.foreach(_.valid.poke(false.B))
      dut.io.redirect.valid.poke(false.B)
      dut.clock.step(2)
      dut.io.arch_reg_read(3).data.expect(0x44.U)
    }
  }

  it should "drain an accepted speculative write during a new redirect before destination reuse" in {
    test(new DataPath) { dut =>
      init(dut)
      dut.io.arch_reg_read(0).addr.poke(12.U)
      dut.io.arch_reg_read(1).addr.poke(13.U)
      write(dut, 0, 12, 0x1234, rob = 12)
      dut.clock.step()
      redirect(dut, rob = 8)
      write(dut, 0, 13, 0xdead, rob = 13)
      dut.clock.step() // The old pending write drains; new input is cancelled.
      dut.io.write_back.foreach(_.valid.poke(false.B))
      dut.io.redirect.valid.poke(false.B)
      dut.clock.step()
      dut.io.arch_reg_read(0).data.expect(0x1234.U)
      dut.io.arch_reg_read(1).data.expect(0.U)

      // A recovered instruction can later reuse the physical destination.
      write(dut, 0, 12, 0x5678, rob = 9)
      dut.clock.step()
      dut.io.write_back.foreach(_.valid.poke(false.B))
      dut.clock.step(3)
      dut.io.arch_reg_read(0).data.expect(0x5678.U)
      dut.io.arch_reg_read(1).data.expect(0.U)
    }
  }

  it should "forward the registered result and then read it normally after writeback" in {
    test(new DataPath) { dut =>
      init(dut)
      val req = dut.io.from_issue_queues(0)(0)
      val resp = dut.io.to_exe_units(0)(0)
      req.bits.prs1.poke(40.U)
      req.bits.prs2.poke(0.U)
      req.valid.poke(true.B)
      write(dut, 0, 40, BigInt("123456789abcdef0", 16))
      dut.clock.step()
      req.valid.poke(false.B)
      dut.io.write_back.foreach(_.valid.poke(false.B))
      resp.valid.expect(true.B)
      resp.bits.prs1_data.expect("h123456789abcdef0".U)
      resp.bits.prs2_data.expect(0.U)
      dut.clock.step(2)

      // A normally woken consumer reaches RF read after the pending write.
      resp.ready.poke(false.B)
      req.valid.poke(true.B)
      dut.clock.step()
      req.valid.poke(false.B)
      for (_ <- 0 until 3) {
        resp.valid.expect(true.B)
        resp.bits.prs1_data.expect("h123456789abcdef0".U)
        dut.clock.step()
      }
      resp.ready.poke(true.B)
      dut.clock.step()
      resp.valid.expect(false.B)
    }
  }

  it should "hold a bypassed operand stable while the DataPath t1 response is blocked" in {
    test(new DataPath) { dut =>
      init(dut)
      val req = dut.io.from_issue_queues(0)(0)
      val resp = dut.io.to_exe_units(0)(0)
      val forwarded = BigInt("123456789abcdef0", 16)

      resp.ready.poke(false.B)
      req.bits.prs1.poke(40.U)
      req.bits.prs2.poke(0.U)
      req.bits.prs1_bypass_level.poke(1.U)
      req.bits.prs1_producer_id.poke(0.U)
      req.bits.prs1_producer_rob_ptr.value.poke(10.U)
      req.bits.prs1_producer_rob_ptr.flag.poke(false.B)
      req.valid.poke(true.B)
      write(dut, 0, 40, forwarded)
      dut.clock.step() // RF read and final-write-stage bypass are captured together.

      req.valid.poke(false.B)
      dut.io.write_back.foreach(_.valid.poke(false.B))
      resp.valid.expect(true.B)
      resp.bits.prs1_data.expect(forwarded.U)
      dut.clock.step() // The bypass pulse expires while t1 remains blocked.

      resp.valid.expect(true.B)
      resp.bits.prs1_data.expect(forwarded.U)
      dut.clock.step(2)
      resp.valid.expect(true.B)
      resp.bits.prs1_data.expect(forwarded.U)

      resp.ready.poke(true.B)
      dut.clock.step()
      resp.valid.expect(false.B)
    }
  }

  it should "forward the retained second bypass level to a one-cycle-deferred read" in {
    test(new DataPath) { dut =>
      init(dut)
      val req = dut.io.from_issue_queues(0)(0)
      val resp = dut.io.to_exe_units(0)(0)
      val forwarded = BigInt("fedcba9876543210", 16)

      // The producer result enters Bypass1 first.
      write(dut, 0, 41, forwarded)
      dut.clock.step()
      dut.io.write_back.foreach(_.valid.poke(false.B))

      // Defer the consumer's RF read one cycle. At its t1 edge, Bypass1 has
      // expired but Bypass2 covers the simultaneous RF write/read boundary.
      resp.ready.poke(false.B)
      req.bits.prs1.poke(41.U)
      req.bits.prs2.poke(0.U)
      req.bits.prs1_bypass_level.poke(2.U)
      req.bits.prs1_producer_id.poke(0.U)
      req.bits.prs1_producer_rob_ptr.value.poke(10.U)
      req.bits.prs1_producer_rob_ptr.flag.poke(false.B)
      req.valid.poke(true.B)
      dut.clock.step()
      req.valid.poke(false.B)
      resp.valid.expect(true.B)
      resp.bits.prs1_data.expect(forwarded.U)

      dut.clock.step()
      resp.valid.expect(true.B)
      resp.bits.prs1_data.expect(forwarded.U)
      resp.ready.poke(true.B)
      dut.clock.step()
      resp.valid.expect(false.B)
    }
  }

  it should "filter younger results from both bypass levels during redirect" in {
    test(new DataPath) { dut =>
      init(dut)
      val req = dut.io.from_issue_queues(0)(0)
      val resp = dut.io.to_exe_units(0)(0)
      dut.io.arch_reg_read(0).addr.poke(42.U)

      write(dut, 0, 42, 0xfeed, rob = 5)
      dut.clock.step() // Result is in Bypass1.
      dut.io.write_back.foreach(_.valid.poke(false.B))
      // The RF read and write occur on the next same edge. Keep redirect
      // asserted through t1 so the newly visible Bypass2 source is filtered.
      redirect(dut, rob = 4)
      zero(req.bits)
      req.bits.rob_ptr.value.poke(3.U) // Older consumer survives this redirect.
      req.bits.prs1.poke(42.U)
      req.bits.prs1_bypass_level.poke(2.U)
      req.bits.prs1_producer_id.poke(0.U)
      req.bits.prs1_producer_rob_ptr.value.poke(5.U)
      req.bits.prs1_producer_rob_ptr.flag.poke(false.B)
      req.valid.poke(true.B)
      dut.clock.step()
      req.valid.poke(false.B)

      resp.valid.expect(true.B)
      resp.bits.prs1_data.expect(0.U)
    }
  }

  it should "reject a bypass result with a mismatched producer identity" in {
    test(new DataPath) { dut =>
      init(dut)
      val req = dut.io.from_issue_queues(0)(0)
      val resp = dut.io.to_exe_units(0)(0)
      dut.io.arch_reg_read(0).addr.poke(43.U)

      write(dut, 0, 43, 0xcafe, rob = 20)
      dut.clock.step() // Producer reaches Bypass1.
      dut.io.write_back.foreach(_.valid.poke(false.B))

      req.bits.prs1.poke(43.U)
      req.bits.prs2.poke(0.U)
      req.bits.prs1_bypass_level.poke(2.U)
      req.bits.prs1_producer_id.poke(0.U)
      req.bits.prs1_producer_rob_ptr.value.poke(19.U)
      req.bits.prs1_producer_rob_ptr.flag.poke(false.B)
      req.valid.poke(true.B)
      dut.clock.step() // Bypass2 has the same pdest but a different ROB identity.
      req.valid.poke(false.B)

      resp.valid.expect(true.B)
      resp.bits.prs1_data.expect(0.U)
    }
  }

  it should "preserve zero and write-port priority and discard pending writes on reset" in {
    test(new DataPath) { dut =>
      init(dut)
      dut.io.arch_reg_read(0).addr.poke(0.U)
      dut.io.arch_reg_read(1).addr.poke(14.U)
      val req = dut.io.from_issue_queues(0)(0)
      val resp = dut.io.to_exe_units(0)(0)
      req.bits.prs1.poke(14.U)
      req.bits.prs2.poke(0.U)
      req.valid.poke(true.B)
      write(dut, 0, 0, 0xffff)
      for (i <- 1 until dut.io.write_back.length) write(dut, i, 14, BigInt(0x100 + i))
      dut.clock.step()
      req.valid.poke(false.B)
      resp.valid.expect(true.B)
      resp.bits.prs1_data.expect((0x100 + dut.io.write_back.length - 1).U)
      dut.io.write_back.foreach(_.valid.poke(false.B))
      dut.clock.step(2)
      dut.io.arch_reg_read(0).data.expect(0.U)
      dut.io.arch_reg_read(1).data.expect((0x100 + dut.io.write_back.length - 1).U)

      write(dut, 0, 14, 0xbeef)
      dut.clock.step()
      dut.io.write_back.foreach(_.valid.poke(false.B))
      dut.reset.poke(true.B)
      dut.clock.step()
      dut.reset.poke(false.B)
      dut.clock.step(3)
      dut.io.arch_reg_read(1).data.expect(0.U)
    }
  }
}
