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
    case x if chisel3.reflect.DataMirror.directionOf(x) == ActualDirection.Output => ()
    case value: Bool => value.poke(false.B)
    case value: UInt => value.poke(0.U)
    case value: SInt => value.poke(0.S)
    case record: Record => record.elements.values.foreach(clear)
    case vector: Vec[_] => vector.foreach(clear)
  }

  private def init(dut: FTQ): Unit = {
    dut.io.to_bpu.update.ready.poke(true.B)
    clear(dut.io.from_bpu.s1.bits)
    clear(dut.io.from_bpu.s2.bits)
    clear(dut.io.from_ifu.bits)
    clear(dut.io.from_backend)
    dut.io.from_bpu.s1.valid.poke(false.B)
    dut.io.from_bpu.s2.valid.poke(false.B)
    dut.io.from_ifu.valid.poke(false.B)
    dut.io.to_ifu.req.ready.poke(true.B)
    dut.io.to_icache.req.ready.poke(true.B)
    dut.clock.step()
  }

  private def allocate(dut: FTQ, index: Int, flag: Boolean = false): Unit = {
    dut.io.from_bpu.s1.valid.poke(true.B)
    dut.io.from_bpu.s1.bits.stage1_pred.valid.poke(true.B)
    val prediction = dut.io.from_bpu.s1.bits.stage1_pred.bits
    prediction.ftq_ptr.value.poke(index.U)
    prediction.ftq_ptr.flag.poke(flag.B)
    prediction.pc.poke((BigInt("80000000", 16) + index * params.fetchBytes).U)
    dut.io.from_bpu.s1.ready.expect(true.B)
    dut.clock.step()
    dut.io.from_bpu.s1.valid.poke(false.B)
  }

  private def redirect(dut: FTQ, index: Int, slot: Int): Unit = {
    dut.io.from_backend.redirect.valid.poke(true.B)
    dut.io.from_backend.redirect.bits.ftq_ptr.value.poke(index.U)
    dut.io.from_backend.redirect.bits.cfi_idx.poke(slot.U)
    dut.io.from_backend.redirect.bits.target.poke(BigInt("80001000", 16).U)
    dut.clock.step()
    dut.io.from_backend.redirect.valid.poke(false.B)
    dut.clock.step(2)
  }

  private def commit(dut: FTQ, index: Int, slots: Seq[Int]): Unit = {
    for (group <- slots.grouped(params.commitWidth)) {
      for ((port, lane) <- dut.io.from_backend.commit.zipWithIndex) {
        port.valid.poke((lane < group.size).B)
        port.ftq_ptr.value.poke(index.U)
        if (lane < group.size) {
          port.pc.poke((BigInt("80000000", 16) + group(lane) * 2).U)
        }
      }
      dut.clock.step()
    }
    dut.io.from_backend.commit.foreach(_.valid.poke(false.B))
    dut.clock.step(2)
  }

  behavior of "FTQ retirement"

  it should "retain an uncommitted prefix after edge writeback and taken redirect" in {
    test(new FTQ).withAnnotations(Seq(VerilatorBackendAnnotation)) { dut =>
      init(dut); allocate(dut, 0)
      dut.io.from_ifu.valid.poke(true.B)
      for (slot <- 0 until 2) {
        dut.io.from_ifu.bits.inst_mask(slot).poke(true.B)
        dut.io.from_ifu.bits.ftq_offset(slot).poke(slot.U)
      }
      dut.io.from_ifu.bits.trailing_half.valid.poke(true.B)
      dut.clock.step()
      clear(dut.io.from_ifu.bits)
      dut.io.from_ifu.bits.inst_mask(0).poke(true.B)
      dut.io.from_ifu.bits.ftq_offset(0).poke(3.U)
      dut.clock.step()
      dut.io.from_ifu.valid.poke(false.B)
      redirect(dut, 0, 1)
      for (index <- 1 until params.ftqSize) allocate(dut, index)
      // No ROB commits have occurred. The second packet cannot retire the
      // still-pending prefix, even though redirect has discarded its tail.
      dut.clock.step(4)
      dut.io.from_bpu.s1.ready.expect(false.B)
      commit(dut, 0, Seq(0, 1))
      dut.io.from_bpu.s1.ready.expect(true.B)
    }
  }

  it should "train both committed CFIs with their retained stage metadata before reuse" in {
    test(new FTQ).withAnnotations(Seq(VerilatorBackendAnnotation)) { dut =>
      init(dut); allocate(dut, 0)
      dut.io.from_bpu.s2.valid.poke(true.B)
      dut.io.from_bpu.s2.bits.stage2_pred.valid.poke(true.B)
      dut.io.from_bpu.s2.bits.stage2_stage1_meta.poke(0x1234.U)
      dut.io.from_bpu.s2.bits.stage2_meta.poke(0x5678.U)
      dut.clock.step(); dut.io.from_bpu.s2.valid.poke(false.B)
      dut.io.from_ifu.valid.poke(true.B)
      for (slot <- Seq(0, 2)) {
        dut.io.from_ifu.bits.inst_mask(slot).poke(true.B)
        dut.io.from_ifu.bits.ftq_offset(slot).poke(slot.U)
      }
      dut.clock.step(); dut.io.from_ifu.valid.poke(false.B)
      for (index <- 1 until params.ftqSize) allocate(dut, index)
      for ((c, lane) <- dut.io.from_backend.commit.zipWithIndex) {
        c.valid.poke(true.B); c.pc.poke((BigInt("80000000", 16) + lane * 4).U)
        c.is_br.poke(true.B); c.resolved.poke(true.B); c.cfi_type.poke(CFI_BR)
        c.actual_taken.poke((lane == 1).B)
      }
      dut.io.to_bpu.commit_history.bits.branch_mask.expect(3.U)
      dut.io.to_bpu.commit_history.bits.taken_bits.expect(2.U)
      dut.clock.step(); dut.io.from_backend.commit.foreach(_.valid.poke(false.B))
      dut.io.from_bpu.s1.ready.expect(false.B)
      var observed = Seq.empty[Int]
      for (_ <- 0 until 7) {
        if (dut.io.to_bpu.update.valid.peek().litToBoolean) {
          val u = dut.io.to_bpu.update.bits
          observed :+= u.cfi_idx.bits.peek().litValue.toInt
          u.stage1_meta.expect(0x1234.U); u.stage2_meta.expect(0x5678.U)
          u.actual_taken.expect((observed.last == 2).B)
          dut.io.from_bpu.s1.ready.expect(false.B)
        }
        dut.clock.step()
      }
      assert(observed == Seq(0, 2), s"Lost or repeated CFI updates: $observed")
      dut.io.from_bpu.s1.ready.expect(true.B)
    }
  }

  it should "keep the last-slot branch allocated until it actually commits" in {
    test(new FTQ).withAnnotations(Seq(VerilatorBackendAnnotation)) { dut =>
      init(dut)
      allocate(dut, 0)
      // Only the last parcel owns an instruction; earlier parcels are empty.
      val last = params.bankWidth - 1
      dut.io.from_ifu.valid.poke(true.B)
      dut.io.from_ifu.bits.inst_mask(last).poke(true.B)
      dut.io.from_ifu.bits.ftq_offset(last).poke(last.U)
      dut.clock.step()
      dut.io.from_ifu.valid.poke(false.B)
      redirect(dut, 0, last)
      for (index <- 1 until params.ftqSize) allocate(dut, index)
      dut.io.from_bpu.s1.ready.expect(false.B)
      commit(dut, 0, Seq(last))
      dut.io.from_bpu.s1.ready.expect(true.B)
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
      dut.io.from_bpu.s1.ready.expect(false.B)
      commit(dut, 1, 0 until params.bankWidth)
      dut.io.from_bpu.s1.ready.expect(true.B)
    }
  }
  it should "retain complete training packets across backpressure and FTQ reuse" in {
    test(new FTQ).withAnnotations(Seq(VerilatorBackendAnnotation)) { dut =>
      init(dut)
      dut.io.to_bpu.update.ready.poke(false.B)
      val expected = scala.collection.mutable.ArrayBuffer.empty[(Int, BigInt, Int)]
      for (entry <- 0 until 3) {
        allocate(dut, entry)
        clear(dut.io.from_bpu.s2.bits)
        dut.io.from_bpu.s2.valid.poke(true.B)
        dut.io.from_bpu.s2.bits.stage2_pred.valid.poke(true.B)
        dut.io.from_bpu.s2.bits.stage2_pred.bits.ftq_ptr.value.poke(entry.U)
        dut.io.from_bpu.s2.bits.stage2_stage1_meta.poke((0x1200 + entry).U)
        dut.io.from_bpu.s2.bits.stage2_meta.poke((0x5600 + entry).U)
        dut.clock.step(); dut.io.from_bpu.s2.valid.poke(false.B)
        clear(dut.io.from_ifu.bits)
        dut.io.from_ifu.valid.poke(true.B)
        for (slot <- Seq(0, 2)) {
          dut.io.from_ifu.bits.inst_mask(slot).poke(true.B)
          dut.io.from_ifu.bits.ftq_ptr(slot).value.poke(entry.U)
          dut.io.from_ifu.bits.ftq_offset(slot).poke(slot.U)
        }
        var waited = 0
        while (!dut.io.from_ifu.ready.peek().litToBoolean && waited < 30) {
          // Queue saturation is exercised after the final writeback below.
          dut.clock.step(); waited += 1
        }
        assert(waited < 30)
        dut.clock.step(); dut.io.from_ifu.valid.poke(false.B)
        expected ++= Seq((entry, BigInt(0x1200 + entry), 0), (entry, BigInt(0x1200 + entry), 2))
      }
      for (entry <- 0 until 3) {
        for ((c, lane) <- dut.io.from_backend.commit.zipWithIndex) {
          c.valid.poke(true.B); c.ftq_ptr.value.poke(entry.U)
          c.pc.poke((BigInt("80000000", 16) + entry * params.fetchBytes + lane * 4).U)
          c.is_br.poke(true.B); c.resolved.poke(true.B); c.cfi_type.poke(CFI_BR)
          c.actual_taken.poke((lane == 1).B)
        }
        dut.clock.step(); dut.io.from_backend.commit.foreach(_.valid.poke(false.B))
        dut.clock.step(3)
      }
      // The oldest packets are buffered while their physical FTQ slot is
      // reused and its prediction metadata is overwritten by a new generation.
      allocate(dut, 3)
      allocate(dut, 0, flag = true)
      clear(dut.io.from_bpu.s2.bits)
      dut.io.from_bpu.s2.valid.poke(true.B)
      dut.io.from_bpu.s2.bits.stage2_pred.valid.poke(true.B)
      dut.io.from_bpu.s2.bits.stage2_pred.bits.ftq_ptr.flag.poke(true.B)
      dut.io.from_bpu.s2.bits.stage2_stage1_meta.poke(0xdead.U)
      dut.clock.step(); dut.io.from_bpu.s2.valid.poke(false.B)
      val held = dut.io.to_bpu.update.bits.stage1_meta.peek().litValue
      for (_ <- 0 until 8) {
        dut.io.to_bpu.update.valid.expect(true.B)
        assert(dut.io.to_bpu.update.bits.stage1_meta.peek().litValue == held)
        dut.clock.step()
      }
      dut.io.from_ifu.ready.expect(false.B)
      dut.io.to_bpu.update.ready.poke(true.B)
      val observed = scala.collection.mutable.ArrayBuffer.empty[(Int, BigInt, Int)]
      for (_ <- 0 until 30) {
        if (dut.io.to_bpu.update.valid.peek().litToBoolean) {
          val u = dut.io.to_bpu.update.bits
          val entry = u.ftq_ptr.value.peek().litValue.toInt
          val slot = u.cfi_idx.bits.peek().litValue.toInt
          u.stage2_meta.expect((0x5600 + entry).U)
          u.actual_taken.expect((slot == 2).B)
          observed += ((entry, u.stage1_meta.peek().litValue, slot))
        }
        dut.clock.step()
      }
      assert(observed == expected, s"training stream changed: $observed expected $expected")
      dut.io.from_ifu.ready.expect(true.B)
    }
  }

}
