package superscalar.lsu

import chisel3._
import chisel3.util._
import chiseltest._
import chiseltest.simulator.VerilatorBackendAnnotation
import firrtl2.options.TargetDirAnnotation
import org.chipsalliance.cde.config.Parameters
import org.scalatest.flatspec.AnyFlatSpec
import superscalar.RedirectBundle
import superscalar.backend.{exu, regfile}
import superscalar.backend.BackendBundles.ExuOutBundle
import superscalar.backend.datapath.MemRegisterReadStage
import superscalar.common._
import scala.collection.mutable
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Paths}

/** Real split-store/replay datapath; identity TLB and a fixed, always-hit cache word. */
class LSUBoundaryHarness(implicit p: Parameters) extends SSModule {
  val io = IO(new Bundle {
    val in = Flipped(Decoupled(new regfile.RegisterReadResp))
    val allocate = Flipped(Valid(new MicroOp))
    val store_commit = Flipped(Valid(new StoreQueueCommitReq))
    val load_commit = Flipped(Valid(new LoadQueueCommitReq))
    val redirect = Flipped(Valid(new RedirectBundle))
    val tag_ready = Input(Bool())
    val data_ready = Input(Bool())
    val deny_read = Input(Bool())
    val load_wb = Decoupled(new ExuOutBundle)
    val store_wb = Decoupled(new ExuOutBundle)
    val drained = Decoupled(new SBufferEnqReq)
    val sq_next = Output(new StqPtr)
    val lq_next = Output(new LdqPtr)
    val sq_free = Output(UInt(log2Ceil(ssParams.storeQueueSize + 1).W))
    val lq_free = Output(UInt(log2Ceil(ssParams.loadQueueSize + 1).W))
    val sq_empty = Output(Bool())
    val update = Output(Valid(new LoadQueueUpdateReq))
    val replay = Output(Valid(new LoadReplayReq))
    val transferred = Output(Valid(new exu.MemoryRequest))
    val store_recovery = Output(Valid(new RedirectBundle))
    val forward = Output(Valid(new Bundle {
      val mask = UInt(8.W)
      val ready = UInt(8.W)
    }))
  })
  val sq = Module(new StoreQueue(ssParams.storeQueueSize))
  val lq = Module(new LoadQueue(ssParams.loadQueueSize))
  val load = Module(new LoadUnit)
  val store = Module(new StoreUnit)
  val mem = Wire(Decoupled(new exu.RegisterReadResp))
  MemRegisterReadStage.connect(io.in, mem, io.redirect)
  val request = Wire(new exu.MemoryRequest)
  request.uop := mem.bits.uop
  request.vaddr := mem.bits.prs1_data
  request.paddr := 0.U
  request.paddr_valid := false.B
  request.data := mem.bits.prs2_data
  val is_load = mem.bits.uop.uses_ldq
  val is_agen = mem.bits.uop.uses_stq && mem.bits.uop.iw_issued_partial_agen
  val is_dgen = mem.bits.uop.uses_stq && mem.bits.uop.iw_issued_partial_dgen
  load.io.mem_req.bits := request
  load.io.mem_req.valid := mem.valid && is_load
  store.io.mem_req.bits := request
  store.io.mem_req.valid := mem.valid && is_agen
  sq.io.update_data(0).valid := mem.valid && is_dgen
  sq.io.update_data(0).bits.stq_idx := mem.bits.uop.stq_ptr.value
  sq.io.update_data(0).bits.data := mem.bits.prs2_data
  mem.ready := Mux(is_load, load.io.mem_req.ready,
    Mux(is_agen, store.io.mem_req.ready, sq.io.update_data(0).ready))
  io.transferred.valid := mem.fire
  io.transferred.bits := request
  io.load_wb <> load.io.write_back
  io.store_wb <> store.io.write_back
  io.drained <> sq.io.sbuffer
  io.sq_next := sq.io.allocate_resp.stq_ptr
  io.lq_next := lq.io.allocate_resp.ldq_ptr
  io.sq_free := sq.io.allocate_resp.stq_num
  io.lq_free := lq.io.allocate_resp.ldq_num
  io.sq_empty := sq.io.empty
  for (i <- 0 until ssParams.dispatchWidth) {
    sq.io.allocate(i).bits := io.allocate.bits
    lq.io.allocate(i).bits := io.allocate.bits
    sq.io.allocate(i).valid := io.allocate.valid && io.allocate.bits.uses_stq && (i == 0).B
    lq.io.allocate(i).valid := io.allocate.valid && io.allocate.bits.uses_ldq && (i == 0).B
  }
  for (i <- 0 until ssParams.commitWidth) {
    sq.io.commit(i).bits := io.store_commit.bits
    lq.io.commit(i).bits := io.load_commit.bits
    sq.io.commit(i).valid := io.store_commit.valid && (i == 0).B
    lq.io.commit(i).valid := io.load_commit.valid && (i == 0).B
  }
  sq.io.uncache.ready := false.B
  sq.io.replay <> store.io.replay
  sq.io.update_addr(0) <> store.io.sq.update_addr
  sq.io.forward(0) <> load.io.store_forward
  lq.io.update(0) <> load.io.lq.update
  lq.io.replay <> load.io.replay
  lq.io.from_store_queue := sq.io.to_load_queue
  lq.io.raw_check(0) <> store.io.lq_raw
  lq.io.raw_in_flight(0) := load.io.raw_in_flight
  load.io.store_conflict(0) := store.io.load_conflict
  io.store_recovery := store.io.sq.redirect
  sq.io.redirect := io.redirect
  lq.io.redirect := io.redirect
  load.io.redirect := io.redirect
  load.io.rob_head := 0.U.asTypeOf(load.io.rob_head)
  store.io.redirect := io.redirect
  sq.io.tlb_wakeup := 0.U.asTypeOf(sq.io.tlb_wakeup)
  lq.io.tlb_wakeup := 0.U.asTypeOf(lq.io.tlb_wakeup)
  lq.io.mshr_ready := 0.U.asTypeOf(lq.io.mshr_ready)
  lq.io.rob_head := 0.U.asTypeOf(lq.io.rob_head)
  sq.io.debug_snapshot := false.B
  lq.io.debug_snapshot := false.B
  lq.io.uncache_reqs.foreach { r => r.valid := false.B; r.bits := 0.U.asTypeOf(r.bits) }
  lq.io.uncache_write_back.foreach(_.ready := true.B)
  lq.io.uncache.req.ready := true.B
  lq.io.uncache.resp.valid := false.B
  lq.io.uncache.resp.bits := 0.U.asTypeOf(lq.io.uncache.resp.bits)
  load.io.uncache.ready := true.B
  for (tlb <- Seq(load.io.tlb, store.io.tlb)) {
    tlb.req.ready := true.B
    tlb.resp := 0.U.asTypeOf(tlb.resp)
    tlb.resp.paddr := RegEnable(tlb.req.bits.vaddr, tlb.req.fire)
    tlb.resp.cacheable := true.B
    tlb.resp.pmp_valid := RegNext(RegNext(tlb.req.fire, false.B), false.B)
    tlb.resp.pmp_cacheable := true.B
  }
  load.io.dcache.from_dcache := 0.U.asTypeOf(load.io.dcache.from_dcache)
  load.io.dcache.from_dcache.s0_ready := io.tag_ready
  load.io.dcache.from_dcache.s1_ready := io.data_ready
  load.io.dcache.from_dcache.s2_hit := true.B
  load.io.dcache.from_dcache.s2_data := "h8877665544332211".U
  load.io.dcache.from_dcache.s2_data_array_conflict :=
    RegNext(load.io.store_forward.req.fire && io.deny_read, false.B)
  io.update.valid := load.io.lq.update.fire
  io.update.bits := load.io.lq.update.bits
  io.replay.valid := lq.io.replay.fire
  io.replay.bits := lq.io.replay.bits
  io.forward.valid := load.io.store_forward.resp.fire
  io.forward.bits.mask := load.io.store_forward.resp.bits.mask
  io.forward.bits.ready := load.io.store_forward.resp.bits.data_ready.asUInt
}

class LSUBoundaryIntegrationTest extends AnyFlatSpec with ChiselScalatestTester {
  implicit val p: Parameters = Parameters.empty.alterPartial {
    case SSCoreParamsKey => SSCoreParams(enableDifftest = false)
  }
  private val sqSize = p(SSCoreParamsKey).storeQueueSize
  private val lqSize = p(SSCoreParamsKey).loadQueueSize
  private val robSize = p(SSCoreParamsKey).robSize
  private val mask64 = (BigInt(1) << 64) - 1
  private val root = sys.env.getOrElse("LSU_TEST_OUT", "build/lsu-boundary-20261127")
  private val defaultSeeds = Seq(0x5a17L, 0x10203040L, 0x6d656dL, 0xdeadbeefL)
  private val seeds = sys.env.get("LSU_TEST_SEEDS")
    .map(_.split(",").toSeq.map(java.lang.Long.decode(_).longValue)).getOrElse(defaultSeeds)
  private def zero(data: Data): Unit = data match {
    case b: Bool => b.poke(false.B)
    case u: UInt => u.poke(0.U)
    case r: Record => r.elements.values.foreach(zero)
    case v: Vec[_] => v.foreach(zero)
  }
  private case class Op(id: Int, rob: Int, sq: Int, lq: Int, address: Int,
      size: Int, data: BigInt, signed: Boolean, store: Boolean)

  private class Driver(val dut: LSUBoundaryHarness, seed: Long) {
    val rng = new scala.util.Random(seed)
    val timingSeed = sys.env.get("LSU_TIMING_SEED")
      .map(java.lang.Long.decode(_).longValue).getOrElse(seed ^ 0x74696d696e67L)
    private val timing = new scala.util.Random(timingSeed)
    val coverage = mutable.Map.empty[String, Int].withDefaultValue(0)
    val stores = mutable.ArrayBuffer.empty[Op]
    val loads = mutable.ArrayBuffer.empty[Op]
    val completed = mutable.Set.empty[Int]
    val agenDone = mutable.Set.empty[Int]
    val dgenDone = mutable.Set.empty[Int]
    val killed = mutable.Set.empty[Int]
    val provisional = mutable.Set.empty[Int]
    val trace = mutable.Queue.empty[String]
    var sqTail = 0
    var sqHead = 0
    var lqTail = 0
    var lqHead = 0
    var nextRob = 0
    var nextId = 1
    var cycles = 0
    var chaos = false
    var drain = false
    var forceDenied = false
    var blockTag = false
    var blockWriteback = false
    var expectedRecovery = Option.empty[Op]
    def hit(name: String): Unit = coverage(name) += 1
    def bit(b: Bool): Boolean = b.peek().litToBoolean
    def setPtr(ptr: StqPtr, value: Int): Unit = {
      ptr.value.poke((value % sqSize).U)
      ptr.flag.poke(((value / sqSize) % 2 != 0).B)
    }
    def setLq(ptr: LdqPtr, value: Int): Unit = {
      ptr.value.poke((value % lqSize).U)
      ptr.flag.poke(((value / lqSize) % 2 != 0).B)
    }
    def uop(u: MicroOp, op: Op, kind: String): Unit = {
      zero(u)
      u.pc.poke((0x80000000L + op.id * 4).U)
      u.rob_ptr.value.poke((op.rob % robSize).U)
      u.rob_ptr.flag.poke(((op.rob / robSize) % 2 != 0).B)
      setPtr(u.stq_ptr, op.sq)
      setLq(u.ldq_ptr, op.lq)
      u.mem_size.poke(op.size.U)
      u.mem_signed.poke(op.signed.B)
      u.uses_stq.poke(op.store.B)
      u.uses_ldq.poke((!op.store).B)
      u.iw_issued_partial_agen.poke((kind == "agen").B)
      u.iw_issued_partial_dgen.poke((kind == "dgen").B)
    }
    def initialize(): Unit = {
      zero(dut.io.in.bits); zero(dut.io.allocate.bits)
      zero(dut.io.redirect); zero(dut.io.load_commit); zero(dut.io.store_commit)
      dut.io.in.valid.poke(false.B); dut.io.allocate.valid.poke(false.B)
      dut.io.tag_ready.poke(true.B); dut.io.data_ready.poke(true.B)
      dut.io.deny_read.poke(false.B); dut.io.load_wb.ready.poke(true.B)
      dut.io.store_wb.ready.poke(true.B); dut.io.drained.ready.poke(false.B)
      dut.clock.setTimeout(200000)
      dut.reset.poke(true.B); dut.clock.step(3); dut.reset.poke(false.B)
    }
    def expected(op: Op): BigInt = {
      var data = BigInt(0)
      for (byte <- 0 until (1 << op.size)) {
        val address = op.address + byte
        val source = if (provisional(op.id)) None else stores.filter(s => s.rob < op.rob &&
          address >= s.address && address < s.address + (1 << s.size)).lastOption
        val value = source.map(s => ((s.data >> (8 * (address - s.address))) & 255).toInt)
          .getOrElse(((BigInt("8877665544332211", 16) >> (8 * (address % 8))) & 255).toInt)
        data |= BigInt(value) << (8 * byte)
      }
      val width = 8 * (1 << op.size)
      if (op.signed && data.testBit(width - 1)) (data - (BigInt(1) << width)) & mask64 else data
    }
    def id(pc: UInt): Int = ((pc.peek().litValue - BigInt("80000000", 16)) / 4).toInt
    def step(): Boolean = {
      val fair = cycles % 5 == 0
      dut.io.tag_ready.poke((!blockTag && (!chaos || fair || timing.nextInt(4) != 0)).B)
      dut.io.data_ready.poke((!chaos || fair || timing.nextInt(3) != 0).B)
      dut.io.deny_read.poke((forceDenied || (chaos && !fair && timing.nextInt(5) == 0)).B)
      dut.io.load_wb.ready.poke((!blockWriteback && (!chaos || fair || timing.nextBoolean())).B)
      dut.io.store_wb.ready.poke((!chaos || fair || timing.nextInt(4) != 0).B)
      dut.io.drained.ready.poke(drain.B)
      val inputAccepted = bit(dut.io.in.valid) && bit(dut.io.in.ready)
      val line = s"cycle=$cycles in=${bit(dut.io.in.valid)}/${bit(dut.io.in.ready)} " +
        s"sq=$sqHead/$sqTail lq=$lqHead/$lqTail replay=${bit(dut.io.replay.valid)} " +
        s"update=${bit(dut.io.update.valid)} completed=${completed.toSeq.sorted.mkString(",")}"
      trace.enqueue(line); if (trace.size > 80) trace.dequeue()
      withClue(s"seed=$seed $line\n") {
        if (bit(dut.io.transferred.valid) && bit(dut.io.transferred.bits.uop.iw_issued_partial_dgen)) {
          val uid = id(dut.io.transferred.bits.uop.pc)
          assert(!killed(uid), s"flushed DGEN $uid reached SQ")
          assert(dgenDone.add(uid), s"duplicate DGEN $uid")
          hit("dgen-transfers")
        }
        if (bit(dut.io.load_wb.valid) && bit(dut.io.load_wb.ready)) {
          val uid = id(dut.io.load_wb.bits.uop.pc)
          assert(!killed(uid), s"flushed load $uid completed")
          val op = loads.find(_.id == uid).getOrElse(fail(s"unknown load completion $uid"))
          assert(completed.add(uid), s"duplicate load completion $uid")
          dut.io.load_wb.bits.exception.expect(false.B)
          dut.io.load_wb.bits.data.expect(expected(op).U)
          hit(s"load-size-${op.size}"); hit(if (op.signed) "signed-load" else "unsigned-load")
        }
        if (bit(dut.io.store_wb.valid) && bit(dut.io.store_wb.ready)) {
          val uid = id(dut.io.store_wb.bits.uop.pc)
          assert(!killed(uid), s"flushed AGEN $uid completed")
          assert(agenDone.add(uid), s"duplicate AGEN completion $uid")
          dut.io.store_wb.bits.exception.expect(false.B)
        }
        if (bit(dut.io.drained.valid) && drain) {
          val op = stores.find(_.sq == sqHead).getOrElse(fail(s"unknown SQ drain $sqHead"))
          assert(agenDone(op.id) && dgenDone(op.id), s"incomplete store drained: $op")
          dut.io.drained.bits.paddr.expect(op.address.U)
          dut.io.drained.bits.data.expect(op.data.U)
          dut.io.drained.bits.mask.expect(((1 << (1 << op.size)) - 1).U)
          sqHead += 1
          hit("drained-stores")
        }
        if (bit(dut.io.replay.valid)) hit("accepted-replays")
        if (bit(dut.io.store_recovery.valid)) {
          val victim = expectedRecovery.getOrElse(fail("spurious RAW recovery without a late store address"))
          dut.io.store_recovery.bits.target.expect((0x80000000L + victim.id * 4).U)
          dut.io.store_recovery.bits.ldq_ptr.value.expect((victim.lq % lqSize).U)
          dut.io.store_recovery.bits.ldq_ptr.flag.expect(((victim.lq / lqSize) % 2 != 0).B)
          dut.io.store_recovery.bits.rob_ptr.value.expect((victim.rob % robSize).U)
          dut.io.store_recovery.bits.rob_ptr.flag.expect(((victim.rob / robSize) % 2 != 0).B)
          dut.io.store_recovery.bits.stq_ptr.value.expect((victim.sq % sqSize).U)
          dut.io.store_recovery.bits.flush_itself.expect(true.B)
          hit("raw-recovery")
        }
        if (bit(dut.io.update.valid) && bit(dut.io.update.bits.need_replay))
          hit(s"replay-cause-${dut.io.update.bits.replay_case.peek().litValue}")
        if (bit(dut.io.forward.valid)) {
          val mask = dut.io.forward.bits.mask.peek().litValue.toInt
          if (dut.io.forward.bits.ready.peek().litValue != 255) hit("unready-forward")
          if (mask != 0 && mask != 255) hit("partial-forward")
        }
        if (!bit(dut.io.in.ready)) hit("mem-backpressure")
        if (!bit(dut.io.load_wb.ready)) hit("writeback-backpressure")
        dut.clock.step()
      }
      cycles += 1
      inputAccepted
    }
    def idle(count: Int): Unit = for (_ <- 0 until count) step()
    def until(what: String, limit: Int = 180)(done: => Boolean): Unit = {
      var n = 0
      while (!done && n < limit) { step(); n += 1 }
      assert(done, s"seed=$seed cycle=$cycles timeout waiting for $what\n${trace.mkString("\n")}")
    }
    def allocate(isStore: Boolean, address: Int, size: Int, data: BigInt = 0,
        signed: Boolean = false): Op = {
      val op = Op(nextId, nextRob, sqTail, lqTail, address, size, data & mask64, signed, isStore)
      nextId += 1; nextRob += 1
      if (isStore) {
        assert(dut.io.sq_free.peek().litValue > 0, "SQ allocation must have credit")
        setPtrCheck(dut.io.sq_next, sqTail)
        stores += op
        hit(s"sq-start-${sqTail % (2 * sqSize)}")
      } else {
        assert(dut.io.lq_free.peek().litValue > 0, "LQ allocation must have credit")
        dut.io.lq_next.value.expect((lqTail % lqSize).U)
        loads += op
      }
      uop(dut.io.allocate.bits, op, "")
      dut.io.allocate.valid.poke(true.B); step(); dut.io.allocate.valid.poke(false.B)
      if (isStore) sqTail += 1 else lqTail += 1
      op
    }
    def setPtrCheck(ptr: StqPtr, value: Int): Unit = {
      ptr.value.expect((value % sqSize).U)
      ptr.flag.expect(((value / sqSize) % 2 != 0).B)
    }
    def send(op: Op, kind: String = "load"): Unit = {
      zero(dut.io.in.bits)
      uop(dut.io.in.bits.uop, op, kind)
      dut.io.in.bits.prs1_data.poke(op.address.U)
      dut.io.in.bits.prs2_data.poke(op.data.U)
      dut.io.in.valid.poke(true.B)
      var accepted = false
      var n = 0
      while (!accepted && n < 100) { accepted = step(); n += 1 }
      dut.io.in.valid.poke(false.B)
      assert(accepted, s"seed=$seed request stuck: $kind $op\n${trace.mkString("\n")}")
    }
    def markCommitted(): Unit = {
      until("store AGEN writebacks")(stores.filter(_.sq >= sqHead).forall(s => agenDone(s.id)))
      for (s <- stores.filter(_.sq >= sqHead)) {
        dut.io.store_commit.valid.poke(true.B)
        dut.io.store_commit.bits.stq_idx.poke((s.sq % sqSize).U)
        step()
      }
      dut.io.store_commit.valid.poke(false.B)
    }
    def finish(): Unit = {
      chaos = false
      until("all surviving loads")(loads.forall(l => completed(l.id) || killed(l.id)))
      for (l <- loads.filterNot(l => killed(l.id))) {
        dut.io.load_commit.valid.poke(true.B)
        dut.io.load_commit.bits.lq_idx.poke((l.lq % lqSize).U)
        step(); lqHead += 1
      }
      dut.io.load_commit.valid.poke(false.B)
      markCommitted()
      drain = true
      until("SQ drain")(sqHead == sqTail)
      idle(8)
      dut.io.sq_empty.expect(true.B)
      dut.io.sq_free.expect(sqSize.U)
      dut.io.lq_free.expect(lqSize.U)
      drain = false
      stores.clear(); loads.clear()
      hit("fully-drained")
    }
    def flushLoads(keep: Int = 0, allowCompleted: Boolean = false): Unit = {
      val victims = loads.filterNot(l => killed(l.id)).drop(keep)
      val first = victims.head
      assert(allowCompleted || victims.forall(l => !completed(l.id)), "victim already wrote back")
      dut.io.redirect.valid.poke(true.B)
      dut.io.redirect.bits.rob_ptr.value.poke((first.rob % robSize).U)
      dut.io.redirect.bits.rob_ptr.flag.poke(((first.rob / robSize) % 2 != 0).B)
      dut.io.redirect.bits.flush_itself.poke(true.B)
      setPtr(dut.io.redirect.bits.stq_ptr, sqTail)
      setLq(dut.io.redirect.bits.ldq_ptr, first.lq)
      victims.foreach(l => killed += l.id)
      step(); dut.io.redirect.valid.poke(false.B)
      lqTail = first.lq
      hit("flush-sleeping-loads")
      if (keep > 0) hit("flush-preserves-older-loads")
      idle(6)
    }
    def save(name: String): Unit = {
      val dir = Paths.get(root, name)
      Files.createDirectories(dir)
      val json = coverage.toSeq.sortBy(_._1).map { case (k, v) => s"\"$k\": $v" }.mkString("{\n", ",\n", "\n}\n")
      Files.write(dir.resolve("coverage.json"), json.getBytes(StandardCharsets.UTF_8))
      Files.write(dir.resolve("last-transactions.log"), trace.mkString("\n").getBytes(StandardCharsets.UTF_8))
      println(s"LSU seed=$seed timingSeed=$timingSeed cycles=$cycles ${coverage.toSeq.sorted.mkString(" ")}")
    }
  }

  private def run(name: String, seed: Long)(body: Driver => Unit): Unit = {
    val annotations = Seq(VerilatorBackendAnnotation, TargetDirAnnotation(s"$root/$name")) ++
      (if (sys.env.get("LSU_TEST_WAVE").contains("1")) Seq(WriteVcdAnnotation) else Seq.empty)
    test(new LSUBoundaryHarness).withAnnotations(annotations) { dut =>
      val d = new Driver(dut, seed)
      d.initialize()
      try body(d) finally d.save(name)
    }
  }

  behavior of "LSU shared MEM / real SQ-LQ forwarding and replay"

  private def episode(d: Driver, index: Int): Unit = {
    val size = (index / (2 * sqSize)) % 4
    val offset = (index % (8 >> size)) << size
    val start = d.sqTail % (2 * sqSize)
    val older = d.allocate(true, 0x1000, 3, BigInt(64, d.rng))
    val partial = d.allocate(true, 0x1000 + ((index + 1) % 8), 0, BigInt(8, d.rng))
    val other = d.allocate(true, 0x1008, 3, BigInt(64, d.rng))
    val dataFirst = (index % 2) == 0
    if (dataFirst) { d.send(partial, "dgen"); d.hit("data-before-address") }
    for (s <- Seq(older, partial, other)) d.send(s, "agen")
    if (!dataFirst) { d.send(partial, "dgen"); d.hit("address-before-data") }
    d.send(other, "dgen")
    d.markCommitted()
    val waitBefore = d.coverage("replay-cause-3")
    val ls = (0 until 3).map(i => d.allocate(false, 0x1000 + offset, size,
      signed = (index + i) % 2 == 0))
    ls.foreach(d.send(_))
    d.idle(12)
    if (d.coverage("replay-cause-3") > waitBefore)
      d.hit(s"waiting-start-$start-size-$size")
    val fresh = d.allocate(false, 0x1010, size, signed = true)
    d.send(fresh)
    d.send(older, "dgen")
    d.idle(12) // Keep timing perturbations active through actual load writebacks.
    d.finish()
  }

  it should "sweep every SQ slot and both generations with all scalar widths" in {
    run("integration-directed", 0x53514c51L) { d =>
      for (i <- 0 until 8 * sqSize) episode(d, i)
      for (position <- 0 until 2 * sqSize) assert(d.coverage(s"sq-start-$position") > 0)
      for (size <- 0 until 4) assert(d.coverage(s"load-size-$size") > 0)
      for (position <- 0 until 2 * sqSize; size <- 0 until 4)
        assert(d.coverage(s"waiting-start-$position-size-$size") > 0,
          s"SQ position/generation $position and load size $size never waited for store data")
      assert(d.coverage("unready-forward") > 0 && d.coverage("accepted-replays") > 0)
    }
  }

  for (seed <- seeds) {
    it should s"complete and drain under bounded cache and writeback stalls, seed $seed" in {
      run(s"integration-seed-$seed", seed) { d =>
        val episodes = sys.env.get("LSU_TEST_EPISODES").map(_.toInt).getOrElse(24)
        for (i <- 0 until episodes) { d.chaos = true; episode(d, i + d.rng.nextInt(64)) }
        assert(d.coverage("mem-backpressure") > 0)
        assert(d.coverage("writeback-backpressure") > 0)
        assert(d.coverage("fully-drained") == episodes)
      }
    }
  }

  it should "wake an equal-index older store with a full SQ and drain all entries once" in {
    run("integration-full", 0x66756c6cL) { d =>
      val ss = (0 until sqSize).map(i => d.allocate(true, 0x1000 + i * 8, 3, BigInt(i + 1)))
      d.dut.io.sq_free.expect(0.U)
      ss.foreach(s => d.send(s, "agen"))
      ss.tail.foreach(s => d.send(s, "dgen"))
      d.markCommitted()
      val ls = (0 until 3).map(_ => d.allocate(false, 0x1000, 3))
      ls.foreach(d.send(_)); d.idle(12)
      assert(d.completed.intersect(ls.map(_.id).toSet).isEmpty)
      assert(d.coverage("replay-cause-3") >= 3)
      d.send(d.allocate(false, 0x1080, 3))
      d.send(ss.head, "dgen")
      d.finish()
      assert(d.coverage("drained-stores") == sqSize)
    }
  }

  it should "discard sleeping loads on redirect and safely reuse their LQ slots" in {
    run("integration-flush", 0x666c757368L) { d =>
      for (_ <- 0 until 2 * sqSize) {
        val older = d.allocate(true, 0x1000, 3, BigInt(64, d.rng))
        d.send(older, "agen"); d.markCommitted()
        val wrong = (0 until 3).map(_ => d.allocate(false, 0x1000, 3))
        wrong.foreach(d.send(_)); d.idle(12)
        d.flushLoads()
        val right = (0 until 3).map(_ => d.allocate(false, 0x1000, 3))
        right.foreach(d.send(_)); d.idle(8)
        d.send(older, "dgen")
        d.finish()
      }
      assert(d.coverage("flush-sleeping-loads") == 2 * sqSize)
    }
  }

  it should "preserve older waiters while flushing younger requests still in the MEM slice" in {
    run("integration-selective-flush", 0x73656c656374L) { d =>
      for (_ <- 0 until 2 * sqSize) {
        val older = d.allocate(true, 0x1000, 3, BigInt(64, d.rng))
        d.send(older, "agen"); d.markCommitted()
        val waiting = (0 until 3).map(_ => d.allocate(false, 0x1000, 3))
        waiting.foreach(d.send(_)); d.idle(12)
        val resident = (0 until 2).map(_ => d.allocate(false, 0x1000, 3))
        d.send(resident.head)
        d.blockTag = true // Drop ready after the first request entered the Forward slot.
        d.send(resident(1)); d.idle(3)
        d.flushLoads(keep = 2)
        d.blockTag = false
        val replacements = (0 until 3).map(_ => d.allocate(false, 0x1000, 3))
        replacements.foreach(d.send(_)); d.idle(6)
        d.send(older, "dgen")
        d.finish()
      }
      assert(d.coverage("flush-preserves-older-loads") == 2 * sqSize)
      assert(d.coverage("mem-backpressure") > 0)
    }
  }

  it should "fill the LQ with real store-data waiters and recover all capacity" in {
    run("integration-full-lq", 0x6c7166756c6cL) { d =>
      val older = d.allocate(true, 0x1000, 3, BigInt("fedcba9876543210", 16))
      d.send(older, "agen"); d.markCommitted()
      val waiting = (0 until lqSize).map(_ => d.allocate(false, 0x1000, 3))
      waiting.foreach(d.send(_)); d.idle(12)
      d.dut.io.lq_free.expect(0.U)
      assert(d.completed.isEmpty)
      assert(d.coverage("replay-cause-3") == lqSize)
      d.send(older, "dgen")
      d.finish()
    }
  }

  it should "retry denied cache reads while full store forwarding can still complete" in {
    run("integration-cache-retry", 0x7265747279L) { d =>
      val older = d.allocate(true, 0x1000, 3, BigInt("ffeeddccbbaa9988", 16))
      d.send(older, "agen"); d.send(older, "dgen"); d.markCommitted()
      d.forceDenied = true
      val forwarded = d.allocate(false, 0x1000, 3)
      d.send(forwarded)
      val cached = d.allocate(false, 0x1010, 3)
      d.send(cached)
      d.idle(24)
      assert(d.completed(forwarded.id), "full forwarding must survive denied cache reads")
      assert(!d.completed(cached.id), "denied cache data must never write back")
      assert(d.coverage("replay-cause-5") > 1, "cache-only load must repeatedly retry")
      d.forceDenied = false
      d.chaos = true
      d.idle(16)
      d.finish()
    }
  }

  it should "retain replay results during a long writeback stall and finish after service resumes" in {
    run("integration-long-writeback", 0x6c6f6e67L) { d =>
      val older = d.allocate(true, 0x1000, 3, BigInt("8070605040302010", 16))
      d.send(older, "agen"); d.markCommitted()
      val waiting = (0 until 3).map(i => d.allocate(false, 0x1000 + i * 2, 1, signed = true))
      waiting.foreach(d.send(_)); d.idle(12)
      d.blockWriteback = true
      d.send(older, "dgen")
      d.idle(40)
      assert(d.completed.isEmpty, "no load completion while writeback service is withheld")
      d.blockWriteback = false
      d.chaos = true
      d.idle(16)
      d.finish()
    }
  }

  it should "recover a speculative load when an older store address arrives after its writeback" in {
    run("integration-late-address", 0x726177L) { d =>
      for (_ <- 0 until 2 * sqSize) {
        val older = d.allocate(true, 0x1000, 3, BigInt(64, d.rng))
        d.send(older, "dgen")
        val speculative = d.allocate(false, 0x1000, 3)
        d.provisional += speculative.id
        d.send(speculative)
        d.until("speculative cache result")(d.completed(speculative.id))
        d.expectedRecovery = Some(speculative)
        val previous = d.coverage("raw-recovery")
        d.send(older, "agen")
        d.until("late store RAW recovery")(d.coverage("raw-recovery") > previous)
        d.flushLoads(allowCompleted = true)
        d.expectedRecovery = None
        val corrected = d.allocate(false, 0x1000, 3)
        d.send(corrected)
        d.finish()
      }
      assert(d.coverage("raw-recovery") >= 2 * sqSize)
    }
  }
}
