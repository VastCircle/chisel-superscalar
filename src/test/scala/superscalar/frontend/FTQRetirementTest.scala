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

  it should "keep the last-slot branch allocated until it actually commits" in {
    test(new FTQ) { dut =>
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
    test(new FTQ) { dut =>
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
