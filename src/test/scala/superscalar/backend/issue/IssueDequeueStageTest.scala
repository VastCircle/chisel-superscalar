package superscalar.backend.issue

import chisel3._
import chiseltest._
import org.chipsalliance.cde.config.Parameters
import org.scalatest.flatspec.AnyFlatSpec
import superscalar.common._

class IssueDequeueStageTest extends AnyFlatSpec with ChiselScalatestTester {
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

  private def init(dut: IssueDequeueStage): Unit = {
    dut.io.in.valid.poke(false.B)
    zero(dut.io.in.bits)
    zero(dut.io.redirect)
    dut.io.out.ready.poke(false.B)
    dut.clock.step()
  }

  private def input(dut: IssueDequeueStage, idx: Int, flag: Boolean = false,
                    id: Int = 0): Unit = {
    dut.io.in.valid.poke(true.B)
    dut.io.in.bits.rob_ptr.value.poke(idx.U)
    dut.io.in.bits.rob_ptr.flag.poke(flag.B)
    dut.io.in.bits.pc.poke((0x80000000L + id * 4L + idx).U)
    dut.io.in.bits.prs1.poke(((idx + id) % 128).U)
  }

  private def redirect(dut: IssueDequeueStage, idx: Int,
                       flushItself: Boolean = false, flag: Boolean = false): Unit = {
    dut.io.redirect.valid.poke(true.B)
    dut.io.redirect.bits.robPtr.value.poke(idx.U)
    dut.io.redirect.bits.robPtr.flag.poke(flag.B)
    dut.io.redirect.bits.flushItself.poke(flushItself.B)
  }

  behavior of "IssueDequeueStage"

  it should "register issue payloads and sustain one uop per cycle" in {
    test(new IssueDequeueStage) { dut =>
      init(dut)
      dut.io.out.ready.poke(true.B)
      for (idx <- 1 to 20) {
        input(dut, idx)
        dut.io.in.ready.expect(true.B)
        dut.io.out.valid.expect((idx > 1).B)
        if (idx > 1) dut.io.out.bits.rob_ptr.value.expect((idx - 1).U)
        dut.clock.step()
      }
      dut.io.in.valid.poke(false.B)
      dut.io.out.bits.rob_ptr.value.expect(20.U)
      dut.clock.step()
      dut.io.out.valid.expect(false.B)
    }
  }

  it should "buffer a second uop and never bypass downstream ready to input ready" in {
    test(new IssueDequeueStage) { dut =>
      init(dut)
      input(dut, 4)
      dut.clock.step()
      input(dut, 6)
      dut.io.in.ready.expect(true.B)
      dut.io.out.bits.rob_ptr.value.expect(4.U)
      dut.clock.step()
      input(dut, 8)
      for (_ <- 0 until 4) {
        dut.io.in.ready.expect(false.B)
        dut.io.out.bits.rob_ptr.value.expect(4.U)
        dut.clock.step()
      }
      dut.io.out.ready.poke(true.B)
      dut.io.in.ready.expect(false.B)
      dut.clock.step()
      dut.io.out.bits.rob_ptr.value.expect(6.U)
      dut.io.in.ready.expect(true.B)
      dut.clock.step()
      dut.io.in.valid.poke(false.B)
      dut.io.out.bits.rob_ptr.value.expect(8.U)
      dut.clock.step()
      dut.io.out.valid.expect(false.B)
    }
  }

  it should "kill a younger tail without discarding a stalled older head" in {
    test(new IssueDequeueStage) { dut =>
      init(dut)
      input(dut, 4)
      dut.clock.step()
      input(dut, 10)
      dut.clock.step()
      dut.io.in.valid.poke(false.B)
      redirect(dut, 6)
      dut.io.out.valid.expect(true.B)
      dut.io.out.bits.rob_ptr.value.expect(4.U)
      dut.io.in.ready.expect(false.B)
      dut.clock.step()
      dut.io.redirect.valid.poke(false.B)
      dut.io.in.ready.expect(true.B)
      dut.io.out.bits.rob_ptr.value.expect(4.U)
      dut.clock.step(3)
      dut.io.out.valid.expect(true.B)
    }
  }

  it should "preserve an older tail when a younger head is flushed" in {
    test(new IssueDequeueStage) { dut =>
      init(dut)
      input(dut, 10)
      dut.clock.step()
      input(dut, 4)
      dut.clock.step()
      dut.io.in.valid.poke(false.B)
      redirect(dut, 6)
      dut.io.out.valid.expect(false.B)
      dut.clock.step()
      dut.io.redirect.valid.poke(false.B)
      dut.io.out.valid.expect(true.B)
      dut.io.out.bits.rob_ptr.value.expect(4.U)
      dut.io.in.ready.expect(true.B)
    }
  }

  it should "discard killed inputs and honor flush-itself" in {
    test(new IssueDequeueStage) { dut =>
      init(dut)
      redirect(dut, 6)
      input(dut, 10)
      dut.io.in.ready.expect(true.B)
      dut.clock.step()
      dut.io.out.valid.expect(false.B)
      input(dut, 6)
      dut.clock.step()
      dut.io.out.valid.expect(true.B)
      redirect(dut, 6, flushItself = true)
      dut.io.out.valid.expect(false.B)
      dut.clock.step()
      dut.io.in.valid.poke(false.B)
      dut.io.redirect.valid.poke(false.B)
      dut.io.out.valid.expect(false.B)
    }
  }

  it should "compare ROB ages correctly across pointer wrap" in {
    test(new IssueDequeueStage) { dut =>
      init(dut)
      input(dut, 2, flag = true)
      dut.clock.step()
      input(dut, 28)
      dut.clock.step()
      dut.io.in.valid.poke(false.B)
      redirect(dut, 30)
      dut.io.out.valid.expect(false.B)
      dut.clock.step()
      dut.io.redirect.valid.poke(false.B)
      dut.io.out.valid.expect(true.B)
      dut.io.out.bits.rob_ptr.value.expect(28.U)
      dut.io.out.bits.rob_ptr.flag.expect(false.B)
    }
  }

  it should "match a queue scoreboard under random stalls and independent flushes" in {
    test(new IssueDequeueStage) { dut =>
      init(dut)
      val random = new scala.util.Random(0x425255)
      var pending = Vector.empty[(Int, Int)]
      for (id <- 1 to 800) {
        val idx = 1 + random.nextInt(15)
        val valid = random.nextBoolean()
        val ready = random.nextBoolean()
        val flush = random.nextInt(7) == 0
        val flushIdx = random.nextInt(16)
        val flushSelf = random.nextBoolean()
        def killed(value: Int): Boolean =
          flush && (value > flushIdx || (flushSelf && value == flushIdx))

        input(dut, idx, id = id)
        dut.io.in.valid.poke(valid.B)
        dut.io.out.ready.poke(ready.B)
        dut.io.redirect.valid.poke(flush.B)
        dut.io.redirect.bits.robPtr.value.poke(flushIdx.U)
        dut.io.redirect.bits.flushItself.poke(flushSelf.B)
        val inputReady = pending.size < 2
        val outputValid = pending.headOption.exists(x => !killed(x._1))
        dut.io.in.ready.expect(inputReady.B)
        dut.io.out.valid.expect(outputValid.B)
        if (outputValid) {
          val (outIdx, outId) = pending.head
          dut.io.out.bits.pc.expect((0x80000000L + outId * 4L + outIdx).U)
          dut.io.out.bits.prs1.expect(((outIdx + outId) % 128).U)
        }
        val survivors = pending.zipWithIndex.filter { case ((value, _), pos) =>
          !killed(value) && !(pos == 0 && outputValid && ready)
        }.map(_._1)
        pending = survivors ++ (if (inputReady && valid && !killed(idx)) Vector((idx, id)) else Vector.empty)
        dut.clock.step()
      }
      dut.io.in.valid.poke(false.B)
      dut.io.redirect.valid.poke(false.B)
      dut.io.out.ready.poke(true.B)
      for ((idx, id) <- pending) {
        dut.io.out.valid.expect(true.B)
        dut.io.out.bits.pc.expect((0x80000000L + id * 4L + idx).U)
        dut.clock.step()
      }
      dut.io.out.valid.expect(false.B)
    }
  }
}
