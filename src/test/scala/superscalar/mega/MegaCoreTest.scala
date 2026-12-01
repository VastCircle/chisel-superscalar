package superscalar.mega

import chisel3._
import chiseltest._
import chiseltest.simulator.VcsBackendAnnotation
import firrtl2.AnnotationSeq
import firrtl2.options.TargetDirAnnotation
import org.chipsalliance.cde.config.Parameters
import org.scalatest.flatspec.AnyFlatSpec
import superscalar.common._
import superscalar.backend.issue._
import superscalar.backend.rename.Rename
import superscalar.frontend.IBuffer

private[mega] object MegaTestBackend {
  val annotations: AnnotationSeq =
    if (sys.env.get("SCALA_TEST_SIM").contains("vcs")) Seq(VcsBackendAnnotation) else Seq.empty
}

class MegaCoreTest extends AnyFlatSpec with ChiselScalatestTester {
  private val params = SSCoreConfigs("mega", SSCoreParams(enableDifftest = false))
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

  behavior of "Mega integer core"

  it should "fill the 40-entry IQ and issue four distinct ALU uops per cycle" in {
    val iqParams = params.issueParams.find(_.iqType == IQ_INT).get
    test(new IssueQueue(iqParams)).withAnnotations(Seq(
      TargetDirAnnotation("build/tests/mega/iq")
    ) ++ MegaTestBackend.annotations) { dut =>
      clear(dut.io.FromDispatch)
      clear(dut.io.FromWriteBack)
      clear(dut.io.redirect)
      clear(dut.io.FromDataPath)
      clear(dut.io.FromDataPathFlush)
      dut.io.toDataPath.foreach(_.ready.poke(false.B))
      for (port <- 0 until 4) dut.io.FromDataPath(port)(FC_ALU).poke(true.B)
      dut.clock.step()
      for (batch <- 0 until 10) {
        dut.io.toDispatch.expect((40 - batch * 4).U)
        for (lane <- 0 until 4) {
          val in = dut.io.FromDispatch(lane)
          in.valid.poke(true.B)
          in.bits.pc.poke((0x80000000L + (batch * 4 + lane) * 4).U)
          in.bits.rob_ptr.value.poke((batch * 4 + lane).U)
          in.bits.fu_code(FC_ALU).poke(true.B)
          in.bits.prs1_ready.poke(true.B)
          in.bits.prs2_ready.poke(true.B)
          in.bits.prs3_ready.poke(true.B)
        }
        dut.clock.step()
      }
      clear(dut.io.FromDispatch)
      dut.io.full.expect(true.B)
      for (port <- 0 until 4) dut.io.toDataPath(port).ready.poke(true.B)
      val observed = scala.collection.mutable.ArrayBuffer.empty[BigInt]
      for (_ <- 0 until 10) {
        val pcs = (0 until 4).map { port =>
          dut.io.toDataPath(port).valid.expect(true.B)
          dut.io.toDataPath(port).bits.pc.peek().litValue
        }
        assert(pcs.distinct.size == 4)
        observed ++= pcs
        dut.clock.step()
      }
      dut.io.empty.expect(true.B)
      assert(observed.toSet == (0 until 40).map(i => BigInt(0x80000000L) + i * 4).toSet)
    }
  }

  it should "preserve four-lane RAW and WAW mappings" in {
    test(new Rename).withAnnotations(Seq(
      TargetDirAnnotation("build/tests/mega/rename")
    ) ++ MegaTestBackend.annotations) { dut =>
      dut.io.fromDecode.foreach { in =>
        clear(in.bits)
        in.valid.poke(false.B)
      }
      clear(dut.io.commit)
      clear(dut.io.writeback)
      clear(dut.io.redirect)
      clear(dut.io.FromDispatch)
      dut.io.flush.poke(false.B)
      dut.io.fromRob.can_alloc.poke(true.B)
      dut.io.toDispatch.foreach(_.ready.poke(true.B))
      dut.clock.step()
      for (lane <- 0 until 4) {
        val in = dut.io.fromDecode(lane)
        in.valid.poke(true.B)
        in.bits.ldst.poke(5.U)
        in.bits.dst_rtype.poke(RT_FIX)
        in.bits.lrs1.poke(5.U)
        in.bits.lrs1_rtype.poke(RT_FIX)
        in.bits.lrs2.poke(0.U)
        in.bits.lrs2_rtype.poke(RT_FIX)
        in.ready.expect(true.B)
      }
      dut.clock.step()
      dut.io.fromDecode.foreach(_.valid.poke(false.B))
      for (lane <- 0 until 4) {
        val out = dut.io.toDispatch(lane)
        out.valid.expect(true.B)
        out.bits.pdst.expect((32 + lane).U)
        out.bits.prs1.expect((if (lane == 0) 5 else 31 + lane).U)
        out.bits.old_pdst.expect((if (lane == 0) 5 else 31 + lane).U)
        out.bits.prs2.expect(0.U)
      }
      dut.clock.step()
      for (lane <- 0 until 4) {
        val commit = dut.io.commit(lane)
        commit.valid.poke(true.B)
        commit.bits.rfWen.poke(true.B)
        commit.bits.ldst.poke(5.U)
        commit.bits.pdst.poke((32 + lane).U)
        commit.bits.old_pdst.poke((if (lane == 0) 5 else 31 + lane).U)
      }
      dut.clock.step()
      dut.io.archRegMap(5).expect(35.U)
    }
  }

  it should "stall on physical-register exhaustion and resume only the available lanes" in {
    test(new Rename).withAnnotations(Seq(
      TargetDirAnnotation("build/tests/mega/rename-exhaustion")
    ) ++ MegaTestBackend.annotations) { dut =>
      dut.io.fromDecode.foreach { in => clear(in.bits); in.valid.poke(false.B) }
      clear(dut.io.commit)
      clear(dut.io.writeback)
      clear(dut.io.redirect)
      clear(dut.io.FromDispatch)
      dut.io.flush.poke(false.B)
      dut.io.fromRob.can_alloc.poke(true.B)
      dut.io.toDispatch.foreach(_.ready.poke(true.B))
      dut.clock.step()
      dut.io.fromDecode.foreach { in =>
        in.valid.poke(true.B)
        in.bits.ldst.poke(5.U)
        in.bits.dst_rtype.poke(RT_FIX)
      }
      val allocated = scala.collection.mutable.ArrayBuffer.empty[BigInt]
      for (_ <- 0 until 30) {
        dut.io.toDispatch.filter(_.valid.peek().litToBoolean).foreach { out =>
          allocated += out.bits.pdst.peek().litValue
        }
        dut.clock.step()
      }
      assert(allocated.size == 96 && allocated.distinct.size == 96)
      dut.io.fromDecode.foreach(_.valid.poke(false.B))
      dut.io.toDispatch.foreach(_.valid.expect(false.B))
      for (lane <- 0 until 3) {
        val commit = dut.io.commit(lane)
        commit.valid.poke(true.B)
        commit.bits.rfWen.poke(true.B)
        commit.bits.ldst.poke(5.U)
        commit.bits.pdst.poke((32 + lane).U)
        commit.bits.old_pdst.poke((if (lane == 0) 5 else 31 + lane).U)
      }
      dut.clock.step()
      dut.io.commit.foreach(_.valid.poke(false.B))
      for (lane <- 0 until 4) dut.io.toDispatch(lane).valid.expect((lane < 3).B)
      dut.io.toDispatch(0).bits.pdst.expect(5.U)
      dut.io.toDispatch(1).bits.pdst.expect(32.U)
      dut.io.toDispatch(2).bits.pdst.expect(33.U)
      dut.clock.step()
      dut.io.toDispatch.foreach(_.valid.expect(false.B))
    }
  }

  it should "compact eight-lane packets and drain four lanes across IBuffer wraps" in {
    test(new IBuffer).withAnnotations(Seq(
      TargetDirAnnotation("build/tests/mega/ibuffer")
    ) ++ MegaTestBackend.annotations) { dut =>
      clear(dut.io.in.bits)
      dut.io.in.valid.poke(false.B)
      dut.io.flush.poke(false.B)
      dut.io.out.ibuf.foreach(_.ready.poke(true.B))
      dut.clock.step()
      val expected = scala.collection.mutable.Queue.empty[BigInt]
      val random = new scala.util.Random(40)
      var nextPc = BigInt(0x80000000L)
      def checkOutput(): Unit = {
        for (out <- dut.io.out.ibuf if out.valid.peek().litToBoolean && out.ready.peek().litToBoolean) {
          assert(expected.nonEmpty)
          out.bits.pc.expect(expected.dequeue().U)
        }
      }
      for (cycle <- 0 until 220) {
        val ready = random.nextInt(4) != 0
        dut.io.out.ibuf.foreach(_.ready.poke(ready.B))
        checkOutput()
        val mask = random.nextInt(256)
        dut.io.in.valid.poke(true.B)
        dut.io.in.bits.validMask.poke(mask.U)
        for (lane <- 0 until 8) {
          dut.io.in.bits.pc(lane).poke((nextPc + lane * 2).U)
          dut.io.in.bits.isRVC(lane).poke(true.B)
          dut.io.in.bits.ftqOffset(lane).poke(lane.U)
        }
        if (dut.io.in.ready.peek().litToBoolean) {
          for (lane <- 0 until 8 if (mask & (1 << lane)) != 0) expected.enqueue(nextPc + lane * 2)
        }
        nextPc += 16
        dut.clock.step()
      }
      dut.io.in.valid.poke(false.B)
      dut.io.out.ibuf.foreach(_.ready.poke(true.B))
      for (_ <- 0 until 15) {
        checkOutput()
        dut.clock.step()
      }
      assert(expected.isEmpty)
      dut.io.empty.expect(true.B)
    }
  }
}
