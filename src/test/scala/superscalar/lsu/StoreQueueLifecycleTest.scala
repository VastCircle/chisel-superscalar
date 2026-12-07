package superscalar.lsu

import chisel3._
import chiseltest._
import chiseltest.simulator.VerilatorBackendAnnotation
import firrtl2.options.TargetDirAnnotation
import org.chipsalliance.cde.config.Parameters
import org.scalatest.flatspec.AnyFlatSpec
import superscalar.common._
import scala.collection.mutable
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Paths}

/** Scalar sequence numbers and byte overlays are independent of circular-pointer comparisons. */
class StoreQueueLifecycleTest extends AnyFlatSpec with ChiselScalatestTester {
  implicit val p: Parameters = Parameters.empty.alterPartial {
    case SSCoreParamsKey => SSCoreParams(enableDifftest = false)
  }
  private val size = p(SSCoreParamsKey).storeQueueSize
  private val robSize = p(SSCoreParamsKey).robSize
  private val root = sys.env.getOrElse("LSU_TEST_OUT", "build/lsu-boundary-20261127")
  private val seeds = sys.env.get("LSU_TEST_SEEDS")
    .map(_.split(",").toSeq.map(java.lang.Long.decode(_).longValue))
    .getOrElse(Seq(0x5a17L, 0x10203040L, 0x6d656dL, 0xdeadbeefL))
  private def zero(data: Data): Unit = data match {
    case b: Bool => b.poke(false.B)
    case u: UInt => u.poke(0.U)
    case r: Record => r.elements.values.foreach(zero)
    case v: Vec[_] => v.foreach(zero)
  }
  private case class Store(seq: Int, uid: Int, address: Int, bytes: Int, data: BigInt,
      var addressReady: Boolean = false, var dataReady: Boolean = false,
      var committed: Boolean = false)
  private case class Query(address: Int, size: Int, boundary: Int)
  private case class Forward(mask: Int, data: BigInt, ready: Int, waiting: Set[Int])

  behavior of "StoreQueue lifecycle against an independent age and byte model"

  it should "preserve live stores through allocation, late data, wrap, commit, drain and redirect" in {
    test(new StoreQueue(size)).withAnnotations(Seq(VerilatorBackendAnnotation,
      TargetDirAnnotation(s"$root/sq-lifecycle")) ++
      (if (sys.env.get("LSU_TEST_WAVE").contains("1")) Seq(WriteVcdAnnotation) else Seq.empty)) { dut =>
      for (seed <- seeds) {
        val random = new scala.util.Random(seed)
        val live = mutable.ArrayBuffer.empty[Store]
        val coverage = mutable.Map.empty[String, Int].withDefaultValue(0)
        val history = mutable.Queue.empty[String]
        var head = 0
        var tail = 0
        var uid = 0
        var cycle = 0
        def hit(name: String): Unit = coverage(name) += 1
        def bit(b: Bool): Boolean = b.peek().litToBoolean
        def ptr(out: StqPtr, seq: Int): Unit = {
          out.value.poke((seq % size).U)
          out.flag.poke(((seq / size) % 2 != 0).B)
        }
        def choose[T](xs: Seq[T]): Option[T] =
          if (xs.isEmpty) None else Some(xs(random.nextInt(xs.size)))
        def model(q: Query): Forward = {
          var mask = 0
          var data = BigInt(0)
          var ready = 255
          var waiting = Set.empty[Int]
          for (byte <- 0 until (1 << q.size)) {
            val address = q.address + byte
            live.filter(s => s.seq < q.boundary && s.addressReady &&
              address >= s.address && address < s.address + s.bytes).lastOption.foreach { s =>
              mask |= 1 << byte
              if (s.dataReady) data |= ((s.data >> (8 * (address - s.address))) & 255) << (8 * byte)
              else { ready &= ~(1 << byte); waiting += s.seq % size }
            }
          }
          Forward(mask, data, ready, waiting)
        }
        zero(dut.io.allocate); zero(dut.io.commit); zero(dut.io.redirect)
        zero(dut.io.tlb_wakeup)
        dut.io.update_addr.foreach { r => zero(r.bits); r.valid.poke(false.B) }
        dut.io.update_data.foreach { r => zero(r.bits); r.valid.poke(false.B) }
        dut.io.forward.foreach { r => zero(r.req.bits); r.req.valid.poke(false.B)
          r.lookup_start.poke(false.B); r.resp.ready.poke(true.B) }
        dut.io.replay.ready.poke(false.B)
        dut.io.sbuffer.ready.poke(false.B); dut.io.uncache.ready.poke(false.B)
        dut.io.debug_snapshot.poke(false.B)
        dut.clock.setTimeout(200000)
        dut.reset.poke(true.B); dut.clock.step(3); dut.reset.poke(false.B)

        def tick(allocations: Int = 0, addr: Option[Store] = None,
            data: Option[Store] = None, commit: Option[Store] = None,
            query: Option[Query] = None, cut: Option[Int] = None,
            ready: Boolean = false): Unit = {
          val context = s"seed=$seed cycle=$cycle head=$head tail=$tail " +
            s"allocate=$allocations addr=${addr.map(_.seq)} data=${data.map(_.seq)} " +
            s"commit=${commit.map(_.seq)} query=$query cut=$cut ready=$ready"
          history.enqueue(context); if (history.size > 80) history.dequeue()
          withClue(context + "\n") {
            assert(live.size == tail - head, "model must represent a contiguous live interval")
            dut.io.allocate_resp.stq_num.expect((size - live.size).U)
            dut.io.allocate_resp.stq_ptr.value.expect((tail % size).U)
            dut.io.allocate_resp.stq_ptr.flag.expect(((tail / size) % 2 != 0).B)
            dut.io.empty.expect(live.isEmpty.B)
            assert(allocations <= size - live.size)
            dut.io.allocate.foreach(_.valid.poke(false.B))
            dut.io.commit.foreach(_.valid.poke(false.B))
            dut.io.redirect.valid.poke(cut.nonEmpty.B)
            cut.foreach { firstKilled =>
              assert(live.filter(_.seq >= firstKilled).forall(!_.committed))
              dut.io.redirect.bits.rob_ptr.value.poke((firstKilled % robSize).U)
              dut.io.redirect.bits.rob_ptr.flag.poke(((firstKilled / robSize) % 2 != 0).B)
              dut.io.redirect.bits.flush_itself.poke(true.B)
              ptr(dut.io.redirect.bits.stq_ptr, firstKilled)
            }
            val created = (0 until allocations).map { i =>
              val bytes = 1 << random.nextInt(4)
              val address = 0x1000 + random.nextInt(3) * 8 + random.nextInt(8 / bytes) * bytes
              uid += 1
              Store(tail + i, uid, address, bytes, BigInt(64, random))
            }
            val lanes = random.shuffle(dut.io.allocate.indices.toList).take(allocations).sorted
            for ((s, lane) <- created.zip(lanes)) {
              val a = dut.io.allocate(lane)
              zero(a.bits)
              ptr(a.bits.stq_ptr, s.seq)
              a.bits.rob_ptr.value.poke((s.seq % robSize).U)
              a.bits.rob_ptr.flag.poke(((s.seq / robSize) % 2 != 0).B)
              a.bits.pc.poke((0x80000000L + s.uid * 4).U)
              a.valid.poke(true.B)
              hit(s"allocated-slot-${s.seq % size}")
              hit(s"allocated-generation-${(s.seq / size) % 2}")
            }
            val a = dut.io.update_addr(0)
            a.valid.poke(addr.nonEmpty.B)
            addr.foreach { s =>
              a.bits.stq_idx.poke((s.seq % size).U)
              a.bits.vaddr.poke(s.address.U); a.bits.paddr.bits.poke(s.address.U)
              a.bits.paddr.valid.poke(true.B); a.bits.mask.poke(((1 << s.bytes) - 1).U)
              a.bits.uncache.poke(false.B); a.bits.mmio.poke(false.B)
              hit(if (s.dataReady) "data-before-address" else "address-before-data")
            }
            val w = dut.io.update_data(0)
            w.valid.poke(data.nonEmpty.B)
            data.foreach { s =>
              w.bits.stq_idx.poke((s.seq % size).U)
              w.bits.data.poke(s.data.U)
            }
            commit.foreach { s =>
              dut.io.commit(0).valid.poke(true.B)
              dut.io.commit(0).bits.stq_idx.poke((s.seq % size).U)
              if (!s.dataReady) hit("commit-before-data")
            }
            val q = dut.io.forward(0)
            q.req.valid.poke(query.nonEmpty.B)
            val expected = query.map { request =>
              q.req.bits.vaddr.poke(request.address.U); q.req.bits.paddr.poke(request.address.U)
              q.req.bits.size.poke(request.size.U); ptr(q.req.bits.stq_ptr, request.boundary)
              hit(s"query-size-${request.size}")
              model(request)
            }
            dut.io.sbuffer.ready.poke(ready.B)
            val drainable = live.headOption.exists(s => s.committed && s.addressReady && s.dataReady)
            dut.io.sbuffer.valid.expect(drainable.B)
            val popped = if (drainable && ready) live.headOption else None
            popped.foreach { s =>
              dut.io.sbuffer.bits.paddr.expect(s.address.U)
              dut.io.sbuffer.bits.data.expect(s.data.U)
              dut.io.sbuffer.bits.mask.expect(((1 << s.bytes) - 1).U)
              hit("drained")
            }
            if (drainable && !ready) hit("drain-backpressure")
            if (query.nonEmpty && data.nonEmpty) hit("query-with-data-update")
            if (query.nonEmpty && popped.nonEmpty) hit("query-with-drain")
            if (allocations > 1) hit("multi-allocate")
            if (live.size == size) hit("full")
            if (live.isEmpty) hit("empty")
            dut.clock.step()
            q.resp.valid.expect(query.nonEmpty.B)
            expected.foreach { e =>
              q.resp.bits.hit.expect((e.mask != 0).B)
              q.resp.bits.mask.expect(e.mask.U)
              q.resp.bits.data.expect(e.data.U)
              for (i <- 0 until 8) q.resp.bits.data_ready(i).expect(((e.ready & (1 << i)) != 0).B)
              if (e.waiting.nonEmpty) {
                q.resp.bits.stq_idx.expect(e.waiting.min.U)
                hit("wait-unready-youngest")
              }
              if (e.mask != 0 && e.mask != (1 << (1 << query.get.size)) - 1) hit("partial-forward")
              if (e.mask != 0) hit("forward-hit") else hit("forward-miss")
            }
            popped.foreach { _ => live.remove(0); head += 1 }
            live ++= created; tail += created.size
            addr.foreach(_.addressReady = true)
            data.foreach(_.dataReady = true)
            commit.foreach(_.committed = true)
            cut.foreach { firstKilled =>
              val killed = live.count(_.seq >= firstKilled)
              live.filterInPlace(_.seq < firstKilled)
              tail = firstKilled
              if (killed > 0) hit("redirect-kills")
              if (live.nonEmpty) hit("redirect-preserves-older")
            }
            cycle += 1
          }
        }

        val randomCycles = sys.env.get("LSU_TEST_CYCLES").map(_.toInt).getOrElse(1200)
        try {
          for (_ <- 0 until randomCycles) {
            val uncommitted = live.filterNot(_.committed).toSeq
            val cut = if (uncommitted.nonEmpty && random.nextInt(35) == 0)
              choose(uncommitted).map(_.seq) else None
            val allocations = if (cut.nonEmpty || random.nextInt(3) == 0) 0
              else random.nextInt(math.min(dut.io.allocate.length, size - live.size) + 1)
            val addr = if (random.nextInt(3) != 0) choose(live.filterNot(_.addressReady).toSeq) else None
            val data = if (random.nextInt(3) != 0) choose(live.filterNot(_.dataReady).toSeq) else None
            val commit = if (random.nextBoolean()) uncommitted.headOption
              .filter(s => s.addressReady && cut.forall(s.seq < _)) else None
            val width = random.nextInt(4)
            val bytes = 1 << width
            val address = if (live.nonEmpty && random.nextBoolean())
              (live(random.nextInt(live.size)).address / bytes) * bytes
              else 0x1000 + random.nextInt(4) * 8 + random.nextInt(8 / bytes) * bytes
            val query = if (random.nextInt(4) != 0)
              Some(Query(address, width, head + random.nextInt(live.size + 1))) else None
            tick(allocations, addr, data, commit, query, cut, ready = random.nextBoolean())
          }
          var drainCycles = 0
          while (live.nonEmpty && drainCycles < size * 8) {
            tick(addr = live.find(!_.addressReady), data = live.find(!_.dataReady),
              commit = live.find(!_.committed), ready = true)
            drainCycles += 1
          }
          assert(live.isEmpty, s"seed=$seed stores failed to drain")
          tick(ready = true)
          dut.io.allocate_resp.stq_num.expect(size.U)
          for (slot <- 0 until size) assert(coverage(s"allocated-slot-$slot") > 0)
          for (generation <- 0 until 2) assert(coverage(s"allocated-generation-$generation") > 0)
          for (bin <- Seq("data-before-address", "address-before-data", "drain-backpressure",
              "query-with-data-update", "query-with-drain", "multi-allocate", "full",
              "redirect-kills", "redirect-preserves-older", "forward-hit", "forward-miss"))
            assert(coverage(bin) > 0, s"seed=$seed coverage bin not reached: $bin")
        } finally {
          val dir = Paths.get(root, s"sq-lifecycle-seed-$seed")
          Files.createDirectories(dir)
          val json = coverage.toSeq.sorted.map { case (k, v) => s"\"$k\": $v" }.mkString("{\n", ",\n", "\n}\n")
          Files.write(dir.resolve("coverage.json"), json.getBytes(StandardCharsets.UTF_8))
          Files.write(dir.resolve("last-transactions.log"), history.mkString("\n").getBytes(StandardCharsets.UTF_8))
          println(s"SQ seed=$seed cycles=$cycle ${coverage.toSeq.sorted.mkString(" ")}")
        }
      }
    }
  }

  it should "flush younger stores by SQ age and preserve committed stores with stale ROB tags" in {
    test(new StoreQueue(size)).withAnnotations(Seq(VerilatorBackendAnnotation,
      TargetDirAnnotation(s"$root/sq-committed-redirect"))) { dut =>
      zero(dut.io.allocate); zero(dut.io.commit); zero(dut.io.redirect)
      zero(dut.io.tlb_wakeup)
      dut.io.update_addr.foreach { req => zero(req.bits); req.valid.poke(false.B) }
      dut.io.update_data.foreach { req => zero(req.bits); req.valid.poke(false.B) }
      dut.io.forward.foreach { req => zero(req.req.bits); req.req.valid.poke(false.B)
        req.lookup_start.poke(false.B); req.resp.ready.poke(true.B) }
      dut.io.replay.ready.poke(false.B)
      dut.io.sbuffer.ready.poke(false.B); dut.io.uncache.ready.poke(false.B)
      dut.io.debug_snapshot.poke(false.B)
      dut.clock.setTimeout(1000)
      dut.reset.poke(true.B); dut.clock.step(3); dut.reset.poke(false.B)

      // The older committed store's ROB tag appears newer than the redirect
      // after ROB-pointer reuse. Its SQ pointer still proves it is older.
      for (lane <- 0 until 2) {
        val alloc = dut.io.allocate(lane)
        zero(alloc.bits)
        alloc.valid.poke(true.B)
        alloc.bits.stq_ptr.value.poke(lane.U)
        alloc.bits.stq_ptr.flag.poke(false.B)
        alloc.bits.rob_ptr.value.poke((if (lane == 0) 2 else 0).U)
        alloc.bits.rob_ptr.flag.poke(false.B)
        alloc.bits.pc.poke((0x80000100L + lane * 4).U)
      }
      dut.clock.step()
      dut.io.allocate.foreach(_.valid.poke(false.B))

      val addr = dut.io.update_addr(0)
      addr.bits.stq_idx.poke(0.U)
      addr.bits.vaddr.poke("h80001000".U)
      addr.bits.paddr.bits.poke("h80001000".U)
      addr.bits.paddr.valid.poke(true.B)
      addr.bits.mask.poke("hff".U)
      addr.bits.uncache.poke(false.B)
      addr.bits.mmio.poke(false.B)
      addr.valid.poke(true.B)

      val data = dut.io.update_data(0)
      data.bits.stq_idx.poke(0.U)
      data.bits.data.poke("h12340000".U)
      data.valid.poke(true.B)
      dut.io.commit(0).bits.stq_idx.poke(0.U)
      dut.io.commit(0).valid.poke(true.B)
      dut.clock.step()
      addr.valid.poke(false.B)
      data.valid.poke(false.B)
      dut.io.commit(0).valid.poke(false.B)
      dut.io.debug.valid.expect(3.U)
      dut.io.debug.committed.expect(1.U)

      dut.io.redirect.bits.rob_ptr.value.poke(1.U)
      dut.io.redirect.bits.rob_ptr.flag.poke(false.B)
      dut.io.redirect.bits.stq_ptr.value.poke(1.U)
      dut.io.redirect.bits.stq_ptr.flag.poke(false.B)
      dut.io.redirect.bits.flush_itself.poke(false.B)
      dut.io.redirect.valid.poke(true.B)
      dut.clock.step()
      dut.io.redirect.valid.poke(false.B)

      dut.io.debug.valid.expect(1.U)
      dut.io.debug.committed.expect(1.U)
      dut.io.debug.vaddr_valid.expect(1.U)
      dut.io.debug.paddr_valid.expect(1.U)
      dut.io.debug.data_valid.expect(1.U)
      dut.io.debug.alloc_ptr.expect(1.U)
      dut.io.debug.drain_ptr.expect(0.U)
      dut.io.sbuffer.valid.expect(true.B)
    }
  }

  it should "preserve and drain committed stores across SQ wrap, then reuse the redirect boundary" in {
    require(size == 8, "this directed wrap scenario expects the baseline eight-entry SQ")
    test(new StoreQueue(size)).withAnnotations(Seq(VerilatorBackendAnnotation,
      TargetDirAnnotation(s"$root/sq-committed-redirect-wrap"))) { dut =>
      zero(dut.io.allocate); zero(dut.io.commit); zero(dut.io.redirect)
      zero(dut.io.tlb_wakeup)
      dut.io.update_addr.foreach { req => zero(req.bits); req.valid.poke(false.B) }
      dut.io.update_data.foreach { req => zero(req.bits); req.valid.poke(false.B) }
      dut.io.forward.foreach { req => zero(req.req.bits); req.req.valid.poke(false.B)
        req.lookup_start.poke(false.B); req.resp.ready.poke(true.B) }
      dut.io.replay.ready.poke(false.B)
      dut.io.sbuffer.ready.poke(false.B); dut.io.uncache.ready.poke(false.B)
      dut.io.debug_snapshot.poke(false.B)
      dut.clock.setTimeout(2000)
      dut.reset.poke(true.B); dut.clock.step(3); dut.reset.poke(false.B)

      def setSqPtr(target: StqPtr, sqSeq: Int): Unit = {
        target.value.poke((sqSeq % size).U)
        target.flag.poke(((sqSeq / size) % 2 != 0).B)
      }

      def allocateAt(sqSeq: Int, robSeq: Int, lane: Int = 0): Unit = {
        val req = dut.io.allocate(lane)
        zero(req.bits)
        setSqPtr(req.bits.stq_ptr, sqSeq)
        req.bits.rob_ptr.value.poke((robSeq % robSize).U)
        req.bits.rob_ptr.flag.poke(((robSeq / robSize) % 2 != 0).B)
        req.bits.pc.poke((0x80002000L + sqSeq * 4).U)
        req.valid.poke(true.B)
      }

      def completeAndCommit(sqSeq: Int, dataValue: BigInt, address: BigInt,
          uncache: Boolean, mmio: Boolean = false): Unit = {
        val addr = dut.io.update_addr(0)
        addr.bits.stq_idx.poke((sqSeq % size).U)
        addr.bits.vaddr.poke(address.U)
        addr.bits.paddr.bits.poke(address.U)
        addr.bits.paddr.valid.poke(true.B)
        addr.bits.mask.poke("hff".U)
        addr.bits.uncache.poke(uncache.B)
        addr.bits.mmio.poke(mmio.B)
        addr.valid.poke(true.B)

        val data = dut.io.update_data(0)
        data.bits.stq_idx.poke((sqSeq % size).U)
        data.bits.data.poke(dataValue.U)
        data.valid.poke(true.B)

        dut.io.commit(0).bits.stq_idx.poke((sqSeq % size).U)
        dut.io.commit(0).valid.poke(true.B)
        dut.clock.step()
        addr.valid.poke(false.B)
        data.valid.poke(false.B)
        dut.io.commit(0).valid.poke(false.B)
      }

      def addressAndCommitWithoutData(sqSeq: Int, address: BigInt): Unit = {
        val addr = dut.io.update_addr(0)
        addr.bits.stq_idx.poke((sqSeq % size).U)
        addr.bits.vaddr.poke(address.U)
        addr.bits.paddr.bits.poke(address.U)
        addr.bits.paddr.valid.poke(true.B)
        addr.bits.mask.poke("hff".U)
        addr.bits.uncache.poke(false.B)
        addr.bits.mmio.poke(false.B)
        addr.valid.poke(true.B)
        dut.io.commit(0).bits.stq_idx.poke((sqSeq % size).U)
        dut.io.commit(0).valid.poke(true.B)
        dut.clock.step()
        addr.valid.poke(false.B)
        dut.io.commit(0).valid.poke(false.B)
      }

      // Advance both queue pointers to slot 7 so the redirect boundary wraps
      // from generation 0 / slot 7 to generation 1 / slot 0.
      dut.io.sbuffer.ready.poke(true.B)
      for (sqSeq <- 0 until size - 1) {
        allocateAt(sqSeq, sqSeq)
        dut.clock.step()
        dut.io.allocate(0).valid.poke(false.B)
        completeAndCommit(sqSeq, BigInt(0x100 + sqSeq), BigInt(0x80010000L + sqSeq * 8),
          uncache = false)
        dut.io.sbuffer.valid.expect(true.B)
        dut.io.sbuffer.bits.data.expect((0x100 + sqSeq).U)
        dut.clock.step()
      }
      dut.io.debug.alloc_ptr.expect((size - 1).U)
      dut.io.debug.drain_ptr.expect((size - 1).U)

      dut.io.sbuffer.ready.poke(false.B)
      // SQ7 and wrapped SQ8 are committed survivors. SQ9 is an addressed,
      // data-ready but uncommitted store at the inclusive redirect boundary.
      allocateAt(size - 1, 2, lane = 0)
      allocateAt(size, 3, lane = 1)
      dut.clock.step()
      dut.io.allocate.foreach(_.valid.poke(false.B))
      allocateAt(size + 1, 0, lane = 0)
      dut.clock.step()
      dut.io.allocate.foreach(_.valid.poke(false.B))
      // This store may retire before DGEN has delivered its data. It must stay
      // committed and block in-order drain across the redirect until DGEN arrives.
      addressAndCommitWithoutData(size - 1, BigInt("80020000", 16))
      completeAndCommit(size, BigInt("aabbccddeeff0011", 16),
        BigInt("10000020", 16), uncache = true, mmio = true)

      // Populate the younger boundary entry too, so redirect must clear its
      // address/data-valid metadata as well as its allocation-valid bit.
      val young_addr = dut.io.update_addr(0)
      young_addr.bits.stq_idx.poke(((size + 1) % size).U)
      young_addr.bits.vaddr.poke("h80021000".U)
      young_addr.bits.paddr.bits.poke("h80021000".U)
      young_addr.bits.paddr.valid.poke(false.B)
      young_addr.bits.mask.poke("hff".U)
      young_addr.bits.uncache.poke(false.B)
      young_addr.bits.mmio.poke(false.B)
      young_addr.valid.poke(true.B)
      val young_data = dut.io.update_data(0)
      young_data.bits.stq_idx.poke(((size + 1) % size).U)
      young_data.bits.data.poke("hdeadbeef".U)
      young_data.valid.poke(true.B)
      dut.clock.step()
      young_addr.valid.poke(false.B); young_data.valid.poke(false.B)
      dut.io.tlb_wakeup.bits.vpn.poke("h80021".U)
      dut.io.tlb_wakeup.valid.poke(true.B)
      dut.clock.step()
      dut.io.tlb_wakeup.valid.poke(false.B)
      dut.io.replay.valid.expect(true.B)

      dut.io.debug.valid.expect("h83".U)
      dut.io.debug.committed.expect("h81".U)
      dut.io.debug.vaddr_valid.expect("h83".U)
      dut.io.debug.paddr_valid.expect("h81".U)
      dut.io.debug.data_valid.expect("h03".U)

      dut.io.redirect.bits.rob_ptr.value.poke(1.U)
      dut.io.redirect.bits.rob_ptr.flag.poke(false.B)
      dut.io.redirect.bits.stq_ptr.value.poke(1.U)
      dut.io.redirect.bits.stq_ptr.flag.poke(true.B)
      dut.io.redirect.bits.flush_itself.poke(false.B)
      dut.io.redirect.valid.poke(true.B)
      dut.clock.step()
      dut.io.redirect.valid.poke(false.B)

      dut.io.debug.valid.expect("h81".U)
      dut.io.debug.committed.expect("h81".U)
      dut.io.debug.vaddr_valid.expect("h81".U)
      dut.io.debug.paddr_valid.expect("h81".U)
      dut.io.debug.data_valid.expect("h01".U)
      dut.io.debug.alloc_ptr.expect((size + 1).U)
      dut.io.debug.drain_ptr.expect((size - 1).U)
      dut.io.allocate_resp.stq_num.expect((size - 2).U)
      dut.io.sbuffer.valid.expect(false.B)
      dut.io.replay.valid.expect(false.B)

      val late_data = dut.io.update_data(0)
      late_data.bits.stq_idx.poke(((size - 1) % size).U)
      late_data.bits.data.poke(BigInt("8877665544332211", 16).U)
      late_data.valid.poke(true.B)
      dut.clock.step()
      late_data.valid.poke(false.B)

      dut.io.sbuffer.ready.poke(true.B)
      dut.io.sbuffer.valid.expect(true.B)
      dut.io.sbuffer.bits.paddr.expect("h80020000".U)
      dut.io.sbuffer.bits.data.expect("h8877665544332211".U)
      dut.clock.step()

      dut.io.uncache.ready.poke(true.B)
      dut.io.uncache.valid.expect(true.B)
      dut.io.uncache.bits.paddr.expect("h10000020".U)
      dut.io.uncache.bits.data.expect("haabbccddeeff0011".U)
      dut.clock.step()
      dut.io.uncache.ready.poke(false.B)
      dut.io.sbuffer.ready.poke(false.B)
      dut.io.allocate_resp.stq_num.expect(size.U)
      dut.io.allocate_resp.stq_ptr.value.expect(1.U)
      dut.io.allocate_resp.stq_ptr.flag.expect(true.B)

      // The redirect boundary is the next allocation and may be reused.
      allocateAt(size + 1, 4)
      dut.clock.step()
      dut.io.allocate(0).valid.poke(false.B)
      dut.io.debug.valid.expect(2.U)
      completeAndCommit(size + 1, BigInt("76543210", 16), BigInt("80021000", 16),
        uncache = false)
      dut.io.sbuffer.ready.poke(true.B)
      dut.io.sbuffer.valid.expect(true.B)
      dut.io.sbuffer.bits.data.expect("h76543210".U)
      dut.clock.step()
      dut.io.allocate_resp.stq_num.expect(size.U)
      dut.io.debug.valid.expect(0.U)
    }
  }

  it should "preserve every older uncommitted store when a redirect boundary aliases the full SQ head" in {
    require(size == 8, "this directed full-queue scenario expects the baseline eight-entry SQ")
    test(new StoreQueue(size)).withAnnotations(Seq(VerilatorBackendAnnotation,
      TargetDirAnnotation(s"$root/sq-full-redirect-alias"))) { dut =>
      zero(dut.io.allocate); zero(dut.io.commit); zero(dut.io.redirect)
      zero(dut.io.tlb_wakeup)
      dut.io.update_addr.foreach { req => zero(req.bits); req.valid.poke(false.B) }
      dut.io.update_data.foreach { req => zero(req.bits); req.valid.poke(false.B) }
      dut.io.forward.foreach { req => zero(req.req.bits); req.req.valid.poke(false.B)
        req.lookup_start.poke(false.B); req.resp.ready.poke(true.B) }
      dut.io.replay.ready.poke(false.B)
      dut.io.sbuffer.ready.poke(false.B); dut.io.uncache.ready.poke(false.B)
      dut.io.debug_snapshot.poke(false.B)
      dut.clock.setTimeout(1000)
      dut.reset.poke(true.B); dut.clock.step(3); dut.reset.poke(false.B)

      // Fill the queue with speculative stores. The branch is younger than
      // all eight, so its next-allocation boundary is 1:0, which aliases the
      // oldest live store's physical slot 0:0 at exactly one full-queue span.
      for (base <- Seq(0, 2, 4, 6)) {
        for (lane <- 0 until 2) {
          val seq = base + lane
          val alloc = dut.io.allocate(lane)
          zero(alloc.bits)
          alloc.valid.poke(true.B)
          alloc.bits.stq_ptr.value.poke((seq % size).U)
          alloc.bits.stq_ptr.flag.poke(false.B)
          alloc.bits.rob_ptr.value.poke(seq.U)
          alloc.bits.rob_ptr.flag.poke(false.B)
          alloc.bits.pc.poke((0x80003000L + seq * 4).U)
        }
        dut.clock.step()
        dut.io.allocate.foreach(_.valid.poke(false.B))
      }
      dut.io.allocate_resp.stq_num.expect(0.U)
      dut.io.debug.valid.expect("hff".U)

      for (seq <- 0 until size) {
        val addr = dut.io.update_addr(0)
        addr.bits.stq_idx.poke((seq % size).U)
        addr.bits.vaddr.poke((0x80004000L + seq * 8).U)
        addr.bits.paddr.bits.poke((0x80004000L + seq * 8).U)
        addr.bits.paddr.valid.poke(true.B)
        addr.bits.mask.poke("hff".U)
        addr.bits.uncache.poke(false.B)
        addr.bits.mmio.poke(false.B)
        addr.valid.poke(true.B)
        val data = dut.io.update_data(0)
        data.bits.stq_idx.poke((seq % size).U)
        data.bits.data.poke((0x100 + seq).U)
        data.valid.poke(true.B)
        dut.clock.step()
        addr.valid.poke(false.B)
        data.valid.poke(false.B)
      }

      dut.io.redirect.bits.rob_ptr.value.poke(0.U)
      dut.io.redirect.bits.rob_ptr.flag.poke(false.B)
      dut.io.redirect.bits.stq_ptr.value.poke(0.U)
      dut.io.redirect.bits.stq_ptr.flag.poke(true.B)
      dut.io.redirect.bits.flush_itself.poke(false.B)
      dut.io.redirect.valid.poke(true.B)
      dut.clock.step()
      dut.io.redirect.valid.poke(false.B)

      dut.io.debug.valid.expect("hff".U)
      dut.io.debug.committed.expect(0.U)
      dut.io.debug.alloc_ptr.expect((size).U)
      dut.io.debug.drain_ptr.expect(0.U)

      // Once the preserved older stores commit, the drain head must advance
      // through the physical slot that aliases the redirect boundary.
      dut.io.sbuffer.ready.poke(true.B)
      for (seq <- 0 until size) {
        dut.io.commit(0).bits.stq_idx.poke((seq % size).U)
        dut.io.commit(0).valid.poke(true.B)
        dut.clock.step()
        dut.io.commit(0).valid.poke(false.B)
        dut.io.sbuffer.valid.expect(true.B)
        dut.io.sbuffer.bits.data.expect((0x100 + seq).U)
        dut.clock.step()
      }
      dut.io.debug.valid.expect(0.U)
      dut.io.allocate_resp.stq_num.expect(size.U)
      dut.io.debug.drain_ptr.expect((size).U)
    }
  }
}
