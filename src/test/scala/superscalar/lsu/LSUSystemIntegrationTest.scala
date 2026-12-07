package superscalar.lsu

import chisel3._
import chisel3.util._
import chiseltest._
import chiseltest.simulator.VerilatorBackendAnnotation
import firrtl2.options.TargetDirAnnotation
import freechips.rocketchip.rocket.{M_XRD, M_XWR}
import freechips.rocketchip.tilelink._
import org.chipsalliance.cde.config.Parameters
import org.scalatest.flatspec.AnyFlatSpec
import superscalar.RedirectBundle
import superscalar.backend.BackendBundles.{CommitSignal, ExuOutBundle}
import superscalar.backend.exu.MemoryRequest
import superscalar.backend.rob.RobPtr
import superscalar.common._
import superscalar.mmu._
import bus.tilelink.SSTileLink
import scala.collection.mutable
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Paths}

private class ObservedSystemLSU(implicit p: Parameters) extends LSU {
  val observed = IO(Output(new Bundle {
    val sq_to_sb = Bool()
    val sb_to_cache = Bool()
    val sb_forward = Bool()
    val sq_forward = Bool()
    val replay = Valid(new LoadQueueUpdateReq)
    val sq_drain = new StqPtr
  }))
  observed.sq_to_sb := store_queue.io.sbuffer.fire
  observed.sb_to_cache := sbuffer.io.dcache.fire
  observed.sb_forward := sbuffer.io.forward(0).resp.fire && sbuffer.io.forward(0).resp.bits.hit
  observed.sq_forward := store_queue.io.forward(0).resp.fire && store_queue.io.forward(0).resp.bits.hit
  observed.replay.valid := load_units(0).io.lq.update.fire && load_units(0).io.lq.update.bits.need_replay
  observed.replay.bits := load_units(0).io.lq.update.bits
  observed.sq_drain := store_queue.io.to_load_queue.drain_ptr
}

/** Production LSU and MMU; only the external TileLink RAM/device is modeled. */
class LSUSystemHarness(implicit p: Parameters) extends SSModule {
  val io = IO(new Bundle {
    val allocate = Flipped(Valid(new MicroOp))
    val request = Flipped(Decoupled(new MemoryRequest))
    val commit = Input(new CommitSignal)
    val rob_head = Input(new RobPtr)
    val redirect = Flipped(Valid(new RedirectBundle))
    val csr = Input(new MmuCsrContext)
    val sfence = Flipped(Valid(new SfenceReq))
    val flush_sb = Input(Bool())
    val wb = Output(Valid(new ExuOutBundle))
    val sq_next = Output(new StqPtr)
    val lq_next = Output(new LdqPtr)
    val sq_free = Output(UInt(log2Ceil(ssParams.storeQueueSize + 1).W))
    val lq_free = Output(UInt(log2Ceil(ssParams.loadQueueSize + 1).W))
    val sb_empty = Output(Bool())
    val drain_empty = Output(Bool())
    val sq_to_sb = Output(Bool())
    val sb_to_cache = Output(Bool())
    val sb_forward = Output(Bool())
    val sq_forward = Output(Bool())
    val replay = Output(Valid(new LoadQueueUpdateReq))
    val wakeup = Output(Bool())
    val dmem = new TLBundle(SSTileLink.dmemBundleParams(ssParams.idBits))
    val uncache = new TLBundle(SSTileLink.uncacheBundleParams(1))
    val ptw = new TLBundle(SSTileLink.ptwBundleParams(1))
  })
  private val lsu = Module(new ObservedSystemLSU)
  val mmu = Module(new MMU(3))
  lsu.io.mem_req(0) <> io.request
  for (i <- 0 until ssParams.dispatchWidth) {
    lsu.io.allocate(i).bits := io.allocate.bits
    lsu.io.allocate(i).valid := io.allocate.valid && (i == 0).B
  }
  for (i <- 0 until ssParams.commitWidth) {
    lsu.io.commit(i) := io.commit
    lsu.io.commit(i).valid := io.commit.valid && (i == 0).B
  }
  lsu.io.rob_head := io.rob_head
  lsu.io.redirect := io.redirect
  lsu.io.flush_sb := io.flush_sb
  lsu.io.maintenance.req.valid := false.B
  lsu.io.maintenance.req.bits := 0.U.asTypeOf(lsu.io.maintenance.req.bits)
  mmu.io.csr := io.csr
  mmu.io.sfence := io.sfence
  mmu.io.itlb.req.valid := false.B
  mmu.io.itlb.req.bits := 0.U.asTypeOf(mmu.io.itlb.req.bits)
  mmu.io.dtlb <> lsu.io.tlb
  lsu.io.tlb_wakeup := mmu.io.wakeup
  io.wakeup := mmu.io.wakeup.valid
  io.wb := lsu.io.write_back(0)
  io.sq_next := lsu.io.todispatch.stq_ptr
  io.lq_next := lsu.io.todispatch.ldq_ptr
  io.sq_free := lsu.io.todispatch.stq_num
  io.lq_free := lsu.io.todispatch.ldq_num
  io.sb_empty := lsu.io.sb_empty
  io.drain_empty := lsu.io.store_drain_empty
  io.sq_to_sb := lsu.observed.sq_to_sb
  io.sb_to_cache := lsu.observed.sb_to_cache
  io.sb_forward := lsu.observed.sb_forward
  io.sq_forward := lsu.observed.sq_forward
  io.replay := lsu.observed.replay
  io.dmem <> lsu.io.dmem
  io.uncache <> lsu.io.uncache_mem
  io.ptw <> mmu.io.ptw_mem
}

class LSUSystemIntegrationTest extends AnyFlatSpec with ChiselScalatestTester {
  private val root = sys.env.getOrElse("LSU_TEST_OUT", "build/lsu-system-20261127")
  private val mask64 = (BigInt(1) << 64) - 1
  private val defaultParams = SSCoreParams(enableDifftest = false)
  private val storages = sys.env.get("LSU_SYSTEM_STORAGE")
    .map(_.split(",").toSeq.map(StorageType.parse)).getOrElse(Seq(StorageType.Reg, StorageType.Sram))
  private def zero(data: Data): Unit = data match {
    case b: Bool => b.poke(false.B)
    case u: UInt => u.poke(0.U)
    case r: Record => r.elements.values.foreach(zero)
    case v: Vec[_] => v.foreach(zero)
  }
  private def bit(b: Bool): Boolean = b.peek().litToBoolean
  private case class Op(id: Int, rob: Int, sq: Int, lq: Int, va: BigInt, pa: BigInt,
      size: Int, data: BigInt, signed: Boolean, store: Boolean, expected: BigInt,
      fault: Option[Int], mmio: Boolean)
  private case class Response(opcode: Int, size: Int, source: BigInt, data: BigInt,
      due: Int, lastGrant: Boolean = false)

  private class Driver(val dut: LSUSystemHarness, val name: String, seed: Long) {
    val rng = new scala.util.Random(seed)
    val ram = mutable.Map.empty[BigInt, Int]
    val architectural = mutable.Map.empty[BigInt, Int]
    val ops = mutable.ArrayBuffer.empty[Op]
    val done = mutable.Set.empty[Int]
    val killed = mutable.Set.empty[Int]
    val committed = mutable.Set.empty[Int]
    val forbiddenDeviceAddresses = mutable.Set.empty[BigInt]
    val coverage = mutable.Map.empty[String, Int].withDefaultValue(0)
    val history = mutable.Queue.empty[String]
    var cycle = 0
    var nextId = 1
    var nextRob = 1
    var sqTail = 0
    var sqHead = 0
    var lqTail = 0
    var lqHead = 0
    var chaos = false
    val sqSize = defaultParams.storeQueueSize
    val lqSize = defaultParams.loadQueueSize
    val robSize = defaultParams.robEntries
    def hit(key: String): Unit = coverage(key) += 1
    def baseline(address: BigInt): Int = ((address * 13 + (address >> 8) * 7 + 0x31) & 255).toInt
    def readBytes(mem: mutable.Map[BigInt, Int], address: BigInt, bytes: Int): BigInt =
      (0 until bytes).foldLeft(BigInt(0))((n, i) => n | BigInt(mem.getOrElse(address + i,
        baseline(address + i))) << (8 * i))
    def writeBytes(mem: mutable.Map[BigInt, Int], address: BigInt, data: BigInt,
        bytes: Int, mask: Int = 255): Unit = for (i <- 0 until bytes if (mask & (1 << i)) != 0)
      mem(address + i) = ((data >> (8 * i)) & 255).toInt
    def initializeWord(address: BigInt, value: BigInt): Unit = {
      writeBytes(ram, address, value, 8)
      writeBytes(architectural, address, value, 8)
    }
    def signedValue(value: BigInt, size: Int, signed: Boolean): BigInt = {
      val width = 8 * (1 << size)
      if (signed && value.testBit(width - 1)) (value - (BigInt(1) << width)) & mask64 else value
    }

    /** Single-sink coherent manager plus independent uncached/PTW responders. */
    class Port(val tl: TLBundle, val label: String, coherent: Boolean) {
      val responses = mutable.Queue.empty[Response]
      var blockResponses = false
      var blockRequests = false
      var held = false
      var waitingE = false
      var release = Option.empty[(BigInt, BigInt, Int, Int)]
      val transactions = mutable.ArrayBuffer.empty[(Int, BigInt, Int, BigInt)]
      private var stalledA = Option.empty[(BigInt, BigInt, BigInt, BigInt, BigInt, BigInt)]
      def aSignature = (tl.a.bits.opcode.peek().litValue, tl.a.bits.param.peek().litValue,
        tl.a.bits.size.peek().litValue, tl.a.bits.source.peek().litValue,
        tl.a.bits.address.peek().litValue, tl.a.bits.data.peek().litValue)
      def initialize(): Unit = {
        tl.a.ready.poke(false.B); tl.d.valid.poke(false.B); zero(tl.d.bits)
        if (coherent) {
          tl.b.valid.poke(false.B); zero(tl.b.bits)
          tl.c.ready.poke(false.B); tl.e.ready.poke(true.B)
        }
      }
      def drive(): Unit = {
        val fair = cycle % 5 == 0
        val cPriority = coherent && (bit(tl.c.valid) || release.nonEmpty)
        tl.a.ready.poke((!blockRequests && !cPriority && (!chaos || fair || rng.nextInt(3) != 0)).B)
        if (coherent) {
          tl.b.valid.poke(false.B)
          tl.c.ready.poke((!chaos || fair || rng.nextInt(3) != 0).B)
          tl.e.ready.poke(true.B)
        }
        if (!held && !blockResponses && !waitingE && responses.headOption.exists(_.due <= cycle)) held = true
        tl.d.valid.poke(held.B)
        if (held) {
          val r = responses.front
          tl.d.bits.opcode.poke(r.opcode.U); tl.d.bits.param.poke(0.U)
          tl.d.bits.size.poke(r.size.U); tl.d.bits.source.poke(r.source.U)
          tl.d.bits.sink.poke(0.U); tl.d.bits.data.poke(r.data.U)
          tl.d.bits.denied.poke(false.B); tl.d.bits.corrupt.poke(false.B)
        }
      }
      def enqueue(opcode: Int, size: Int, source: BigInt, data: BigInt,
          last: Boolean = false): Unit = {
        responses.enqueue(Response(opcode, size, source, data, cycle + 1 +
          (if (chaos) rng.nextInt(7) else 0), last))
      }
      def capture(): Unit = {
        stalledA.foreach { previous =>
          assert(bit(tl.a.valid) && aSignature == previous,
            s"$label A request changed while stalled at cycle$cycle")
        }
        stalledA = if (bit(tl.a.valid) && !bit(tl.a.ready)) Some(aSignature) else None
        if (coherent && bit(tl.c.valid) && bit(tl.c.ready)) {
          val opcode = tl.c.bits.opcode.peek().litValue.toInt
          val address = tl.c.bits.address.peek().litValue
          val source = tl.c.bits.source.peek().litValue
          val size = tl.c.bits.size.peek().litValue.toInt
          assert(opcode == 6 || opcode == 7, s"unexpected unsolicited $label C opcode$opcode")
          val beat = release.map { case (a, s, z, b) =>
            assert(a == address && s == source && z == size, "interleaved C release")
            b
          }.getOrElse(0)
          if (opcode == 7) writeBytes(ram, address + beat * 8, tl.c.bits.data.peek().litValue, 8)
          val count = if (opcode == 7) 1 << math.max(size - 3, 0) else 1
          if (beat + 1 == count) {
            release = None; enqueue(6, size, source, 0); hit("dirty-or-clean-release")
          } else release = Some((address, source, size, beat + 1))
        }
        if (bit(tl.a.valid) && bit(tl.a.ready)) {
          val opcode = tl.a.bits.opcode.peek().litValue.toInt
          val address = tl.a.bits.address.peek().litValue
          val size = tl.a.bits.size.peek().litValue.toInt
          val source = tl.a.bits.source.peek().litValue
          val data = tl.a.bits.data.peek().litValue
          assert(label != "mmio" || !forbiddenDeviceAddresses(address),
            s"forbidden device transaction at ${address.toString(16)} cycle$cycle")
          transactions += ((opcode, address, size, data))
          hit(s"$label-a-$opcode")
          history.enqueue(s"$cycle $label A opcode=$opcode addr=${address.toString(16)} size=$size src=$source")
          if (coherent) {
            assert(opcode == 6 || opcode == 7, s"unexpected coherent A opcode$opcode")
            assert(size == 6 && (address & 63) == 0, "cache acquire must name an aligned line")
            if (opcode == 6) for (i <- 0 until 8)
              enqueue(5, size, source, readBytes(ram, address + i * 8, 8), last = i == 7)
            else enqueue(4, size, source, 0, last = true)
          } else {
            assert(size <= 3 && (address & ((BigInt(1) << size) - 1)) == 0, "misaligned uncached/PTW access")
            val offset = (address & 7).toInt
            val expectedMask = ((1 << (1 << size)) - 1) << offset
            tl.a.bits.mask.expect(expectedMask.U)
            if (opcode == 4) enqueue(1, size, source, readBytes(ram, address & ~BigInt(7), 8))
            else {
              assert(opcode == 0 || opcode == 1, s"unexpected $label A opcode$opcode")
              writeBytes(ram, address & ~BigInt(7), data, 8, expectedMask)
              enqueue(0, size, source, 0)
            }
          }
        }
        if (held && bit(tl.d.ready)) {
          val r = responses.dequeue()
          if (r.lastGrant) waitingE = true
          held = false
          hit(s"$label-d-${r.opcode}")
        }
        if (coherent && bit(tl.e.valid) && bit(tl.e.ready)) {
          assert(waitingE, "unsolicited GrantAck")
          tl.e.bits.sink.expect(0.U)
          waitingE = false; hit("grant-ack")
        }
      }
      def quiet: Boolean = responses.isEmpty && !held && !waitingE && release.isEmpty
    }
    val memory = new Port(dut.io.dmem, "cache", coherent = true)
    val device = new Port(dut.io.uncache, "mmio", coherent = false)
    val pageTables = new Port(dut.io.ptw, "ptw", coherent = false)
    val ports = Seq(memory, device, pageTables)

    def ptr(out: StqPtr, seq: Int): Unit = {
      out.value.poke((seq % sqSize).U); out.flag.poke(((seq / sqSize) % 2 != 0).B)
    }
    def lptr(out: LdqPtr, seq: Int): Unit = {
      out.value.poke((seq % lqSize).U); out.flag.poke(((seq / lqSize) % 2 != 0).B)
    }
    def rob(out: RobPtr, seq: Int): Unit = {
      out.value.poke((seq % robSize).U); out.flag.poke(((seq / robSize) % 2 != 0).B)
    }
    def init(): Unit = {
      zero(dut.io.allocate); zero(dut.io.request.bits); dut.io.request.valid.poke(false.B)
      zero(dut.io.commit); zero(dut.io.rob_head); zero(dut.io.redirect)
      zero(dut.io.csr); dut.io.csr.priv_mode.poke(3.U)
      zero(dut.io.sfence); dut.io.flush_sb.poke(false.B)
      ports.foreach(_.initialize())
      dut.clock.setTimeout(500000)
      dut.reset.poke(true.B); dut.clock.step(3); dut.reset.poke(false.B)
      idle(80)
    }
    def tick(): Boolean = {
      ports.foreach(_.drive())
      val accepted = bit(dut.io.request.valid) && bit(dut.io.request.ready)
      if (bit(dut.io.wb.valid)) {
        val id = ((dut.io.wb.bits.uop.pc.peek().litValue - BigInt("80000000", 16)) / 4).toInt
        val op = ops.find(_.id == id).getOrElse(fail(s"unknown writeback$id"))
        assert(!killed(id), s"flushed operation$id wrote back")
        assert(done.add(id), s"duplicate writeback$id")
        dut.io.wb.bits.exception.expect(op.fault.nonEmpty.B)
        op.fault match {
          case Some(cause) => dut.io.wb.bits.exception_vec.expect(cause.U); hit(s"fault-$cause")
          case None if !op.store =>
            dut.io.wb.bits.data.expect(op.expected.U)
            dut.io.wb.bits.is_mmio.expect(op.mmio.B)
          case _ =>
        }
        hit(if (op.store) "store-writebacks" else "load-writebacks")
        history.enqueue(s"$cycle WB$id fault=${op.fault} data=${dut.io.wb.bits.data.peek().litValue.toString(16)}")
      }
      if (bit(dut.io.sq_to_sb)) hit("sq-to-sbuffer")
      if (bit(dut.io.sb_to_cache)) hit("sbuffer-to-cache")
      if (bit(dut.io.sb_forward)) hit("sbuffer-forward")
      if (bit(dut.io.sq_forward)) hit("sq-forward")
      if (bit(dut.io.sb_forward) && bit(dut.io.sq_forward)) hit("sq-and-sbuffer-forward")
      if (bit(dut.io.replay.valid)) hit(s"load-replay-${dut.io.replay.bits.replay_case.peek().litValue}")
      if (bit(dut.io.wakeup)) hit("ptw-wakeup")
      ports.foreach(_.capture())
      while (history.size > 100) history.dequeue()
      dut.clock.step(); cycle += 1
      accepted
    }
    def idle(n: Int): Unit = for (_ <- 0 until n) tick()
    def until(what: String, limit: Int = 1500)(condition: => Boolean): Unit = {
      var n = 0
      while (!condition && n < limit) { tick(); n += 1 }
      assert(condition, s"$name seed=$seed cycle=$cycle timeout:$what\n${history.mkString("\n")}")
    }
    def uop(u: MicroOp, op: Op, kind: String): Unit = {
      zero(u); u.pc.poke((0x80000000L + op.id * 4).U); rob(u.rob_ptr, op.rob)
      ptr(u.stq_ptr, op.sq); lptr(u.ldq_ptr, op.lq)
      u.uses_stq.poke(op.store.B); u.uses_ldq.poke((!op.store).B)
      u.mem_size.poke(op.size.U); u.mem_signed.poke(op.signed.B)
      u.mem_cmd.poke(if (op.store) M_XWR else M_XRD)
      u.iw_issued_partial_agen.poke((kind == "agen").B)
      u.iw_issued_partial_dgen.poke((kind == "dgen").B)
    }
    def allocate(store: Boolean, va: BigInt, size: Int = 3, data: BigInt = 0,
        pa: BigInt = -1, signed: Boolean = false, fault: Option[Int] = None,
        mmio: Boolean = false, expected: Option[BigInt] = None): Op = {
      val physical = if (pa < 0) va else pa
      val value = expected.getOrElse(signedValue(readBytes(architectural, physical, 1 << size), size, signed))
      val op = Op(nextId, nextRob, sqTail, lqTail, va, physical, size, data & mask64,
        signed, store, value, fault, mmio)
      if (store) {
        assert(dut.io.sq_free.peek().litValue > 0)
        dut.io.sq_next.value.expect((sqTail % sqSize).U)
      } else {
        assert(dut.io.lq_free.peek().litValue > 0)
        dut.io.lq_next.value.expect((lqTail % lqSize).U)
      }
      ops += op; nextId += 1; nextRob += 1
      uop(dut.io.allocate.bits, op, "")
      dut.io.allocate.valid.poke(true.B); tick(); dut.io.allocate.valid.poke(false.B)
      if (store) sqTail += 1 else lqTail += 1
      op
    }
    def send(op: Op, kind: String = "load"): Unit = {
      zero(dut.io.request.bits); uop(dut.io.request.bits.uop, op, kind)
      dut.io.request.bits.vaddr.poke(op.va.U); dut.io.request.bits.data.poke(op.data.U)
      dut.io.request.valid.poke(true.B)
      var accepted = false; var n = 0
      while (!accepted && n < 300) { accepted = tick(); n += 1 }
      dut.io.request.valid.poke(false.B)
      assert(accepted, s"$name request stuck:$op $kind")
    }
    def commit(op: Op): Unit = {
      assert(done(op.id) && op.fault.isEmpty && !killed(op.id), s"illegal commit:$op")
      zero(dut.io.commit)
      dut.io.commit.valid.poke(true.B); dut.io.commit.uses_stq.poke(op.store.B)
      dut.io.commit.uses_ldq.poke((!op.store).B)
      dut.io.commit.stq_idx.poke((op.sq % sqSize).U)
      dut.io.commit.lq_idx.poke((op.lq % lqSize).U)
      rob(dut.io.commit.rob_ptr, op.rob)
      tick(); dut.io.commit.valid.poke(false.B); committed += op.id
      if (op.store) writeBytes(architectural, op.pa, op.data, 1 << op.size)
      else lqHead += 1
    }
    def store(address: BigInt, data: BigInt, size: Int = 3,
        physical: BigInt = -1, retire: Boolean = true): Op = {
      val op = allocate(true, address, size, data, pa = physical)
      send(op, "agen"); send(op, "dgen")
      until("store AGEN")(done(op.id))
      if (retire) commit(op)
      op
    }
    def load(address: BigInt, size: Int = 3, physical: BigInt = -1,
        signed: Boolean = false): Op = {
      val op = allocate(false, address, size, pa = physical, signed = signed)
      send(op); until("load result")(done(op.id)); commit(op); op
    }
    def drain(): Unit = {
      dut.io.flush_sb.poke(true.B)
      until("store path drain")(bit(dut.io.drain_empty))
      dut.io.flush_sb.poke(false.B)
      until("external replies/GrantAcks")(ports.forall(_.quiet))
      idle(8)
      dut.io.sq_free.expect(sqSize.U); dut.io.lq_free.expect(lqSize.U)
    }
    def head(op: Op): Unit = rob(dut.io.rob_head, op.rob)
    def rollback(op: Op): Unit = {
      val victims = ops.filter(o => o.rob >= op.rob && !committed(o.id))
      victims.foreach(o => killed += o.id)
      zero(dut.io.redirect)
      dut.io.redirect.valid.poke(true.B); dut.io.redirect.bits.flush_itself.poke(true.B)
      rob(dut.io.redirect.bits.rob_ptr, op.rob)
      ptr(dut.io.redirect.bits.stq_ptr, op.sq); lptr(dut.io.redirect.bits.ldq_ptr, op.lq)
      tick(); dut.io.redirect.valid.poke(false.B)
      sqTail = op.sq; lqTail = op.lq
      idle(8)
    }
    def sfence(): Unit = {
      dut.io.sfence.valid.poke(true.B)
      dut.io.sfence.bits.rs1_zero.poke(true.B); dut.io.sfence.bits.rs2_zero.poke(true.B)
      tick(); dut.io.sfence.valid.poke(false.B); idle(3); hit("sfence")
    }
    val rootPage = BigInt("80010000", 16)
    val middlePage = rootPage + 4096
    val leafPage = rootPage + 8192
    def mapPage(va: BigInt, pa: BigInt, flags: Int = 0xc7): Unit = {
      initializeWord(rootPage + ((va >> 30) & 511) * 8, ((middlePage >> 12) << 10) | 1)
      initializeWord(middlePage + ((va >> 21) & 511) * 8, ((leafPage >> 12) << 10) | 1)
      initializeWord(leafPage + ((va >> 12) & 511) * 8, ((pa >> 12) << 10) | flags)
    }
    def virtualMode(): Unit = {
      dut.io.csr.satp.poke(((BigInt(8) << 60) | (rootPage >> 12)).U)
      dut.io.csr.priv_mode.poke(1.U)
      dut.io.csr.pmpcfg(0).poke(0x1f.U)
      dut.io.csr.pmpaddr(0).poke(BigInt("3fffffff", 16).U)
      dut.io.csr.pmpmask(0).poke(BigInt("ffffffff", 16).U)
      sfence()
    }
    def fault(va: BigInt, cause: Int, isStore: Boolean = false,
        size: Int = 3, physical: BigInt = -1): Op = {
      val op = allocate(isStore, va, size, pa = physical, fault = Some(cause))
      head(op)
      send(op, if (isStore) "agen" else "load")
      until(s"fault$cause")(done(op.id))
      rollback(op)
      op
    }
    def save(): Unit = {
      val dir = Paths.get(root, name); Files.createDirectories(dir)
      val json = coverage.toSeq.sorted.map { case (k, v) => s"\"$k\":$v" }.mkString("{\n", ",\n", "\n}\n")
      Files.write(dir.resolve("coverage.json"), json.getBytes(StandardCharsets.UTF_8))
      Files.write(dir.resolve("last-transactions.log"), history.mkString("\n").getBytes(StandardCharsets.UTF_8))
      println(s"SYSTEM $name seed=$seed cycles=$cycle ${coverage.toSeq.sorted.mkString(" ")}")
    }
  }

  behavior of "Production LSU + SBuffer + DCache + MMU/PTW + MMIO"

  private def run(storage: StorageType, scenario: String, seed: Long = 0x535953L)
      (body: Driver => Unit): Unit = {
    implicit val p: Parameters = Parameters.empty.alterPartial {
      case SSCoreParamsKey => SSCoreParams(enableDifftest = false, storageType = storage)
    }
    val name = s"system-$scenario-$storage"
    val annotations = Seq(VerilatorBackendAnnotation, TargetDirAnnotation(s"$root/$name")) ++
      (if (sys.env.get("LSU_TEST_WAVE").contains("1")) Seq(WriteVcdAnnotation) else Seq.empty)
    test(new LSUSystemHarness).withAnnotations(annotations) { dut =>
      val d = new Driver(dut, name, seed)
      d.init()
      try body(d) finally d.save()
    }
  }

  for (storage <- storages) {
    it should s"preserve committed store visibility through the real SBuffer with $storage arrays" in {
      implicit val p: Parameters = Parameters.empty.alterPartial {
        case SSCoreParamsKey => SSCoreParams(enableDifftest = false, storageType = storage)
      }
      val name = s"system-sbuffer-$storage"
      val annotations = Seq(VerilatorBackendAnnotation, TargetDirAnnotation(s"$root/$name")) ++
        (if (sys.env.get("LSU_TEST_WAVE").contains("1")) Seq(WriteVcdAnnotation) else Seq.empty)
      test(new LSUSystemHarness).withAnnotations(annotations) { dut =>
        val d = new Driver(dut, name, 0x535953L)
        d.init()
        try {
          d.memory.blockResponses = true
          val address = BigInt("80002000", 16)
          d.store(address, BigInt("8877665544332211", 16))
          d.until("store leaves SQ for SBuffer")(dut.io.sq_free.peek().litValue == d.sqSize)
          dut.io.sb_empty.expect(false.B)
          val before = d.coverage("sbuffer-forward")
          d.load(address)
          assert(d.coverage("sbuffer-forward") > before, "load must actually forward from the real SBuffer")
          d.memory.blockResponses = false
          d.drain()
          d.load(address)
          d.drain()
        } finally d.save()
      }
    }

    it should s"merge younger SQ bytes over inflight SBuffer data with $storage arrays" in {
      run(storage, "sq-sbuffer-merge") { d =>
        val address = BigInt("80002000", 16)
        d.memory.blockResponses = true
        d.store(address, BigInt("8877665544332211", 16))
        d.until("SBuffer accepts committed store")(d.dut.io.sq_free.peek().litValue == d.sqSize)
        val younger = d.store(address + 3, 0xee, size = 0, retire = false)
        val expected = (BigInt("8877665544332211", 16) & ~(BigInt(255) << 24)) | (BigInt(0xee) << 24)
        val load = d.allocate(false, address, expected = Some(expected))
        d.send(load); d.until("merged SQ/SBuffer result")(d.done(load.id))
        assert(d.coverage("sq-and-sbuffer-forward") > 0)
        d.commit(younger); d.commit(load)
        d.until("younger store reaches SBuffer")(d.dut.io.sq_free.peek().litValue == d.sqSize)
        d.load(address)
        d.memory.blockResponses = false
        d.drain(); d.load(address); d.drain()
      }
    }

    it should s"preserve dirty store data across real cache evictions with $storage arrays" in {
      run(storage, "dirty-eviction", 0x6576696374L) { d =>
        d.chaos = true
        val addresses = (0 until 12).map(i => BigInt("80002000", 16) + i * 4096)
        for ((address, i) <- addresses.zipWithIndex) {
          d.store(address, (BigInt("8877665544332211", 16) ^ (BigInt(i + 1) * 0x102030405L)))
          d.drain()
        }
        addresses.foreach(a => d.load(a))
        d.drain()
        assert(d.coverage("dirty-or-clean-release") >= 8)
        assert(d.coverage("grant-ack") >= 12)
      }
    }

    it should s"complete an older cached replay while younger MMIO loads wait for ROB head with $storage arrays" in {
      run(storage, "cached-replay-before-mmio") { d =>
        d.memory.blockResponses = true
        val older = d.allocate(false, BigInt("80002000", 16))
        d.head(older)
        d.send(older)
        d.until("older cached load waits for refill")(d.coverage("load-replay-1") > 0)
        // The real uncache buffer has four entries. Five younger loads expose
        // the cycle: a full buffer blocks S3, so the older cached replay in S2
        // cannot complete and none of the MMIO loads can become ROB head.
        val younger = (0 until 5).map { _ =>
          val op = d.allocate(false, BigInt("10000000", 16), size = 0, mmio = true)
          d.send(op)
          op
        }
        d.idle(12)
        assert(d.device.transactions.isEmpty, "younger MMIO reached the device before ROB head")
        d.memory.blockResponses = false
        d.until("older cached replay bypasses waiting MMIO loads")(d.done(older.id))
        d.commit(older)
        for (op <- younger) {
          d.head(op)
          d.until("ROB-head MMIO completes exactly once")(d.done(op.id))
          d.commit(op)
        }
        assert(d.device.transactions.count(_._1 == 4) == younger.size)
        d.drain()
      }
    }

    it should s"gate MMIO by commit and ROB head and serialize device responses with $storage arrays" in {
      run(storage, "mmio-ordering") { d =>
        val address = BigInt("10000023", 16)
        d.device.blockResponses = true
        val st = d.allocate(true, address, size = 0, data = 0x5a)
        d.send(st, "agen"); d.send(st, "dgen")
        d.until("uncached store AGEN")(d.done(st.id))
        d.idle(16)
        assert(d.device.transactions.isEmpty, "MMIO store escaped before ROB commit")
        d.commit(st)
        d.until("committed MMIO write reaches device")(d.device.transactions.size == 1)
        val ld = d.allocate(false, address, size = 0, mmio = true)
        d.send(ld); d.idle(16)
        assert(!d.done(ld.id) && d.device.transactions.size == 1, "MMIO read escaped before ROB head")
        d.head(ld); d.idle(16)
        assert(d.device.transactions.size == 1, "MMIO read passed the older write acknowledgement")
        d.device.blockResponses = false
        d.until("ordered MMIO read")(d.done(ld.id)); d.commit(ld)
        assert(d.device.transactions.map(_._1).toSeq == Seq(1, 4))
        assert(d.memory.transactions.isEmpty, "device operation reached coherent cache bus")
        for (size <- 0 until 4) {
          val a = BigInt("10000040", 16) + (if (size == 3) 0 else (1 << size))
          val data = BigInt("fedcba9876543281", 16)
          d.store(a, data, size)
          val op = d.allocate(false, a, size, signed = true, mmio = true)
          d.send(op); d.idle(8)
          val count = d.device.transactions.count(_._1 == 4)
          assert(!d.done(op.id))
          d.head(op)
          d.until("width-specific MMIO load")(d.done(op.id)); d.commit(op)
          assert(d.device.transactions.count(_._1 == 4) == count + 1, "MMIO load repeated its device side effect")
          d.hit(s"mmio-width-$size")
        }
        d.drain()
      }
    }

    it should s"drop speculative MMIO before any device side effect with $storage arrays" in {
      run(storage, "mmio-flush") { d =>
        val address = BigInt("10000020", 16)
        val wrong = d.allocate(false, address, size = 2, mmio = true)
        d.send(wrong); d.idle(24)
        assert(d.device.transactions.isEmpty && !d.done(wrong.id))
        d.rollback(wrong); d.idle(12)
        assert(d.device.transactions.isEmpty)
        val right = d.allocate(false, address, size = 2, mmio = true)
        d.send(right); d.head(right)
        d.until("surviving MMIO read")(d.done(right.id)); d.commit(right)
        assert(d.device.transactions.size == 1)
        d.drain(); d.hit("cancelled-mmio-no-side-effect")
      }
    }

    it should s"walk Sv39 pages, replay loads and stores, and honor SFENCE with $storage arrays" in {
      run(storage, "sv39-sfence", 0x73763339L) { d =>
        val va = BigInt("40000000", 16)
        val first = BigInt("80002000", 16)
        val second = BigInt("80003000", 16)
        d.mapPage(va, first); d.mapPage(va + 4096, first + 4096)
        d.virtualMode(); d.chaos = true
        d.load(va, physical = first)
        assert(d.pageTables.transactions.size == 3 && d.coverage("ptw-wakeup") > 0)
        val walks = d.pageTables.transactions.size
        d.load(va + 8, physical = first + 8)
        assert(d.pageTables.transactions.size == walks, "DTLB hit unexpectedly walked again")
        d.store(va + 4096, BigInt("aabbccdd81223344", 16), physical = first + 4096)
        d.drain(); d.load(va + 4096, physical = first + 4096)
        d.mapPage(va, second)
        val cached = d.pageTables.transactions.size
        d.load(va, physical = first)
        assert(d.pageTables.transactions.size == cached)
        d.sfence()
        d.load(va, physical = second)
        assert(d.pageTables.transactions.size >= cached + 3)
        d.drain(); d.hit("changed-translation-after-sfence")
      }
    }

    it should s"report page, alignment and PMP faults without device access with $storage arrays" in {
      run(storage, "faults") { d =>
        d.fault(BigInt("80002003", 16), 4, size = 2)
        d.fault(BigInt("80002003", 16), 6, isStore = true, size = 2)
        val va = BigInt("40000000", 16)
        val pa = BigInt("80002000", 16)
        d.mapPage(va, pa, flags = 0x43) // V/R/A, no W/D.
        d.virtualMode()
        d.load(va, physical = pa)
        d.fault(va, 15, isStore = true, physical = pa)
        d.initializeWord(d.leafPage + 8, 0)
        d.fault(va + 4096, 13)
        d.fault(BigInt(1) << 39, 13)
        d.dut.io.csr.satp.poke(0.U)
        d.dut.io.csr.priv_mode.poke(3.U)
        d.dut.io.csr.pmpcfg(0).poke(0x98.U) // Locked NAPOT, deny every access.
        d.fault(pa, 5)
        d.fault(pa, 7, isStore = true)
        val deviceAddress = BigInt("10000020", 16)
        d.forbiddenDeviceAddresses += deviceAddress
        d.fault(deviceAddress, 5)
        assert(d.device.transactions.isEmpty, "denied MMIO request created a side effect")
        d.drain()
      }
    }

    it should s"translate a device page before ROB-gated MMIO issue with $storage arrays" in {
      run(storage, "sv39-mmio") { d =>
        val va = BigInt("40000000", 16)
        val devicePage = BigInt("10000000", 16)
        d.mapPage(va, devicePage); d.virtualMode(); d.chaos = true
        val op = d.allocate(false, va + 0x24, size = 2, pa = devicePage + 0x24, mmio = true)
        d.send(op)
        d.until("translated device page wakeup")(d.coverage("ptw-wakeup") > 0)
        d.idle(24)
        assert(d.device.transactions.isEmpty && !d.done(op.id))
        d.head(op); d.until("translated MMIO result")(d.done(op.id)); d.commit(op)
        assert(d.device.transactions.size == 1)
        assert(d.device.transactions.head._2 == devicePage + 0x24)
        assert(d.memory.transactions.isEmpty)
        d.drain(); d.hit("translated-mmio")
      }
    }
  }
}
