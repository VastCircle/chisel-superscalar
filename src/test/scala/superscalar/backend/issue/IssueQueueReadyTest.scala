package superscalar.backend.issue

import chisel3._
import chiseltest._
import chiseltest.simulator.VcsBackendAnnotation
import firrtl2.options.TargetDirAnnotation
import org.chipsalliance.cde.config.Parameters
import org.scalatest.flatspec.AnyFlatSpec
import superscalar.common._

class IssueQueueTestHarness(params: IssueParams, useStaticQueue: Boolean)(implicit p: Parameters) extends SSModule {
  val io = if (useStaticQueue) IO(new StaticIssueQueueIO(params)) else IO(new IssueQueueIO(params))
  if (useStaticQueue) {
    val queue = Module(new StaticIssueQueue(params))
    io <> queue.io
  } else {
    val queue = Module(new IssueQueue(params))
    io <> queue.io
  }
}

class IssueQueueReadyTest extends IssueQueueReadyBehavior(false)
class StaticIssueQueueReadyTest extends IssueQueueReadyBehavior(true)

abstract class IssueQueueReadyBehavior(useStaticQueue: Boolean) extends AnyFlatSpec with ChiselScalatestTester {
  private def annotations(name: String) = Seq(TargetDirAnnotation(
    s"build/tests/issuequeue-ready/${if (useStaticQueue) "static" else "collapsing"}/$name"
  )) ++ (if (sys.env.get("SCALA_TEST_SIM").contains("vcs")) Seq(VcsBackendAnnotation) else Seq.empty)

  implicit val p: Parameters = Parameters.empty.alterPartial {
    case SSCoreParamsKey => SSCoreParams()
  }

  private val intParams = IssueParams(dispatchWidth = 2, issueWidth = 2,
    numEntries = 8, iqType = IQ_INT)
  private val overlapParams = IssueParams(dispatchWidth = 2, issueWidth = 3,
    numEntries = 8, iqType = IQ_INT)
  private val memParams = IssueParams(dispatchWidth = 2, issueWidth = 1,
    numEntries = 8, iqType = IQ_MEM)
  private val fullIntParams = IssueParams(dispatchWidth = 2, issueWidth = 5,
    numEntries = 16, iqType = IQ_INT)
  private val splitMemParams = IssueParams(dispatchWidth = 2, issueWidth = 2,
    numEntries = 8, iqType = IQ_MEM)

  private def zero(data: Data): Unit = data match {
    case value: Bool => value.poke(false.B)
    case value: UInt => value.poke(0.U)
    case value: SInt => value.poke(0.S)
    case record: Record => record.elements.values.foreach(zero)
    case vector: Vec[_] => vector.foreach(zero)
  }

  private def init(dut: IssueQueueTestHarness, store: Boolean = false): Unit = {
    zero(dut.io.FromDispatch)
    zero(dut.io.FromWriteBack)
    zero(dut.io.FromFastWakeup)
    zero(dut.io.redirect)
    zero(dut.io.FromDataPath)
    zero(dut.io.FromDataPathFlush)
    for (port <- dut.io.toDataPath.indices) {
      dut.io.toDataPath(port).ready.poke(false.B)
      if (store) {
        dut.io.FromDataPath(port)(FC_AGEN).poke(true.B)
        dut.io.FromDataPath(port)(FC_DGEN).poke(true.B)
      } else {
        dut.io.FromDataPath(port)(FC_ALU).poke(true.B)
      }
    }
    dut.reset.poke(true.B)
    dut.clock.step(2)
    dut.reset.poke(false.B)
  }

  private def input(dut: IssueQueueTestHarness, port: Int, id: Int, fu: Int = FC_ALU,
                    store: Boolean = false, dataReady: Boolean = true): Unit = {
    val in = dut.io.FromDispatch(port)
    zero(in)
    in.valid.poke(true.B)
    in.bits.pc.poke((0x80000000L + id * 4L).U)
    in.bits.rob_ptr.value.poke((id % 16).U)
    in.bits.prs1.poke(11.U)
    in.bits.prs2.poke(23.U)
    in.bits.prs1_ready.poke(true.B)
    in.bits.prs2_ready.poke(dataReady.B)
    in.bits.prs3_ready.poke(true.B)
    in.bits.uses_stq.poke(store.B)
    in.bits.fu_code(fu).poke(true.B)
    if (store) in.bits.fu_code(FC_DGEN).poke(true.B)
  }

  // The selected operation, including split-store flags, must not change
  // combinationally when only downstream readiness changes.
  private def selections(dut: IssueQueueTestHarness): Seq[(Boolean, BigInt, BigInt, BigInt, Boolean, Boolean)] =
    dut.io.toDataPath.map { out =>
      (out.valid.peek().litToBoolean, out.bits.pc.peek().litValue,
        out.bits.prs1.peek().litValue, out.bits.prs2.peek().litValue,
        out.bits.iw_issued_partial_agen.peek().litToBoolean,
        out.bits.iw_issued_partial_dgen.peek().litToBoolean)
    }.toSeq

  behavior of "IssueQueue ready-independent selection"

  it should "reserve distinct candidates even when an earlier port is blocked" in {
    test(new IssueQueueTestHarness(intParams, useStaticQueue)).withAnnotations(annotations("blocked-port")) { dut =>
      init(dut)
      input(dut, 0, 1)
      input(dut, 1, 2)
      dut.clock.step()
      zero(dut.io.FromDispatch)
      for (_ <- 0 until 5) {
        val blocked = selections(dut)
        assert(blocked.forall(_._1))
        assert(blocked.map(_._2).distinct.size == 2)
        for (mask <- 0 until 4) {
          for (port <- 0 until 2) dut.io.toDataPath(port).ready.poke(((mask & (1 << port)) != 0).B)
          assert(selections(dut) == blocked)
        }
        dut.io.toDataPath.foreach(_.ready.poke(false.B))
        dut.clock.step()
      }
      dut.io.toDataPath(0).bits.pc.expect(0x80000004L.U)
      dut.io.toDataPath(1).bits.pc.expect(0x80000008L.U)
      dut.io.toDataPath(1).ready.poke(true.B)
      dut.clock.step()
      dut.io.toDataPath(0).bits.pc.expect(0x80000004L.U)
      dut.io.toDataPath(0).valid.expect(true.B)
      dut.io.toDataPath(1).valid.expect(false.B)
      dut.io.toDataPath(0).ready.poke(true.B)
      dut.clock.step()
      dut.io.empty.expect(true.B)
    }
  }

  it should "reserve the next overlapping candidate while ignoring disjoint FU ports" in {
    test(new IssueQueueTestHarness(overlapParams, useStaticQueue)).withAnnotations(annotations("overlap")) { dut =>
      init(dut)
      dut.io.FromDataPath(2)(FC_ALU).poke(false.B)
      dut.io.FromDataPath(2)(FC_BRU).poke(true.B)
      input(dut, 0, 1, fu = FC_ALU)
      input(dut, 1, 2, fu = FC_BRU)
      dut.clock.step()
      zero(dut.io.FromDispatch)

      input(dut, 0, 3, fu = FC_ALU)
      dut.clock.step()
      zero(dut.io.FromDispatch)

      dut.io.toDataPath(0).bits.pc.expect(0x80000004L.U)
      dut.io.toDataPath(1).bits.pc.expect(0x8000000cL.U)
      dut.io.toDataPath(2).bits.pc.expect(0x80000008L.U)
      assert(dut.io.toDataPath.map(_.bits.pc.peek().litValue).distinct.size == 3)
    }
  }

  it should "update partial Store completion only after the selected operation fires" in {
    test(new IssueQueueTestHarness(memParams, useStaticQueue)).withAnnotations(annotations("store-half")) { dut =>
      init(dut, store = true)
      input(dut, 0, 3, fu = FC_AGEN, store = true, dataReady = false)
      dut.clock.step()
      zero(dut.io.FromDispatch)
      for (_ <- 0 until 4) {
        dut.io.toDataPath(0).valid.expect(true.B)
        dut.io.toDataPath(0).bits.iw_issued_partial_agen.expect(true.B)
        dut.io.toDataPath(0).bits.iw_issued_partial_dgen.expect(false.B)
        val before = selections(dut)
        dut.io.toDataPath(0).ready.poke(true.B)
        assert(selections(dut) == before)
        dut.io.toDataPath(0).ready.poke(false.B)
        dut.clock.step()
      }
      dut.io.toDataPath(0).ready.poke(true.B)
      dut.clock.step()
      dut.io.toDataPath(0).ready.poke(false.B)
      dut.io.toDataPath(0).valid.expect(false.B)
      dut.io.empty.expect(false.B)
      dut.clock.step(3)
      dut.io.FromWriteBack(0).valid.poke(true.B)
      dut.io.FromWriteBack(0).bits.pdest.poke(23.U)
      dut.clock.step()
      zero(dut.io.FromWriteBack)
      for (_ <- 0 until 3) {
        dut.io.toDataPath(0).valid.expect(true.B)
        dut.io.toDataPath(0).bits.pc.expect(0x8000000cL.U)
        dut.io.toDataPath(0).bits.iw_issued_partial_agen.expect(false.B)
        dut.io.toDataPath(0).bits.iw_issued_partial_dgen.expect(true.B)
        dut.clock.step()
      }
      dut.io.toDataPath(0).ready.poke(true.B)
      dut.clock.step()
      dut.io.empty.expect(true.B)

      input(dut, 0, 4, fu = FC_AGEN, store = true)
      dut.clock.step()
      zero(dut.io.FromDispatch)
      dut.io.toDataPath(0).bits.iw_issued_partial_agen.expect(true.B)
      dut.io.toDataPath(0).bits.iw_issued_partial_dgen.expect(true.B)
      dut.clock.step()
      dut.io.empty.expect(true.B)
    }
  }

  it should "exclude a multi-FU store even when port capability masks are disjoint" in {
    test(new IssueQueueTestHarness(splitMemParams, useStaticQueue)).withAnnotations(annotations("store-overlap")) { dut =>
      init(dut, store = true)
      dut.io.FromDataPath(0)(FC_DGEN).poke(false.B)
      dut.io.FromDataPath(1)(FC_AGEN).poke(false.B)
      input(dut, 0, 1, fu = FC_AGEN, store = true)
      dut.clock.step()
      zero(dut.io.FromDispatch)

      dut.io.toDataPath(0).valid.expect(true.B)
      dut.io.toDataPath(0).bits.pc.expect(0x80000004L.U)
      dut.io.toDataPath(1).valid.expect(false.B)
      dut.clock.step(3)
      dut.io.toDataPath(1).valid.expect(false.B)
    }
  }

  it should "preserve oldest-first grants across four groups and five integer ports" in {
    test(new IssueQueueTestHarness(fullIntParams, useStaticQueue)).withAnnotations(annotations("full-ports")) { dut =>
      init(dut)
      val capabilities = Seq(Set(FC_ALU), Set(FC_ALU), Set(FC_BRU),
        Set(FC_CSR), Set(FC_MUL, FC_DIV))
      zero(dut.io.FromDataPath)
      for ((fus, port) <- capabilities.zipWithIndex; fu <- fus) {
        dut.io.FromDataPath(port)(fu).poke(true.B)
      }
      val random = new scala.util.Random(0x49513136)
      val pending = scala.collection.mutable.Map.empty[Int, Int]
      val fuTypes = Seq(FC_ALU, FC_BRU, FC_CSR, FC_MUL, FC_DIV)
      var nextId = 1
      var issued = 0
      for (cycle <- 0 until 100) {
        zero(dut.io.FromDispatch)
        val capacity = dut.io.toDispatch.peek().litValue.toInt
        // Fill all 16 entries before draining, exercising each local group.
        val count = if (cycle < 8) math.min(capacity, 2)
          else if (cycle < 75) math.min(capacity, random.nextInt(3)) else 0
        val incoming = (0 until count).map { port =>
          val id = nextId
          nextId += 1
          val fu = fuTypes(random.nextInt(fuTypes.size))
          input(dut, port, id, fu = fu)
          (id, fu)
        }
        dut.io.toDataPath.foreach(_.ready.poke(false.B))
        val before = selections(dut)
        val claimed = scala.collection.mutable.Set.empty[Int]
        val expected = capabilities.map { fus =>
          val candidate = pending.keys.toSeq.sorted.find { id =>
            !claimed(id) && fus(pending(id))
          }
          candidate.foreach(claimed += _)
          candidate
        }
        for ((candidate, port) <- expected.zipWithIndex) {
          dut.io.toDataPath(port).valid.expect(candidate.nonEmpty.B)
          candidate.foreach { id =>
            dut.io.toDataPath(port).bits.pc.expect((0x80000000L + id * 4L).U)
          }
        }
        // Batch ready changes so interpreted simulation evaluates the large
        // queue once, while still checking selection before and after them.
        val readies = capabilities.map { _ =>
          cycle >= 8 && (cycle >= 75 || random.nextBoolean())
        }
        for ((ready, port) <- readies.zipWithIndex) {
          dut.io.toDataPath(port).ready.poke(ready.B)
        }
        assert(selections(dut) == before, "grant depends on downstream ready")
        for ((candidate, ready) <- expected.zip(readies) if ready) {
          candidate.foreach { id =>
            pending.remove(id)
            issued += 1
          }
        }
        dut.clock.step()
        pending ++= incoming
      }
      assert(pending.isEmpty, s"lost uops: ${pending.keys.mkString(", ")}")
      assert(issued == nextId - 1)
      dut.io.empty.expect(true.B)
    }
  }

  it should "flush younger blocked candidates while preserving older entries during compaction" in {
    test(new IssueQueueTestHarness(intParams, useStaticQueue)).withAnnotations(annotations("redirect")) { dut =>
      init(dut)
      input(dut, 0, 4)
      input(dut, 1, 10)
      dut.clock.step()
      zero(dut.io.FromDispatch)
      dut.clock.step(2)
      dut.io.redirect.valid.poke(true.B)
      dut.io.redirect.bits.robPtr.value.poke(6.U)
      dut.clock.step()
      dut.io.redirect.valid.poke(false.B)
      dut.clock.step(3)
      dut.io.toDataPath(0).valid.expect(true.B)
      dut.io.toDataPath(0).bits.pc.expect(0x80000010L.U)
      dut.io.toDataPath(1).valid.expect(false.B)
      dut.io.toDataPath.foreach(_.ready.poke(true.B))
      dut.clock.step()
      dut.io.empty.expect(true.B)
    }
  }

  it should "issue every accepted uop exactly once under random stalls and mixed FU masks" in {
    test(new IssueQueueTestHarness(intParams, useStaticQueue)).withAnnotations(annotations("random")) { dut =>
      init(dut)
      dut.io.FromDataPath(0)(FC_BRU).poke(true.B)
      val random = new scala.util.Random(0x49515244)
      val pending = scala.collection.mutable.Map.empty[BigInt, Int]
      var nextId = 1
      var issued = 0
      for (cycle <- 0 until 600) {
        zero(dut.io.FromDispatch)
        val count = if (cycle < 500) math.min(dut.io.toDispatch.peek().litValue.toInt, random.nextInt(3)) else 0
        val incoming = (0 until count).map { port =>
          val id = nextId
          nextId += 1
          val fu = if (random.nextInt(4) == 0) FC_BRU else FC_ALU
          input(dut, port, id, fu = fu)
          (BigInt(0x80000000L + id * 4L), fu)
        }
        dut.io.toDataPath.foreach(_.ready.poke(false.B))
        val before = selections(dut)
        for (port <- 0 until 2) dut.io.toDataPath(port).ready.poke((cycle >= 500 || random.nextBoolean()).B)
        assert(selections(dut) == before)
        val selected = before.filter(_._1).map(_._2)
        assert(selected.distinct.size == selected.size, "duplicate candidate across issue ports")
        for (port <- 0 until 2 if before(port)._1) {
          val pc = before(port)._2
          assert(pending.contains(pc), s"unexpected or repeated uop at $pc, cycle $cycle")
          if (port == 1) assert(pending(pc) == FC_ALU)
          if (dut.io.toDataPath(port).ready.peek().litToBoolean) {
            pending.remove(pc)
            issued += 1
          }
        }
        dut.clock.step()
        pending ++= incoming
      }
      assert(pending.isEmpty, s"lost uops: ${pending.keys.mkString(", ")}")
      assert(issued == nextId - 1)
      dut.io.empty.expect(true.B)
    }
  }
}
