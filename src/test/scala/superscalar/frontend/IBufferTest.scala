package superscalar.frontend

import chisel3._
import chiseltest._
import org.chipsalliance.cde.config.Parameters
import org.scalatest.flatspec.AnyFlatSpec
import superscalar.common._

class IBufferTest extends AnyFlatSpec with ChiselScalatestTester {
  implicit val p: Parameters = Parameters.empty.alterPartial {
    case SSCoreParamsKey => SSCoreParams()
  }

  private def init(dut: IBuffer): Unit = {
    dut.io.flush.poke(false.B)
    dut.io.flushFromBpu.s2.valid.poke(false.B)
    dut.io.flushFromBpu.s2.bits.flag.poke(false.B)
    dut.io.flushFromBpu.s2.bits.value.poke(0.U)
    dut.io.flushFromBpu.s3.valid.poke(false.B)
    dut.io.flushFromBpu.s3.bits.flag.poke(false.B)
    dut.io.flushFromBpu.s3.bits.value.poke(0.U)

    dut.io.in.valid.poke(false.B)
    dut.io.in.bits.validMask.poke(0.U)
    dut.io.in.bits.crossPageIPFFix.poke(false.B)
    dut.io.in.bits.flush.poke(false.B)
    for (i <- 0 until p(SSCoreParamsKey).fetchWidth) {
      dut.io.in.bits.ftqPtr(i).flag.poke(false.B)
      dut.io.in.bits.ftqPtr(i).value.poke(0.U)
      dut.io.in.bits.pc(i).poke(0.U)
      dut.io.in.bits.insts(i).poke(0.U)
      dut.io.in.bits.isRVC(i).poke(false.B)
      dut.io.in.bits.ftqOffset(i).poke(i.U)
      dut.io.in.bits.predTaken(i).poke(false.B)
      dut.io.in.bits.predTarget(i).poke(0.U)
      dut.io.in.bits.exception(i).poke(false.B)
      dut.io.in.bits.exceptionCause(i).poke(0.U)
      dut.io.in.bits.exceptionVaddr(i).poke(0.U)
      dut.io.in.bits.mmio(i).poke(false.B)
    }
    dut.io.out.ibuf.foreach(_.ready.poke(false.B))
  }

  private def pokePacket(dut: IBuffer, ftqPtr: Int, pc: BigInt, stride: Int = 4): Unit = {
    dut.io.in.valid.poke(true.B)
    dut.io.in.bits.validMask.poke("b1111".U)
    for (i <- 0 until p(SSCoreParamsKey).fetchWidth) {
      dut.io.in.bits.ftqPtr(i).flag.poke(false.B)
      dut.io.in.bits.ftqPtr(i).value.poke(ftqPtr.U)
      dut.io.in.bits.pc(i).poke((pc + i * stride).U)
      dut.io.in.bits.insts(i).poke((0x13 + i).U)
      dut.io.in.bits.isRVC(i).poke(true.B)
      dut.io.in.bits.ftqOffset(i).poke(i.U)
    }
  }

  it should "preserve each slot's FTQ owner across a mixed edge packet" in {
    test(new IBuffer) { dut =>
      init(dut)
      dut.io.in.valid.poke(true.B)
      dut.io.in.bits.validMask.poke("b0011".U)

      dut.io.in.bits.ftqPtr(0).flag.poke(false.B)
      dut.io.in.bits.ftqPtr(0).value.poke(3.U)
      dut.io.in.bits.ftqOffset(0).poke(3.U)
      dut.io.in.bits.pc(0).poke(0x1006.U)
      dut.io.in.bits.insts(0).poke("h00000013".U)
      dut.io.in.bits.isRVC(0).poke(false.B)

      dut.io.in.bits.ftqPtr(1).flag.poke(false.B)
      dut.io.in.bits.ftqPtr(1).value.poke(4.U)
      dut.io.in.bits.ftqOffset(1).poke(1.U)
      dut.io.in.bits.pc(1).poke(0x100a.U)
      dut.io.in.bits.insts(1).poke("h00000013".U)
      dut.io.in.bits.isRVC(1).poke(false.B)

      dut.io.in.ready.expect(true.B)
      dut.clock.step()

      dut.io.in.valid.poke(false.B)
      dut.clock.step()
      dut.io.out.ibuf(0).valid.expect(true.B)
      dut.io.out.ibuf(0).bits.ftqPtr.value.expect(3.U)
      dut.io.out.ibuf(0).bits.ftqOffset.expect(3.U)
      dut.io.out.ibuf(0).bits.pc.expect(0x1006.U)
      dut.io.out.ibuf(1).valid.expect(true.B)
      dut.io.out.ibuf(1).bits.ftqPtr.value.expect(4.U)
      dut.io.out.ibuf(1).bits.ftqOffset.expect(1.U)
      dut.io.out.ibuf(1).bits.pc.expect(0x100a.U)
    }
  }

  it should "preserve every slot in a consecutive compressed packet" in {
    test(new IBuffer) { dut =>
      init(dut)
      pokePacket(dut, ftqPtr = 2, pc = 0x80000000L, stride = 2)
      dut.io.in.ready.expect(true.B)
      dut.clock.step()

      dut.io.in.valid.poke(false.B)
      dut.clock.step()
      dut.io.out.ibuf(0).valid.expect(true.B)
      dut.io.out.ibuf(0).bits.pc.expect(0x80000000L.U)
      dut.io.out.ibuf(0).bits.isRVC.expect(true.B)
      dut.io.out.ibuf(0).bits.ftqOffset.expect(0.U)
      dut.io.out.ibuf(1).valid.expect(true.B)
      dut.io.out.ibuf(1).bits.pc.expect(0x80000002L.U)
      dut.io.out.ibuf(1).bits.isRVC.expect(true.B)
      dut.io.out.ibuf(1).bits.ftqOffset.expect(1.U)

      dut.clock.step()
      dut.io.out.ibuf(0).bits.pc.expect(0x80000000L.U)
      dut.io.out.ibuf(1).bits.pc.expect(0x80000002L.U)

      dut.io.out.ibuf.foreach(_.ready.poke(true.B))
      dut.clock.step()

      dut.io.out.ibuf(0).valid.expect(true.B)
      dut.io.out.ibuf(0).bits.pc.expect(0x80000004L.U)
      dut.io.out.ibuf(0).bits.ftqOffset.expect(2.U)
      dut.io.out.ibuf(1).valid.expect(true.B)
      dut.io.out.ibuf(1).bits.pc.expect(0x80000006L.U)
      dut.io.out.ibuf(1).bits.ftqOffset.expect(3.U)
    }
  }

  "IBuffer" should "truncate only the S2-killed FTQ suffix" in {
    test(new IBuffer) { dut =>
      init(dut)
      pokePacket(dut, ftqPtr = 3, pc = 0x1000)
      dut.io.in.ready.expect(true.B)
      dut.clock.step()

      pokePacket(dut, ftqPtr = 4, pc = 0x2000)
      dut.io.in.ready.expect(true.B)
      dut.clock.step()

      // The older ptr-3 packet remains visible. The resident ptr-4 suffix
      // and an incoming ptr-4 replay are both killed in this cycle.
      pokePacket(dut, ftqPtr = 4, pc = 0x2000)
      dut.io.flushFromBpu.s2.valid.poke(true.B)
      dut.io.flushFromBpu.s2.bits.value.poke(4.U)
      dut.io.out.ibuf.foreach(_.ready.poke(true.B))
      dut.io.in.ready.expect(true.B)
      dut.io.out.ibuf(0).valid.expect(true.B)
      dut.io.out.ibuf(0).bits.ftqPtr.value.expect(3.U)
      dut.io.out.ibuf(0).bits.pc.expect(0x1000.U)
      dut.io.out.ibuf(1).valid.expect(true.B)
      dut.io.out.ibuf(1).bits.ftqPtr.value.expect(3.U)
      dut.io.out.ibuf(1).bits.pc.expect(0x1004.U)
      dut.clock.step()

      dut.io.flushFromBpu.s2.valid.poke(false.B)
      dut.io.in.valid.poke(false.B)
      dut.io.count.expect(2.U)
      dut.io.out.ibuf(0).valid.expect(true.B)
      dut.io.out.ibuf(0).bits.ftqPtr.value.expect(3.U)
      dut.io.out.ibuf(0).bits.pc.expect(0x1008.U)
      dut.io.out.ibuf(1).valid.expect(true.B)
      dut.io.out.ibuf(1).bits.ftqPtr.value.expect(3.U)
      dut.io.out.ibuf(1).bits.pc.expect(0x100c.U)
      dut.clock.step()

      dut.io.empty.expect(true.B)
      dut.io.out.ibuf.foreach(_.valid.expect(false.B))
    }
  }

  it should "kill redirected instructions already held in the output register" in {
    test(new IBuffer) { dut =>
      init(dut)
      pokePacket(dut, ftqPtr = 5, pc = 0x5000)
      dut.clock.step()

      dut.io.in.valid.poke(false.B)
      dut.clock.step()
      dut.io.out.ibuf(0).valid.expect(true.B)
      dut.io.out.ibuf(0).bits.ftqPtr.value.expect(5.U)

      dut.io.flushFromBpu.s2.valid.poke(true.B)
      dut.io.flushFromBpu.s2.bits.value.poke(5.U)
      dut.io.out.ibuf.foreach(_.valid.expect(false.B))
      dut.clock.step()

      dut.io.flushFromBpu.s2.valid.poke(false.B)
      dut.io.count.expect(0.U)
      dut.io.empty.expect(true.B)
    }
  }

  it should "truncate the correct killed suffix when the resident queue wraps" in {
    test(new IBuffer) { dut =>
      init(dut)

      for (packet <- 0 until 8) {
        pokePacket(dut, ftqPtr = packet, pc = BigInt(0x1000 + packet * 0x100))
        dut.io.in.ready.expect(true.B)
        dut.clock.step()
      }

      pokeDefaultInput(dut)
      dut.io.out.ibuf.foreach(_.ready.poke(true.B))
      // Six two-wide transfers consume 12 of the 32 queued instructions.
      for (_ <- 0 until 6) dut.clock.step()
      dut.io.count.expect(20.U)

      dut.io.out.ibuf.foreach(_.ready.poke(false.B))
      for (packet <- 8 until 11) {
        pokePacket(dut, ftqPtr = packet, pc = BigInt(0x1000 + packet * 0x100))
        dut.io.in.ready.expect(true.B)
        dut.clock.step()
      }
      dut.io.count.expect(32.U)

      pokeDefaultInput(dut)
      dut.io.out.ibuf.foreach(_.ready.poke(false.B))
      dut.io.flushFromBpu.s2.valid.poke(true.B)
      dut.io.flushFromBpu.s2.bits.flag.poke(false.B)
      dut.io.flushFromBpu.s2.bits.value.poke(7.U)
      dut.clock.step()

      dut.io.flushFromBpu.s2.valid.poke(false.B)
      dut.io.count.expect(16.U)
      dut.io.out.ibuf(0).valid.expect(true.B)
      dut.io.out.ibuf(0).bits.ftqPtr.value.expect(3.U)
      dut.io.out.ibuf(0).bits.pc.expect(0x1300.U)
      dut.io.out.ibuf(1).valid.expect(true.B)
      dut.io.out.ibuf(1).bits.ftqPtr.value.expect(3.U)
      dut.io.out.ibuf(1).bits.pc.expect(0x1304.U)
    }
  }

  private def pokeDefaultInput(dut: IBuffer): Unit = {
    dut.io.in.valid.poke(false.B)
    dut.io.in.bits.validMask.poke(0.U)
  }

  it should "compact surviving input lanes into space reclaimed by an indexed flush" in {
    test(new IBuffer) { dut =>
      init(dut)
      pokePacket(dut, ftqPtr = 3, pc = 0x1000)
      dut.clock.step()
      pokePacket(dut, ftqPtr = 4, pc = 0x2000)
      dut.clock.step()

      // Keep the older output stalled and overwrite only the killed suffix.
      // Lane 1 is a hole; lane 2 is killed, leaving lanes 0 and 3 to compact.
      pokePacket(dut, ftqPtr = 3, pc = 0x3000)
      dut.io.in.bits.validMask.poke("b1101".U)
      dut.io.in.bits.ftqPtr(2).value.poke(4.U)
      dut.io.flushFromBpu.s2.valid.poke(true.B)
      dut.io.flushFromBpu.s2.bits.value.poke(4.U)
      dut.io.in.ready.expect(true.B)
      dut.clock.step()

      dut.io.flushFromBpu.s2.valid.poke(false.B)
      pokeDefaultInput(dut)
      dut.io.count.expect(6.U)
      dut.io.out.ibuf.foreach(_.ready.poke(true.B))
      for (pcs <- Seq(Seq(0x1000, 0x1004), Seq(0x1008, 0x100c), Seq(0x3000, 0x300c))) {
        for (lane <- pcs.indices) {
          dut.io.out.ibuf(lane).valid.expect(true.B)
          dut.io.out.ibuf(lane).bits.pc.expect(pcs(lane).U)
          dut.io.out.ibuf(lane).bits.ftqPtr.value.expect(3.U)
        }
        dut.clock.step()
      }
      dut.io.empty.expect(true.B)
    }
  }

  it should "match a FIFO model through sparse packets, stalls and overlapping BPU flushes" in {
    val params = p(SSCoreParamsKey).copy(IbufferSize = 8)
    val testParams = p.alterPartial { case SSCoreParamsKey => params }
    test(new IBuffer()(testParams)) { dut =>
      init(dut)
      val random = new scala.util.Random(0x1b0f)
      case class Entry(id: Int, owner: Int, lane: Int)
      var resident = Vector.empty[Entry]
      var output = Vector.empty[Entry]
      var nextOwner = 0
      var nextId = 1
      var blockedPackets = 0
      var sparsePackets = 0
      var indexedFlushes = 0
      var simultaneousFlushes = 0
      var wrappedOwners = 0

      def pokeEntry(lane: Int, entry: Entry): Unit = {
        dut.io.in.bits.ftqPtr(lane).flag.poke(((entry.owner / params.ftqSize) % 2 != 0).B)
        dut.io.in.bits.ftqPtr(lane).value.poke((entry.owner % params.ftqSize).U)
        dut.io.in.bits.ftqOffset(lane).poke(entry.lane.U)
        dut.io.in.bits.insts(lane).poke((0x10000000L + entry.id).U)
        dut.io.in.bits.pc(lane).poke((0x80000000L + entry.id * 2).U)
        dut.io.in.bits.isRVC(lane).poke((entry.id % 2 == 0).B)
        dut.io.in.bits.predTaken(lane).poke((entry.id % 3 == 0).B)
        dut.io.in.bits.predTarget(lane).poke((0x90000000L + entry.id * 4).U)
        dut.io.in.bits.exception(lane).poke((entry.id % 7 == 0).B)
        dut.io.in.bits.exceptionCause(lane).poke((entry.id % 16).U)
        dut.io.in.bits.exceptionVaddr(lane).poke((0xa0000000L + entry.id * 8).U)
        dut.io.in.bits.mmio(lane).poke((entry.id % 5 == 0).B)
      }

      def expectEntry(lane: Int, entry: Entry): Unit = {
        val bits = dut.io.out.ibuf(lane).bits
        bits.valid.expect(true.B)
        bits.ftqPtr.flag.expect(((entry.owner / params.ftqSize) % 2 != 0).B)
        bits.ftqPtr.value.expect((entry.owner % params.ftqSize).U)
        bits.ftqOffset.expect(entry.lane.U)
        bits.inst.expect((0x10000000L + entry.id).U)
        bits.pc.expect((0x80000000L + entry.id * 2).U)
        bits.isRVC.expect((entry.id % 2 == 0).B)
        bits.predTaken.expect((entry.id % 3 == 0).B)
        bits.predTarget.expect((0x90000000L + entry.id * 4).U)
        bits.exception.expect((entry.id % 7 == 0).B)
        bits.exceptionCause.expect((entry.id % 16).U)
        bits.exceptionVaddr.expect((0xa0000000L + entry.id * 8).U)
        bits.mmio.expect((entry.id % 5 == 0).B)
      }

      for (cycle <- 0 until 700) {
        val draining = cycle >= 680
        val allOwners = (output ++ resident).map(_.owner).distinct
        val s2 = if (!draining && allOwners.nonEmpty && random.nextInt(9) == 0)
          Some(allOwners(random.nextInt(allOwners.size))) else None
        val s3 = if (!draining && allOwners.nonEmpty && random.nextInt(11) == 0)
          Some(allOwners(random.nextInt(allOwners.size))) else None
        val cut = (s2.toSeq ++ s3.toSeq).reduceOption(_ min _)
        val globalFlush = !draining && cycle % 137 == 136
        val inputValid = !draining && random.nextInt(5) != 0
        val mask = if (draining) 0 else random.nextInt(1 << params.fetchWidth)
        val ready = draining || random.nextInt(3) == 0
        val packet = Vector.tabulate(params.fetchWidth)(i => Entry(nextId + i, nextOwner, i))
        nextId += params.fetchWidth

        dut.io.flush.poke(globalFlush.B)
        dut.io.in.valid.poke(inputValid.B)
        dut.io.in.bits.validMask.poke(mask.U)
        dut.io.out.ibuf.foreach(_.ready.poke(ready.B))
        for ((flush, owner) <- Seq(dut.io.flushFromBpu.s2 -> s2, dut.io.flushFromBpu.s3 -> s3)) {
          flush.valid.poke(owner.nonEmpty.B)
          flush.bits.flag.poke(owner.exists(o => (o / params.ftqSize) % 2 != 0).B)
          flush.bits.value.poke(owner.map(_ % params.ftqSize).getOrElse(0).U)
        }
        packet.zipWithIndex.foreach { case (entry, lane) => pokeEntry(lane, entry) }

        // The model stores ordered transactions, with no physical slots or
        // encoded pointers. BPU correction removes the younger suffix.
        val surviving = resident.filter(entry => cut.forall(entry.owner < _))
        val visible = if (globalFlush) Vector.empty else output.filter(entry => cut.forall(entry.owner < _))
        val incoming = packet.filter(entry => (mask & (1 << entry.lane)) != 0 && cut.forall(entry.owner < _))
        val canAccept = !globalFlush && surviving.size < params.IbufferSize &&
          incoming.size <= params.IbufferSize - surviving.size
        val canReplace = visible.isEmpty || ready

        withClue(s"cycle $cycle: ") {
          dut.io.in.ready.expect(canAccept.B)
          dut.io.full.expect((surviving.size == params.IbufferSize).B)
          dut.io.empty.expect((surviving.isEmpty && visible.isEmpty).B)
          dut.io.count.expect((surviving.size + visible.size).U)
          for (lane <- 0 until params.decodeWidth) {
            dut.io.out.ibuf(lane).valid.expect((lane < visible.size).B)
            if (lane < visible.size) expectEntry(lane, visible(lane))
          }
        }

        if (inputValid && !canAccept) blockedPackets += 1
        if (inputValid && canAccept && incoming.nonEmpty && incoming.size < params.fetchWidth) sparsePackets += 1
        if (cut.nonEmpty) indexedFlushes += 1
        if (s2.nonEmpty && s3.nonEmpty) simultaneousFlushes += 1
        if (inputValid && canAccept && incoming.nonEmpty && nextOwner >= params.ftqSize) wrappedOwners += 1

        if (globalFlush) {
          resident = Vector.empty
          output = Vector.empty
        } else {
          output = if (canReplace) surviving.take(params.decodeWidth) else visible
          resident = (if (canReplace) surviving.drop(params.decodeWidth) else surviving) ++
            (if (inputValid && canAccept) incoming else Vector.empty)
        }
        if (cut.nonEmpty) nextOwner = cut.get
        else if (inputValid && canAccept && incoming.nonEmpty) nextOwner += 1
        dut.clock.step()
      }

      dut.io.empty.expect(true.B)
      assert(blockedPackets > 0 && sparsePackets > 0 && indexedFlushes > 0)
      assert(simultaneousFlushes > 0 && wrappedOwners > 0)
    }
  }

}
