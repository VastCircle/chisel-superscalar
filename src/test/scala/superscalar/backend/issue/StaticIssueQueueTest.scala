package superscalar.backend.issue

import chisel3._
import chiseltest._
import chiseltest.simulator.VcsBackendAnnotation
import firrtl2.options.TargetDirAnnotation
import org.chipsalliance.cde.config.Parameters
import org.scalatest.flatspec.AnyFlatSpec
import superscalar.common._

class StaticIssueQueueTest extends AnyFlatSpec with ChiselScalatestTester {
  private val coreParams = SSCoreConfigs("mega", SSCoreParams(enableDifftest = false))
  implicit val p: Parameters = Parameters.empty.alterPartial {
    case SSCoreParamsKey => coreParams
  }
  private def annotations(name: String) = Seq(TargetDirAnnotation(s"build/tests/static-issuequeue/$name")) ++
    (if (sys.env.get("SCALA_TEST_SIM").contains("vcs")) Seq(VcsBackendAnnotation) else Seq.empty)

  private def zero(data: Data): Unit = data match {
    case value: Bool => value.poke(false.B)
    case value: UInt => value.poke(0.U)
    case value: SInt => value.poke(0.S)
    case record: Record => record.elements.values.foreach(zero)
    case vector: Vec[_] => vector.foreach(zero)
  }

  private def init(dut: StaticIssueQueue, mem: Boolean = false): Unit = {
    zero(dut.io.FromDispatch)
    zero(dut.io.FromWriteBack)
    zero(dut.io.FromFastWakeup)
    zero(dut.io.redirect)
    zero(dut.io.FromDataPathFlush)
    zero(dut.io.FromDataPath)
    for (port <- dut.io.toDataPath.indices) {
      dut.io.toDataPath(port).ready.poke(false.B)
      dut.io.FromDataPath(port)(if (mem) FC_AGEN else FC_ALU).poke(true.B)
      if (mem) dut.io.FromDataPath(port)(FC_DGEN).poke(true.B)
    }
    dut.reset.poke(true.B)
    dut.clock.step(2)
    dut.reset.poke(false.B)
  }

  private def input(dut: StaticIssueQueue, lane: Int, id: Int,
                    fu: Int = FC_ALU, ready: Boolean = true, store: Boolean = false): Unit = {
    val in = dut.io.FromDispatch(lane)
    zero(in)
    in.valid.poke(true.B)
    in.bits.pc.poke((0x80000000L + id * 4L).U)
    in.bits.rob_ptr.value.poke((id % coreParams.robSize).U)
    in.bits.rob_ptr.flag.poke(((id / coreParams.robSize) % 2 != 0).B)
    in.bits.fu_code(fu).poke(true.B)
    in.bits.prs1.poke(17.U)
    in.bits.prs2.poke(23.U)
    in.bits.prs1_ready.poke(ready.B)
    in.bits.prs2_ready.poke((ready && !store).B)
    in.bits.prs3_ready.poke(true.B)
    in.bits.uses_stq.poke(store.B)
    if (store) in.bits.fu_code(FC_DGEN).poke(true.B)
  }

  private def id(dut: StaticIssueQueue, port: Int): Int =
    ((dut.io.toDataPath(port).bits.pc.peek().litValue - 0x80000000L) / 4).toInt

  behavior of "StaticIssueQueue slot allocation and age tracking"

  it should "reuse a low-index hole without moving a younger uop ahead of its predecessors" in {
    test(new StaticIssueQueue(IssueParams(4, 2, 8, IQ_INT))).withAnnotations(annotations("slot-reuse")) { dut =>
      init(dut)
      for (batch <- 0 until 2) {
        for (lane <- 0 until 4) input(dut, lane, batch * 4 + lane + 1)
        dut.clock.step()
      }
      zero(dut.io.FromDispatch)
      dut.io.full.expect(true.B)
      dut.io.toDispatch.expect(0.U)
      // Reserve the oldest on blocked port 0 and issue only the second oldest.
      dut.io.toDataPath(1).ready.poke(true.B)
      assert(id(dut, 0) == 1 && id(dut, 1) == 2)
      dut.io.toDispatch.expect(0.U)
      dut.clock.step()
      dut.io.toDataPath(1).ready.poke(false.B)
      dut.io.toDispatch.expect(1.U)
      input(dut, 3, 9) // Sparse dispatch lane reuses physical slot 1.
      dut.clock.step()
      zero(dut.io.FromDispatch)
      dut.io.full.expect(true.B)
      assert(id(dut, 0) == 1 && id(dut, 1) == 3)
      dut.io.toDataPath.foreach(_.ready.poke(true.B))
      val observed = scala.collection.mutable.ArrayBuffer.empty[Int]
      for (_ <- 0 until 4) {
        for (port <- 0 until 2) {
          dut.io.toDataPath(port).valid.expect(true.B)
          observed += id(dut, port)
        }
        dut.clock.step()
      }
      assert(observed.toSeq == Seq(1, 3, 4, 5, 6, 7, 8, 9))
      dut.io.empty.expect(true.B)
    }
  }

  it should "accept sparse lanes and capture an enqueue-cycle wakeup in a single-entry queue" in {
    test(new StaticIssueQueue(IssueParams(4, 1, 1, IQ_INT))).withAnnotations(annotations("single-entry")) { dut =>
      init(dut)
      input(dut, 3, 129, ready = false)
      dut.io.FromDispatch(3).bits.prs2_ready.poke(true.B)
      dut.io.FromWriteBack(0).valid.poke(true.B)
      dut.io.FromWriteBack(0).bits.pdest.poke(17.U)
      dut.clock.step()
      zero(dut.io.FromDispatch)
      zero(dut.io.FromWriteBack)
      dut.io.full.expect(true.B)
      dut.io.toDataPath(0).valid.expect(true.B)
      assert(id(dut, 0) == 129)
      dut.io.toDataPath(0).bits.rob_ptr.flag.expect(true.B)
      dut.io.toDataPath(0).ready.poke(true.B)
      dut.clock.step()
      dut.io.empty.expect(true.B)
    }
  }

  it should "issue on a same-cycle metadata wakeup and retain producer identity" in {
    test(new StaticIssueQueue(IssueParams(1, 1, 4, IQ_INT))).withAnnotations(annotations("fast-wakeup-same-cycle")) { dut =>
      init(dut)
      input(dut, 0, 20, ready = false)
      dut.io.FromDispatch(0).bits.prs2_ready.poke(true.B)
      dut.clock.step()
      zero(dut.io.FromDispatch)

      dut.io.FromFastWakeup(0).valid.poke(true.B)
      dut.io.FromFastWakeup(0).bits.pdest.poke(17.U)
      dut.io.FromFastWakeup(0).bits.producerId.poke(2.U)
      dut.io.FromFastWakeup(0).bits.robPtr.value.poke(19.U)
      dut.io.FromFastWakeup(0).bits.robPtr.flag.poke(false.B)

      dut.io.toDataPath(0).valid.expect(true.B)
      dut.io.toDataPath(0).bits.prs1_ready.expect(true.B)
      dut.io.toDataPath(0).bits.prs1_bypass_level.expect(1.U)
      dut.io.toDataPath(0).bits.prs1_producer_id.expect(2.U)
      dut.io.toDataPath(0).bits.prs1_producer_rob_ptr.value.expect(19.U)
      dut.io.toDataPath(0).ready.poke(true.B)
      dut.clock.step()
      dut.io.empty.expect(true.B)
    }
  }

  it should "advance an unissued fast source to Bypass2 for the deferred issue cycle" in {
    test(new StaticIssueQueue(IssueParams(1, 1, 4, IQ_INT))).withAnnotations(annotations("fast-wakeup-deferred")) { dut =>
      init(dut)
      input(dut, 0, 21, ready = false)
      dut.io.FromDispatch(0).bits.prs2_ready.poke(true.B)
      dut.clock.step()
      zero(dut.io.FromDispatch)

      dut.io.FromFastWakeup(0).valid.poke(true.B)
      dut.io.FromFastWakeup(0).bits.pdest.poke(17.U)
      dut.io.FromFastWakeup(0).bits.producerId.poke(1.U)
      dut.io.FromFastWakeup(0).bits.robPtr.value.poke(20.U)
      dut.io.FromFastWakeup(0).bits.robPtr.flag.poke(false.B)
      dut.io.toDataPath(0).valid.expect(true.B)
      dut.io.toDataPath(0).bits.prs1_bypass_level.expect(1.U)
      // Do not accept the issue in the fast-wakeup cycle.
      dut.clock.step()

      zero(dut.io.FromFastWakeup)
      dut.io.toDataPath(0).valid.expect(true.B)
      dut.io.toDataPath(0).bits.prs1_ready.expect(true.B)
      dut.io.toDataPath(0).bits.prs1_bypass_level.expect(2.U)
      dut.io.toDataPath(0).bits.prs1_producer_id.expect(1.U)
      dut.io.toDataPath(0).bits.prs1_producer_rob_ptr.value.expect(20.U)
      dut.io.toDataPath(0).ready.poke(true.B)
      dut.clock.step()
      dut.io.empty.expect(true.B)
    }
  }

  it should "roll back only the matching store half and retain age through wakeup and redirect" in {
    test(new StaticIssueQueue(IssueParams(4, 1, 8, IQ_MEM))).withAnnotations(annotations("store-rollback")) { dut =>
      init(dut, mem = true)
      input(dut, 0, 10, fu = FC_AGEN, store = true)
      input(dut, 2, 11, fu = FC_AGEN)
      dut.clock.step()
      zero(dut.io.FromDispatch)
      dut.io.toDataPath(0).ready.poke(true.B)
      assert(id(dut, 0) == 10)
      dut.io.toDataPath(0).bits.iw_issued_partial_agen.expect(true.B)
      dut.io.toDataPath(0).bits.iw_issued_partial_dgen.expect(false.B)
      dut.clock.step()
      dut.io.toDataPath(0).ready.poke(false.B)
      assert(id(dut, 0) == 11)

      val feedback = dut.io.FromDataPathFlush(0)
      feedback.valid.poke(true.B)
      feedback.bits.rob_ptr.value.poke(10.U)
      feedback.bits.rob_ptr.flag.poke(true.B) // Same index, different generation.
      feedback.bits.iw_issued_partial_agen.poke(true.B)
      dut.clock.step()
      assert(id(dut, 0) == 11)
      feedback.bits.rob_ptr.flag.poke(false.B)
      dut.clock.step()
      zero(dut.io.FromDataPathFlush)
      assert(id(dut, 0) == 10)

      // Keep store 10, kill load 11 and a simultaneous younger dispatch.
      dut.io.redirect.valid.poke(true.B)
      dut.io.redirect.bits.robPtr.value.poke(10.U)
      input(dut, 3, 12, fu = FC_AGEN)
      dut.clock.step()
      zero(dut.io.redirect)
      zero(dut.io.FromDispatch)
      dut.io.toDispatch.expect(7.U)
      assert(id(dut, 0) == 10)
      dut.io.toDataPath(0).ready.poke(true.B)
      dut.clock.step() // Re-issue AGEN after cancellation.
      dut.io.toDataPath(0).valid.expect(false.B)
      dut.io.empty.expect(false.B)
      dut.io.FromWriteBack(0).valid.poke(true.B)
      dut.io.FromWriteBack(0).bits.pdest.poke(23.U)
      dut.clock.step()
      zero(dut.io.FromWriteBack)
      dut.io.toDataPath(0).valid.expect(true.B)
      dut.io.toDataPath(0).bits.iw_issued_partial_agen.expect(false.B)
      dut.io.toDataPath(0).bits.iw_issued_partial_dgen.expect(true.B)
      dut.clock.step()
      dut.io.empty.expect(true.B)
    }
  }

  it should "preserve oldest-ready order in a 40-entry seven-port queue with reuse and ROB wrap" in {
    val params = coreParams.issueParams.find(_.iqType == IQ_INT).get
    test(new StaticIssueQueue(params)).withAnnotations(annotations("mega-random")) { dut =>
      init(dut)
      val capabilities = Seq.fill(4)(Set(FC_ALU)) ++
        Seq(Set(FC_BRU), Set(FC_CSR), Set(FC_MUL, FC_DIV))
      zero(dut.io.FromDataPath)
      for ((fus, port) <- capabilities.zipWithIndex; fu <- fus) {
        dut.io.FromDataPath(port)(fu).poke(true.B)
      }
      val random = new scala.util.Random(0x53544154)
      val pending = scala.collection.mutable.Map.empty[Int, (Int, Boolean)]
      val fuTypes = Seq(FC_ALU, FC_ALU, FC_ALU, FC_BRU, FC_CSR, FC_MUL, FC_DIV)
      var nextId = 120
      for (cycle <- 0 until 450) {
        zero(dut.io.FromDispatch)
        zero(dut.io.FromWriteBack)
        val wake = cycle % 7 == 3
        if (wake) {
          dut.io.FromWriteBack(0).valid.poke(true.B)
          dut.io.FromWriteBack(0).bits.pdest.poke(17.U)
        }
        val laneOrder = random.shuffle((0 until 4).toList)
        val count = if (cycle >= 360) 0
          else math.min(dut.io.toDispatch.peek().litValue.toInt, random.nextInt(5))
        val lanes = laneOrder.take(count).sorted
        val incoming = lanes.map { lane =>
          val uid = nextId
          nextId += 1
          val fu = fuTypes(random.nextInt(fuTypes.size))
          val ready = random.nextInt(3) != 0
          input(dut, lane, uid, fu, ready = ready)
          dut.io.FromDispatch(lane).bits.prs2_ready.poke(true.B)
          uid -> (fu, ready || wake)
        }
        val claimed = scala.collection.mutable.Set.empty[Int]
        val expected = capabilities.map { fus =>
          val candidate = pending.keys.toSeq.sorted.find { uid =>
            val (fu, ready) = pending(uid)
            ready && fus(fu) && !claimed(uid)
          }
          candidate.foreach(claimed += _)
          candidate
        }
        dut.io.toDataPath.foreach(_.ready.poke(false.B))
        for ((candidate, port) <- expected.zipWithIndex) {
          dut.io.toDataPath(port).valid.expect(candidate.nonEmpty.B)
          candidate.foreach(uid => assert(id(dut, port) == uid, s"cycle $cycle port $port"))
        }
        for (port <- capabilities.indices) {
          val ready = cycle >= 360 || (cycle >= 12 && random.nextBoolean())
          dut.io.toDataPath(port).ready.poke(ready.B)
          dut.io.toDataPath(port).valid.expect(expected(port).nonEmpty.B)
          expected(port).foreach { uid =>
            assert(id(dut, port) == uid, "selection changed with downstream ready")
            if (ready) pending.remove(uid)
          }
        }
        if (wake) pending.keys.toSeq.foreach { uid => pending(uid) = (pending(uid)._1, true) }
        dut.clock.step()
        pending ++= incoming
        dut.io.toDispatch.expect((40 - pending.size).U)
      }
      assert(pending.isEmpty, s"undrained uops: ${pending.keys.mkString(",")}")
      assert(nextId > 2 * coreParams.robSize, "test did not exercise ROB pointer wrap")
      dut.io.empty.expect(true.B)
    }
  }
}
