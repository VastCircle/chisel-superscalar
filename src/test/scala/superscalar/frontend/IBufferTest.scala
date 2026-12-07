package superscalar.frontend

import chisel3._
import chiseltest._
import firrtl2.options.TargetDirAnnotation
import org.chipsalliance.cde.config.Parameters
import org.scalatest.flatspec.AnyFlatSpec
import superscalar.common._

class IBufferTest extends AnyFlatSpec with ChiselScalatestTester {
  implicit val p: Parameters = Parameters.empty.alterPartial {
    case SSCoreParamsKey => SSCoreParams()
  }

  private def init(dut: IBuffer): Unit = {
    dut.io.flush.poke(false.B)

    dut.io.in.valid.poke(false.B)
    dut.io.in.bits.valid_mask.poke(0.U)
    dut.io.in.bits.cross_page_ipf_fix.poke(false.B)
    dut.io.in.bits.flush.poke(false.B)
    for (i <- 0 until p(SSCoreParamsKey).fetchWidth) {
      dut.io.in.bits.ftq_ptr(i).flag.poke(false.B)
      dut.io.in.bits.ftq_ptr(i).value.poke(0.U)
      dut.io.in.bits.pc(i).poke(0.U)
      dut.io.in.bits.insts(i).poke(0.U)
      dut.io.in.bits.is_rvc(i).poke(false.B)
      dut.io.in.bits.ftq_offset(i).poke(i.U)
      dut.io.in.bits.pred_taken(i).poke(false.B)
      dut.io.in.bits.pred_target(i).poke(0.U)
      dut.io.in.bits.exception(i).poke(false.B)
      dut.io.in.bits.exception_cause(i).poke(0.U)
      dut.io.in.bits.exception_vaddr(i).poke(0.U)
      dut.io.in.bits.mmio(i).poke(false.B)
    }
    dut.io.out.ibuf.foreach(_.ready.poke(false.B))
  }

  private def pokePacket(dut: IBuffer, ftqPtr: Int, pc: BigInt, stride: Int = 4): Unit = {
    dut.io.in.valid.poke(true.B)
    dut.io.in.bits.valid_mask.poke("b1111".U)
    for (i <- 0 until p(SSCoreParamsKey).fetchWidth) {
      dut.io.in.bits.ftq_ptr(i).flag.poke(false.B)
      dut.io.in.bits.ftq_ptr(i).value.poke(ftqPtr.U)
      dut.io.in.bits.pc(i).poke((pc + i * stride).U)
      dut.io.in.bits.insts(i).poke((0x13 + i).U)
      dut.io.in.bits.is_rvc(i).poke(true.B)
      dut.io.in.bits.ftq_offset(i).poke(i.U)
    }
  }

  it should "preserve each slot's FTQ owner across a mixed edge packet" in {
    test(new IBuffer).withAnnotations(Seq(
      TargetDirAnnotation("build/ibuffer-early-bpu-20261111/unit/ibuffer-owner")
    )) { dut =>
      init(dut)
      dut.io.in.valid.poke(true.B)
      dut.io.in.bits.valid_mask.poke("b0011".U)

      dut.io.in.bits.ftq_ptr(0).flag.poke(false.B)
      dut.io.in.bits.ftq_ptr(0).value.poke(3.U)
      dut.io.in.bits.ftq_offset(0).poke(3.U)
      dut.io.in.bits.pc(0).poke(0x1006.U)
      dut.io.in.bits.insts(0).poke("h00000013".U)
      dut.io.in.bits.is_rvc(0).poke(false.B)

      dut.io.in.bits.ftq_ptr(1).flag.poke(false.B)
      dut.io.in.bits.ftq_ptr(1).value.poke(4.U)
      dut.io.in.bits.ftq_offset(1).poke(1.U)
      dut.io.in.bits.pc(1).poke(0x100a.U)
      dut.io.in.bits.insts(1).poke("h00000013".U)
      dut.io.in.bits.is_rvc(1).poke(false.B)

      dut.io.in.ready.expect(true.B)
      dut.clock.step()

      dut.io.in.valid.poke(false.B)
      dut.clock.step()
      dut.io.out.ibuf(0).valid.expect(true.B)
      dut.io.out.ibuf(0).bits.ftq_ptr.value.expect(3.U)
      dut.io.out.ibuf(0).bits.ftq_offset.expect(3.U)
      dut.io.out.ibuf(0).bits.pc.expect(0x1006.U)
      dut.io.out.ibuf(1).valid.expect(true.B)
      dut.io.out.ibuf(1).bits.ftq_ptr.value.expect(4.U)
      dut.io.out.ibuf(1).bits.ftq_offset.expect(1.U)
      dut.io.out.ibuf(1).bits.pc.expect(0x100a.U)
    }
  }

  it should "preserve every slot in a consecutive compressed packet" in {
    test(new IBuffer).withAnnotations(Seq(
      TargetDirAnnotation("build/ibuffer-early-bpu-20261111/unit/ibuffer-rvc")
    )) { dut =>
      init(dut)
      pokePacket(dut, ftqPtr = 2, pc = 0x80000000L, stride = 2)
      dut.io.in.ready.expect(true.B)
      dut.clock.step()

      dut.io.in.valid.poke(false.B)
      dut.clock.step()
      dut.io.out.ibuf(0).valid.expect(true.B)
      dut.io.out.ibuf(0).bits.pc.expect(0x80000000L.U)
      dut.io.out.ibuf(0).bits.is_rvc.expect(true.B)
      dut.io.out.ibuf(0).bits.ftq_offset.expect(0.U)
      dut.io.out.ibuf(1).valid.expect(true.B)
      dut.io.out.ibuf(1).bits.pc.expect(0x80000002L.U)
      dut.io.out.ibuf(1).bits.is_rvc.expect(true.B)
      dut.io.out.ibuf(1).bits.ftq_offset.expect(1.U)

      dut.clock.step()
      dut.io.out.ibuf(0).bits.pc.expect(0x80000000L.U)
      dut.io.out.ibuf(1).bits.pc.expect(0x80000002L.U)

      dut.io.out.ibuf.foreach(_.ready.poke(true.B))
      dut.clock.step()

      dut.io.out.ibuf(0).valid.expect(true.B)
      dut.io.out.ibuf(0).bits.pc.expect(0x80000004L.U)
      dut.io.out.ibuf(0).bits.ftq_offset.expect(2.U)
      dut.io.out.ibuf(1).valid.expect(true.B)
      dut.io.out.ibuf(1).bits.pc.expect(0x80000006L.U)
      dut.io.out.ibuf(1).bits.ftq_offset.expect(3.U)
    }
  }

  it should "flush both resident and stalled output instructions before accepting a new packet" in {
    test(new IBuffer).withAnnotations(Seq(
      TargetDirAnnotation("build/ibuffer-early-bpu-20261111/unit/ibuffer-flush")
    )) { dut =>
      init(dut)
      pokePacket(dut, ftqPtr = 3, pc = 0x1000)
      dut.clock.step()
      pokePacket(dut, ftqPtr = 4, pc = 0x2000)
      dut.clock.step()
      dut.io.out.ibuf(0).valid.expect(true.B)
      dut.io.count.expect(8.U)

      for (packetFlush <- Seq(false, true)) {
        dut.io.flush.poke((!packetFlush).B)
        dut.io.in.bits.flush.poke(packetFlush.B)
        dut.io.in.ready.expect(false.B)
        dut.io.out.ibuf.foreach(_.valid.expect(false.B))
        dut.clock.step()
        dut.io.flush.poke(false.B)
        dut.io.in.bits.flush.poke(false.B)
        dut.io.in.valid.poke(false.B)
        dut.io.count.expect(0.U)
        dut.io.empty.expect(true.B)
        dut.io.in.ready.expect(true.B)
        pokePacket(dut, ftqPtr = 5, pc = 0x3000)
        dut.clock.step(2)
      }
    }
  }

  it should "reserve a complete packet when generating registered ready" in {
    val testParams = p.alterPartial {
      case SSCoreParamsKey => p(SSCoreParamsKey).copy(ibufferSize = 8)
    }
    test(new IBuffer()(testParams)).withAnnotations(Seq(
      TargetDirAnnotation("build/ibuffer-early-bpu-20261111/unit/ibuffer-capacity")
    )) { dut =>
      init(dut)
      pokePacket(dut, ftqPtr = 0, pc = 0x1000)
      dut.io.in.ready.expect(true.B)
      dut.clock.step()
      pokePacket(dut, ftqPtr = 1, pc = 0x2000)
      dut.io.in.ready.expect(true.B)
      dut.clock.step()

      // Two free resident slots can fit a short packet, but ready reserves
      // the worst-case four slots and is independent of the current mask.
      dut.io.in.bits.valid_mask.poke(1.U)
      dut.io.in.ready.expect(false.B)
      dut.clock.step(2)
      dut.io.count.expect(8.U)
      dut.io.in.valid.poke(false.B)
      dut.io.out.ibuf.foreach(_.ready.poke(true.B))
      dut.clock.step()
      dut.io.in.ready.expect(true.B)
    }
  }

  it should "match a FIFO model through sparse packets, stalls, flushes and pointer wraps" in {
    val params = p(SSCoreParamsKey).copy(ibufferSize = 8)
    val testParams = p.alterPartial { case SSCoreParamsKey => params }
    test(new IBuffer()(testParams)).withAnnotations(Seq(
      TargetDirAnnotation("build/ibuffer-early-bpu-20261111/unit/ibuffer-random")
    )) { dut =>
      init(dut)
      val random = new scala.util.Random(0x1b0f)
      case class Entry(id: Int, owner: Int, lane: Int)
      var resident = Vector.empty[Entry]
      var output = Vector.empty[Entry]
      var pending = Option.empty[(Vector[Entry], Int)]
      var allowEnq = true
      var nextOwner = 0
      var nextId = 1
      var blockedPackets = 0
      var sparsePackets = 0
      var wrappedOwners = 0
      var acceptedEntries = 0

      def pokeEntry(lane: Int, entry: Entry): Unit = {
        dut.io.in.bits.ftq_ptr(lane).flag.poke(((entry.owner / params.ftqSize) % 2 != 0).B)
        dut.io.in.bits.ftq_ptr(lane).value.poke((entry.owner % params.ftqSize).U)
        dut.io.in.bits.ftq_offset(lane).poke(entry.lane.U)
        dut.io.in.bits.insts(lane).poke((0x10000000L + entry.id).U)
        dut.io.in.bits.pc(lane).poke((0x80000000L + entry.id * 2).U)
        dut.io.in.bits.is_rvc(lane).poke((entry.id % 2 == 0).B)
        dut.io.in.bits.pred_taken(lane).poke((entry.id % 3 == 0).B)
        dut.io.in.bits.pred_target(lane).poke((0x90000000L + entry.id * 4).U)
        dut.io.in.bits.exception(lane).poke((entry.id % 7 == 0).B)
        dut.io.in.bits.exception_cause(lane).poke((entry.id % 16).U)
        dut.io.in.bits.exception_vaddr(lane).poke((0xa0000000L + entry.id * 8).U)
        dut.io.in.bits.mmio(lane).poke((entry.id % 5 == 0).B)
      }

      def expectEntry(lane: Int, entry: Entry): Unit = {
        val bits = dut.io.out.ibuf(lane).bits
        bits.valid.expect(true.B)
        bits.ftq_ptr.flag.expect(((entry.owner / params.ftqSize) % 2 != 0).B)
        bits.ftq_ptr.value.expect((entry.owner % params.ftqSize).U)
        bits.ftq_offset.expect(entry.lane.U)
        bits.inst.expect((0x10000000L + entry.id).U)
        bits.pc.expect((0x80000000L + entry.id * 2).U)
        bits.is_rvc.expect((entry.id % 2 == 0).B)
        bits.pred_taken.expect((entry.id % 3 == 0).B)
        bits.pred_target.expect((0x90000000L + entry.id * 4).U)
        bits.exception.expect((entry.id % 7 == 0).B)
        bits.exception_cause.expect((entry.id % 16).U)
        bits.exception_vaddr.expect((0xa0000000L + entry.id * 8).U)
        bits.mmio.expect((entry.id % 5 == 0).B)
      }

      for (cycle <- 0 until 700) {
        val draining = cycle >= 660
        val globalFlush = !draining && cycle % 137 == 136
        if (!draining && pending.isEmpty && random.nextInt(5) != 0) {
          pending = Some(Vector.tabulate(params.fetchWidth)(i => Entry(nextId + i, nextOwner, i)) ->
            random.nextInt(1 << params.fetchWidth))
          nextId += params.fetchWidth
          nextOwner += 1
        }
        val ready = draining || random.nextInt(3) == 0
        val inputValid = pending.nonEmpty
        val mask = pending.map(_._2).getOrElse(0)
        val incoming = pending.toVector.flatMap { case (entries, validMask) =>
          entries.filter(entry => (validMask & (1 << entry.lane)) != 0)
        }
        dut.io.flush.poke(globalFlush.B)
        dut.io.in.valid.poke(inputValid.B)
        dut.io.in.bits.valid_mask.poke(mask.U)
        dut.io.out.ibuf.foreach(_.ready.poke(ready.B))
        pending.foreach { case (entries, _) =>
          entries.zipWithIndex.foreach { case (entry, lane) => pokeEntry(lane, entry) }
        }

        // Model ordered transactions, without physical slots or ring pointers.
        val visible = if (globalFlush) Vector.empty else output
        val canAccept = allowEnq && !globalFlush
        val canReplace = visible.isEmpty || ready
        withClue(s"cycle $cycle: ") {
          dut.io.in.ready.expect(canAccept.B)
          dut.io.full.expect((resident.size == params.ibufferSize).B)
          dut.io.empty.expect((resident.isEmpty && visible.isEmpty).B)
          dut.io.count.expect((resident.size + visible.size).U)
          for (lane <- 0 until params.decodeWidth) {
            dut.io.out.ibuf(lane).valid.expect((lane < visible.size).B)
            if (lane < visible.size) expectEntry(lane, visible(lane))
          }
        }
        if (inputValid && !canAccept) blockedPackets += 1
        if (inputValid && canAccept && incoming.nonEmpty && incoming.size < params.fetchWidth) sparsePackets += 1
        if (inputValid && canAccept && incoming.exists(_.owner >= params.ftqSize)) wrappedOwners += 1

        if (globalFlush) {
          resident = Vector.empty
          output = Vector.empty
          pending = None
          allowEnq = true
        } else {
          output = if (canReplace) resident.take(params.decodeWidth) else visible
          resident = (if (canReplace) resident.drop(params.decodeWidth) else resident) ++
            (if (inputValid && canAccept) incoming else Vector.empty)
          allowEnq = resident.size <= params.ibufferSize - params.fetchWidth
          if (inputValid && canAccept) {
            acceptedEntries += incoming.size
            pending = None
          }
        }
        dut.clock.step()
      }
      dut.io.empty.expect(true.B)
      assert(blockedPackets > 0 && sparsePackets > 0 && wrappedOwners > 0)
      assert(acceptedEntries > 10 * params.ibufferSize)
    }
  }
}
