package superscalar.backend.datapath

import chisel3._
import chisel3.util._
import chiseltest._
import firrtl2.options.TargetDirAnnotation
import org.chipsalliance.cde.config.Parameters
import org.scalatest.flatspec.AnyFlatSpec
import superscalar.RedirectBundle
import superscalar.backend.{exu, regfile}
import superscalar.common._

class MemRegisterReadStageHarness(implicit p: Parameters) extends SSModule {
  val io = IO(new Bundle {
    val in = Flipped(Decoupled(new regfile.RegisterReadResp))
    val out = Decoupled(new exu.RegisterReadResp)
    val redirect = Flipped(Valid(new RedirectBundle))
  })
  MemRegisterReadStage.connect(io.in, io.out, io.redirect)
}

class MemRegisterReadStageTest extends AnyFlatSpec with ChiselScalatestTester {
  implicit val p: Parameters = Parameters.empty.alterPartial {
    case SSCoreParamsKey => SSCoreParams(enableDifftest = false)
  }

  private case class Request(id: Int, rob: Int = 10, flag: Boolean = false,
                             agen: Boolean = true, dgen: Boolean = false) {
    val operands = Seq(0x12340000L + id, 0x56780000L + id, 0x9abc0000L + id)
  }
  private case class Cut(rob: Int, flag: Boolean = false, itself: Boolean = false) {
    def kills(req: Request): Boolean =
      ((flag != req.flag) ^ (rob < req.rob)) ||
        (itself && flag == req.flag && rob == req.rob)
  }

  private def zero(data: Data): Unit = data match {
    case value: Bool => value.poke(false.B)
    case value: UInt => value.poke(0.U)
    case value: SInt => value.poke(0.S)
    case record: Record => record.elements.values.foreach(zero)
    case vector: Vec[_] => vector.foreach(zero)
  }

  private class Driver(dut: MemRegisterReadStageHarness) {
    var pending = Vector.empty[Request]
    var delivered = Vector.empty[Int]
    var accepted = 0
    var peakPending = 0

    def reset(): Unit = {
      zero(dut.io.in.bits)
      zero(dut.io.redirect)
      dut.io.in.valid.poke(false.B)
      dut.io.out.ready.poke(true.B)
      dut.reset.poke(true.B)
      dut.clock.step(2)
      dut.reset.poke(false.B)
      pending = Vector.empty
      dut.io.out.valid.expect(false.B)
    }

    def tick(input: Option[Request], ready: Boolean,
             cut: Option[Cut] = None): Boolean = {
      dut.io.in.valid.poke(input.nonEmpty.B)
      input.foreach { req =>
        dut.io.in.bits.prs1_data.poke(req.operands(0).U)
        dut.io.in.bits.prs2_data.poke(req.operands(1).U)
        dut.io.in.bits.prs3_data.poke(req.operands(2).U)
        dut.io.in.bits.uop.pc.poke((0x80000000L + req.id * 4L).U)
        dut.io.in.bits.uop.inst.poke((0x1000L + req.id).U)
        dut.io.in.bits.uop.rob_ptr.value.poke(req.rob.U)
        dut.io.in.bits.uop.rob_ptr.flag.poke(req.flag.B)
        dut.io.in.bits.uop.iw_issued_partial_agen.poke(req.agen.B)
        dut.io.in.bits.uop.iw_issued_partial_dgen.poke(req.dgen.B)
      }
      dut.io.redirect.valid.poke(cut.nonEmpty.B)
      cut.foreach { redir =>
        dut.io.redirect.bits.rob_ptr.value.poke(redir.rob.U)
        dut.io.redirect.bits.rob_ptr.flag.poke(redir.flag.B)
        dut.io.redirect.bits.flush_itself.poke(redir.itself.B)
      }
      pending = pending.filterNot(req => cut.exists(_.kills(req)))

      // A current downstream-ready change must never propagate upstream.
      dut.io.out.ready.poke(false.B)
      val inputReady = dut.io.in.ready.peek().litToBoolean
      dut.io.out.ready.poke(true.B)
      dut.io.in.ready.expect(inputReady.B)
      dut.io.out.ready.poke(ready.B)

      if (dut.io.out.valid.peek().litToBoolean) {
        assert(pending.nonEmpty, "Unexpected, duplicated or flushed output")
        val req = pending.head
        dut.io.out.bits.prs1_data.expect(req.operands(0).U)
        dut.io.out.bits.prs2_data.expect(req.operands(1).U)
        dut.io.out.bits.prs3_data.expect(req.operands(2).U)
        dut.io.out.bits.uop.pc.expect((0x80000000L + req.id * 4L).U)
        dut.io.out.bits.uop.inst.expect((0x1000L + req.id).U)
        dut.io.out.bits.uop.rob_ptr.value.expect(req.rob.U)
        dut.io.out.bits.uop.rob_ptr.flag.expect(req.flag.B)
        dut.io.out.bits.uop.iw_issued_partial_agen.expect(req.agen.B)
        dut.io.out.bits.uop.iw_issued_partial_dgen.expect(req.dgen.B)
        if (ready) {
          delivered :+= req.id
          pending = pending.tail
        }
      }
      if (inputReady) {
        input.filterNot(req => cut.exists(_.kills(req))).foreach { req =>
          pending :+= req
          accepted += 1
        }
      }
      peakPending = peakPending.max(pending.size)
      assert(pending.size <= 2, "Slice accepted more than two resident requests")
      dut.clock.step()
      inputReady
    }

    def drain(): Unit = {
      for (_ <- 0 until 5) tick(None, ready = true)
      assert(pending.isEmpty, "Accepted requests failed to drain")
      dut.io.out.valid.expect(false.B)
    }
  }

  private def target(name: String) =
    Seq(TargetDirAnnotation(s"build/mem-ready-slice-20261112/unit/$name"))

  behavior of "MEM Forward + Backward register-read slice"

  it should "keep one cycle latency and sustain one request every cycle" in {
    test(new MemRegisterReadStageHarness).withAnnotations(target("throughput")) { dut =>
      val d = new Driver(dut)
      d.reset()
      for (id <- 0 until 40) {
        dut.io.out.valid.expect((id != 0).B)
        assert(d.tick(Some(Request(id)), ready = true))
      }
      d.drain()
      assert(d.delivered == (0 until 40).toVector)
    }
  }

  it should "save the final admitted request on an abrupt stall and preserve store subops" in {
    test(new MemRegisterReadStageHarness).withAnnotations(target("abrupt-stall")) { dut =>
      val d = new Driver(dut)
      d.reset()
      assert(d.tick(Some(Request(1)), ready = true))
      assert(d.tick(Some(Request(2, agen = false, dgen = true)), ready = false))
      for (_ <- 0 until 4) assert(!d.tick(Some(Request(3)), ready = false))
      assert(d.peakPending == 2)
      assert(!d.tick(Some(Request(3)), ready = true))
      assert(d.tick(Some(Request(3)), ready = true))
      d.drain()
      assert(d.delivered == Vector(1, 2, 3))
    }
  }

  it should "kill each resident slot independently while retaining older requests" in {
    test(new MemRegisterReadStageHarness).withAnnotations(target("selective-redirect")) { dut =>
      val d = new Driver(dut)
      d.reset()
      d.tick(Some(Request(1, rob = 4)), ready = true)
      d.tick(Some(Request(2, rob = 12)), ready = false)
      d.tick(None, ready = false, cut = Some(Cut(8))) // Kill Forward, retain skid.
      d.drain()
      assert(d.delivered == Vector(1))

      d.tick(Some(Request(3, rob = 12)), ready = true)
      d.tick(Some(Request(4, rob = 4)), ready = false)
      d.tick(None, ready = false, cut = Some(Cut(8))) // Kill skid, retain Forward.
      d.drain()
      assert(d.delivered == Vector(1, 4))
    }
  }

  it should "drop killed inputs and both resident requests without a wrong path transfer" in {
    test(new MemRegisterReadStageHarness).withAnnotations(target("redirect-handshakes")) { dut =>
      val d = new Driver(dut)
      d.reset()
      d.tick(Some(Request(1, rob = 12)), ready = true)
      d.tick(Some(Request(2, rob = 14)), ready = false)
      d.tick(Some(Request(3, rob = 16)), ready = true, cut = Some(Cut(8)))
      d.drain()
      assert(d.delivered.isEmpty)
      d.tick(Some(Request(4, rob = 8)), ready = true, cut = Some(Cut(8, itself = true)))
      d.tick(Some(Request(5, rob = 8)), ready = true, cut = Some(Cut(8)))
      d.drain()
      assert(d.delivered == Vector(5))
    }
  }

  it should "handle ROB wraparound and a surviving input during redirect" in {
    test(new MemRegisterReadStageHarness).withAnnotations(target("redirect-wrap")) { dut =>
      val d = new Driver(dut)
      d.reset()
      d.tick(Some(Request(1, rob = 31)), ready = true)
      d.tick(Some(Request(2, rob = 0, flag = true)), ready = false)
      d.tick(None, ready = false, cut = Some(Cut(31)))
      d.drain()
      assert(d.delivered == Vector(1))

      d.tick(Some(Request(3, rob = 12)), ready = true)
      d.tick(Some(Request(4, rob = 4)), ready = true, cut = Some(Cut(8)))
      d.drain()
      assert(d.delivered == Vector(1, 4))
    }
  }

  it should "reset a full slice without leaking either old request" in {
    test(new MemRegisterReadStageHarness).withAnnotations(target("reset-full")) { dut =>
      val d = new Driver(dut)
      d.reset()
      d.tick(Some(Request(1)), ready = true)
      d.tick(Some(Request(2)), ready = false)
      assert(d.pending.size == 2)
      d.reset()
      d.tick(Some(Request(3)), ready = true)
      d.drain()
      assert(d.delivered == Vector(3))
    }
  }

  it should "preserve accepted payloads through random stalls and redirects" in {
    test(new MemRegisterReadStageHarness).withAnnotations(target("random")) { dut =>
      val d = new Driver(dut)
      d.reset()
      val random = new scala.util.Random(620498057L)
      var nextId = 0
      var source = Option.empty[Request]
      for (cycle <- 0 until 500) {
        if (source.isEmpty && random.nextInt(4) != 0) {
          source = Some(Request(nextId, rob = random.nextInt(24),
            agen = nextId % 2 == 0, dgen = nextId % 2 != 0))
          nextId += 1
        }
        val cut = if (cycle % 37 == 19) Some(Cut(random.nextInt(24), itself = random.nextBoolean()))
          else None
        val accepted = d.tick(source, ready = random.nextInt(4) != 0, cut = cut)
        if (accepted || source.exists(req => cut.exists(_.kills(req)))) source = None
      }
      source.foreach { req =>
        var sent = false
        while (!sent) sent = d.tick(Some(req), ready = true)
      }
      d.drain()
      assert(d.peakPending == 2)
      assert(d.delivered.distinct.size == d.delivered.size)
      assert(d.delivered.size > 100)
    }
  }
}
