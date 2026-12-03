package superscalar.frontend

import chisel3._
import chiseltest._
import org.chipsalliance.cde.config.Parameters
import org.scalatest.flatspec.AnyFlatSpec
import superscalar.common._

class FTQRetirementTest extends AnyFlatSpec with ChiselScalatestTester {
  private val params = SSCoreParams(enableDifftest = false, ftqSize = 4)
  implicit val p: Parameters = Parameters.empty.alterPartial {
    case SSCoreParamsKey => params
  }

  private def clear(data: Data): Unit = data match {
    case value: Bool => value.poke(false.B)
    case value: UInt => value.poke(0.U)
    case value: SInt => value.poke(0.S)
    case record: Record => record.elements.values.foreach(clear)
    case vector: Vec[_] => vector.foreach(clear)
  }

  private def init(dut: FTQ): Unit = {
    clear(dut.io.fromBpu.s1.bits)
    clear(dut.io.fromBpu.s2.bits)
    clear(dut.io.fromIfu.bits)
    clear(dut.io.fromBackend)
    dut.io.fromBpu.s1.valid.poke(false.B)
    dut.io.fromBpu.s2.valid.poke(false.B)
    dut.io.fromIfu.valid.poke(false.B)
    dut.io.toIfu.req.ready.poke(true.B)
    dut.io.toIcache.req.ready.poke(true.B)
    dut.clock.step()
  }

  private def allocate(dut: FTQ, index: Int, flag: Boolean = false): Unit = {
    dut.io.fromBpu.s1.valid.poke(true.B)
    dut.io.fromBpu.s1.bits.stage1Pred.valid.poke(true.B)
    val prediction = dut.io.fromBpu.s1.bits.stage1Pred.bits
    prediction.ftqPtr.value.poke(index.U)
    prediction.ftqPtr.flag.poke(flag.B)
    prediction.pc.poke((BigInt("80000000", 16) + index * params.fetchBytes).U)
    dut.io.fromBpu.s1.ready.expect(true.B)
    dut.clock.step()
    dut.io.fromBpu.s1.valid.poke(false.B)
  }

  private def redirect(dut: FTQ, index: Int, slot: Int): Unit = {
    dut.io.fromBackend.redirect.valid.poke(true.B)
    dut.io.fromBackend.redirect.bits.ftqPtr.value.poke(index.U)
    dut.io.fromBackend.redirect.bits.cfi_idx.poke(slot.U)
    dut.io.fromBackend.redirect.bits.target.poke(BigInt("80001000", 16).U)
    dut.clock.step()
    dut.io.fromBackend.redirect.valid.poke(false.B)
    dut.clock.step(2)
  }

  private def commit(dut: FTQ, index: Int, slots: Seq[Int]): Unit = {
    for (group <- slots.grouped(params.commitWidth)) {
      for ((port, lane) <- dut.io.fromBackend.commit.zipWithIndex) {
        port.valid.poke((lane < group.size).B)
        port.ftqPtr.value.poke(index.U)
        if (lane < group.size) {
          port.pc.poke((BigInt("80000000", 16) + group(lane) * 2).U)
        }
      }
      dut.clock.step()
    }
    dut.io.fromBackend.commit.foreach(_.valid.poke(false.B))
    dut.clock.step(2)
  }

  behavior of "FTQ retirement"

  it should "retain an uncommitted prefix after edge writeback and taken redirect" in {
    test(new FTQ).withAnnotations(Seq(VerilatorBackendAnnotation)) { dut =>
      init(dut); allocate(dut, 0)
      dut.io.fromIfu.valid.poke(true.B)
      for (slot <- 0 until 2) {
        dut.io.fromIfu.bits.inst_mask(slot).poke(true.B)
        dut.io.fromIfu.bits.ftqOffset(slot).poke(slot.U)
      }
      dut.io.fromIfu.bits.trailingHalf.valid.poke(true.B)
      dut.clock.step()
      clear(dut.io.fromIfu.bits)
      dut.io.fromIfu.bits.inst_mask(0).poke(true.B)
      dut.io.fromIfu.bits.ftqOffset(0).poke(3.U)
      dut.clock.step()
      dut.io.fromIfu.valid.poke(false.B)
      redirect(dut, 0, 1)
      for (index <- 1 until params.ftqSize) allocate(dut, index)
      // No ROB commits have occurred. The second packet cannot retire the
      // still-pending prefix, even though redirect has discarded its tail.
      dut.clock.step(4)
      dut.io.fromBpu.s1.ready.expect(false.B)
      commit(dut, 0, Seq(0, 1))
      dut.io.fromBpu.s1.ready.expect(true.B)
    }
  }

  it should "train both committed CFIs with their retained stage metadata before reuse" in {
    test(new FTQ).withAnnotations(Seq(VerilatorBackendAnnotation)) { dut =>
      init(dut); allocate(dut, 0)
      dut.io.fromBpu.s2.valid.poke(true.B)
      dut.io.fromBpu.s2.bits.stage2Pred.valid.poke(true.B)
      dut.io.fromBpu.s2.bits.stage2Stage1Meta.poke(0x1234.U)
      dut.io.fromBpu.s2.bits.stage2Meta.poke(0x5678.U)
      dut.clock.step(); dut.io.fromBpu.s2.valid.poke(false.B)
      dut.io.fromIfu.valid.poke(true.B)
      for (slot <- Seq(0, 2)) {
        dut.io.fromIfu.bits.inst_mask(slot).poke(true.B)
        dut.io.fromIfu.bits.ftqOffset(slot).poke(slot.U)
      }
      dut.clock.step(); dut.io.fromIfu.valid.poke(false.B)
      for (index <- 1 until params.ftqSize) allocate(dut, index)
      for ((c, lane) <- dut.io.fromBackend.commit.zipWithIndex) {
        c.valid.poke(true.B); c.pc.poke((BigInt("80000000", 16) + lane * 4).U)
        c.is_br.poke(true.B); c.resolved.poke(true.B); c.cfi_type.poke(CFI_BR)
        c.actual_taken.poke((lane == 1).B)
      }
      dut.io.toBpu.commitHistory.bits.branchMask.expect(3.U)
      dut.io.toBpu.commitHistory.bits.takenBits.expect(2.U)
      dut.clock.step(); dut.io.fromBackend.commit.foreach(_.valid.poke(false.B))
      dut.io.fromBpu.s1.ready.expect(false.B)
      var observed = Seq.empty[Int]
      for (_ <- 0 until 7) {
        if (dut.io.toBpu.update.valid.peek().litToBoolean) {
          val u = dut.io.toBpu.update.bits
          observed :+= u.cfi_idx.bits.peek().litValue.toInt
          u.stage1Meta.expect(0x1234.U); u.stage2Meta.expect(0x5678.U)
          u.actualTaken.expect((observed.last == 2).B)
          dut.io.fromBpu.s1.ready.expect(false.B)
        }
        dut.clock.step()
      }
      assert(observed == Seq(0, 2), s"Lost or repeated CFI updates: $observed")
      dut.io.fromBpu.s1.ready.expect(true.B)
    }
  }

  it should "keep the last-slot branch allocated until it actually commits" in {
    test(new FTQ).withAnnotations(Seq(VerilatorBackendAnnotation)) { dut =>
      init(dut)
      allocate(dut, 0)
      // Only the last parcel owns an instruction; earlier parcels are empty.
      val last = params.bankWidth - 1
      dut.io.fromIfu.valid.poke(true.B)
      dut.io.fromIfu.bits.inst_mask(last).poke(true.B)
      dut.io.fromIfu.bits.ftqOffset(last).poke(last.U)
      dut.clock.step()
      dut.io.fromIfu.valid.poke(false.B)
      redirect(dut, 0, last)
      for (index <- 1 until params.ftqSize) allocate(dut, index)
      dut.io.fromBpu.s1.ready.expect(false.B)
      commit(dut, 0, Seq(last))
      dut.io.fromBpu.s1.ready.expect(true.B)
    }
  }

  it should "ignore completed entries discarded by an older redirect" in {
    test(new FTQ).withAnnotations(Seq(VerilatorBackendAnnotation)) { dut =>
      init(dut)
      allocate(dut, 0)
      allocate(dut, 1)
      // A speculative redirect completes the younger entry's discarded slots.
      redirect(dut, 1, 0)
      commit(dut, 1, Seq(0))
      // An older redirect discards entry 1, leaving its old bitmap behind.
      redirect(dut, 0, 0)
      commit(dut, 0, Seq(0))
      dut.clock.step(3)
      // Refilling the empty queue must not retire a new entry using that bitmap.
      for (offset <- 0 until params.ftqSize) {
        val pointer = offset + 1
        allocate(dut, pointer % params.ftqSize, pointer >= params.ftqSize)
      }
      dut.io.fromBpu.s1.ready.expect(false.B)
      commit(dut, 1, 0 until params.bankWidth)
      dut.io.fromBpu.s1.ready.expect(true.B)
    }
  }
}
