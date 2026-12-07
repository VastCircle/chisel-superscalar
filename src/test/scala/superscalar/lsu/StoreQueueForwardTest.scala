package superscalar.lsu

import chisel3._
import chiseltest._
import org.chipsalliance.cde.config.Parameters
import org.scalatest.flatspec.AnyFlatSpec
import superscalar.common._

class StoreQueueForwardTest extends AnyFlatSpec with ChiselScalatestTester {
  implicit val p: Parameters = Parameters.empty.alterPartial {
    case SSCoreParamsKey => SSCoreParams(enableDifftest = false)
  }

  private val queueSize = p(SSCoreParamsKey).storeQueueSize

  private def zero(data: Data): Unit = data match {
    case b: Bool => b.poke(false.B)
    case u: UInt => u.poke(0.U)
    case r: Record => r.elements.values.foreach(zero)
    case v: Vec[_] => v.foreach(zero)
    case other => throw new IllegalArgumentException(s"Unexpected input $other")
  }

  private def pokePtr(ptr: StqPtr, value: Int): Unit = {
    ptr.flag.poke(((value / queueSize) % 2 != 0).B)
    ptr.value.poke((value % queueSize).U)
  }

  private def init(dut: StoreQueue): Unit = {
    zero(dut.io.allocate)
    zero(dut.io.commit)
    zero(dut.io.redirect)
    zero(dut.io.tlb_wakeup)
    dut.io.update_addr.foreach { port =>
      zero(port.bits)
      port.valid.poke(false.B)
    }
    dut.io.update_data.foreach { port =>
      zero(port.bits)
      port.valid.poke(false.B)
    }
    dut.io.forward.foreach { port =>
      zero(port.req.bits)
      port.req.valid.poke(false.B)
      port.resp.ready.poke(true.B)
    }
    dut.io.replay.ready.poke(false.B)
    dut.io.sbuffer.ready.poke(false.B)
    dut.io.uncache.ready.poke(false.B)
    dut.io.debug_snapshot.poke(false.B)
    dut.reset.poke(true.B)
    dut.clock.step(2)
    dut.reset.poke(false.B)
    dut.clock.step()
  }

  private def allocate(dut: StoreQueue, ptr: Int): Unit = {
    dut.io.allocate_resp.stq_ptr.value.expect((ptr % queueSize).U)
    dut.io.allocate_resp.stq_ptr.flag.expect(((ptr / queueSize) % 2 != 0).B)
    val port = dut.io.allocate(0)
    zero(port.bits)
    pokePtr(port.bits.stq_ptr, ptr)
    port.valid.poke(true.B)
    dut.clock.step()
    port.valid.poke(false.B)
  }

  private def writeData(dut: StoreQueue, ptr: Int, data: BigInt): Unit = {
    val port = dut.io.update_data(0)
    port.bits.stq_idx.poke((ptr % queueSize).U)
    port.bits.data.poke(data.U)
    port.valid.poke(true.B)
    dut.clock.step()
    port.valid.poke(false.B)
  }

  private def addStore(dut: StoreQueue, ptr: Int, address: BigInt,
      mask: Int, data: Option[BigInt]): Unit = {
    allocate(dut, ptr)
    val addr = dut.io.update_addr(0)
    addr.bits.stq_idx.poke((ptr % queueSize).U)
    addr.bits.vaddr.poke(address.U)
    addr.bits.paddr.bits.poke(address.U)
    addr.bits.paddr.valid.poke(true.B)
    addr.bits.mask.poke(mask.U)
    addr.valid.poke(true.B)
    data.foreach { value =>
      val port = dut.io.update_data(0)
      port.bits.stq_idx.poke((ptr % queueSize).U)
      port.bits.data.poke(value.U)
      port.valid.poke(true.B)
    }
    dut.clock.step()
    addr.valid.poke(false.B)
    dut.io.update_data(0).valid.poke(false.B)
  }

  private def query(dut: StoreQueue, address: BigInt, size: Int, ptr: Int,
      mask: Int, data: BigInt, ready: Int = 0xff, waitIdx: Int = 0): Unit = {
    val port = dut.io.forward(0)
    port.req.bits.vaddr.poke(address.U)
    port.req.bits.paddr.poke(address.U)
    port.req.bits.size.poke(size.U)
    pokePtr(port.req.bits.stq_ptr, ptr)
    port.req.valid.poke(true.B)
    port.req.ready.expect(true.B)
    dut.clock.step()
    port.resp.valid.expect(true.B)
    port.resp.bits.hit.expect((mask != 0).B)
    port.resp.bits.mask.expect(mask.U)
    port.resp.bits.data.expect(data.U)
    for (byte <- 0 until 8) {
      port.resp.bits.data_ready(byte).expect(((ready & (1 << byte)) != 0).B)
    }
    // PriorityEncoder's all-zero result is unused when no store blocks the load.
    if (ready != 0xff) port.resp.bits.stq_idx.expect(waitIdx.U)
    port.req.valid.poke(false.B)
  }

  behavior of "StoreQueue balanced forwarding"

  it should "return misses in one cycle and preserve request bubbles" in {
    test(new StoreQueue(queueSize)) { dut =>
      init(dut)
      dut.io.forward(0).resp.valid.expect(false.B)
      query(dut, 0x1000, 3, 0, mask = 0, data = 0)
      dut.clock.step()
      dut.io.forward(0).resp.valid.expect(false.B)
      query(dut, 0x2000, 0, 0, mask = 0, data = 0)
    }
  }

  it should "merge bytes from the youngest overlapping stores on consecutive requests" in {
    test(new StoreQueue(queueSize)) { dut =>
      init(dut)
      addStore(dut, 0, 0x1000, 0xff, Some(BigInt("0807060504030201", 16)))
      addStore(dut, 1, 0x1002, 0x03, Some(BigInt("bbaa", 16)))
      query(dut, 0x1000, 3, 2, mask = 0xff, data = BigInt("08070605bbaa0201", 16))
      query(dut, 0x1001, 1, 2, mask = 0x03, data = BigInt("aa02", 16))
      query(dut, 0x1000, 3, 1, mask = 0xff, data = BigInt("0807060504030201", 16))
      query(dut, 0x1000, 3, 0, mask = 0, data = 0)
      query(dut, 0x2000, 3, 2, mask = 0, data = 0)
    }
  }

  it should "wait for the youngest matching store instead of using older ready data" in {
    test(new StoreQueue(queueSize)) { dut =>
      init(dut)
      addStore(dut, 0, 0x1000, 0xff, Some(BigInt("0807060504030201", 16)))
      addStore(dut, 1, 0x1002, 0x03, None)
      query(dut, 0x1000, 3, 2, mask = 0xff,
        data = BigInt("0807060500000201", 16), ready = 0xf3, waitIdx = 1)
      writeData(dut, 1, BigInt("bbaa", 16))
      query(dut, 0x1000, 3, 2, mask = 0xff, data = BigInt("08070605bbaa0201", 16))
    }
  }

  it should "snapshot data-valid before a same-edge store data write" in {
    test(new StoreQueue(queueSize)) { dut =>
      init(dut)
      addStore(dut, 0, 0x1000, 0x01, None)

      val forward = dut.io.forward(0)
      forward.req.bits.vaddr.poke(0x1000.U)
      forward.req.bits.paddr.poke(0x1000.U)
      forward.req.bits.size.poke(0.U)
      pokePtr(forward.req.bits.stq_ptr, 1)
      forward.req.valid.poke(true.B)

      val update = dut.io.update_data(0)
      update.bits.stq_idx.poke(0.U)
      update.bits.data.poke(0x5a.U)
      update.valid.poke(true.B)
      dut.clock.step()

      forward.resp.valid.expect(true.B)
      forward.resp.bits.hit.expect(true.B)
      forward.resp.bits.mask.expect(1.U)
      forward.resp.bits.data.expect(0.U)
      forward.resp.bits.data_ready(0).expect(false.B)
      forward.resp.bits.stq_idx.expect(0.U)
      forward.req.valid.poke(false.B)
      update.valid.poke(false.B)

      query(dut, 0x1000, 0, 1, mask = 1, data = 0x5a)
    }
  }

  it should "complete a request from the pre-release head entry" in {
    test(new StoreQueue(queueSize)) { dut =>
      init(dut)
      addStore(dut, 0, 0x1000, 0x01, Some(BigInt(0x6b)))
      dut.io.commit(0).bits.stq_idx.poke(0.U)
      dut.io.commit(0).valid.poke(true.B)
      dut.clock.step()
      dut.io.commit(0).valid.poke(false.B)

      dut.io.sbuffer.ready.poke(true.B)
      dut.io.sbuffer.valid.expect(true.B)
      val forward = dut.io.forward(0)
      forward.req.bits.vaddr.poke(0x1000.U)
      forward.req.bits.paddr.poke(0x1000.U)
      forward.req.bits.size.poke(0.U)
      pokePtr(forward.req.bits.stq_ptr, 1)
      forward.req.valid.poke(true.B)
      dut.clock.step()

      forward.resp.valid.expect(true.B)
      forward.resp.bits.hit.expect(true.B)
      forward.resp.bits.mask.expect(1.U)
      forward.resp.bits.data.expect(0x6b.U)
      dut.io.sbuffer.ready.poke(false.B)
      forward.req.valid.poke(false.B)

      query(dut, 0x1000, 0, 1, mask = 0, data = 0)
    }
  }

  it should "combine multiple wait masks and ignore shadowed unready stores" in {
    test(new StoreQueue(queueSize)) { dut =>
      init(dut)
      addStore(dut, 0, 0x1000, 0x01, None)
      addStore(dut, 1, 0x1002, 0x01, None)
      addStore(dut, 2, 0x1001, 0x01, Some(BigInt(0x44)))
      query(dut, 0x1000, 2, 3, mask = 0x07, data = 0x4400, ready = 0xfa)
      addStore(dut, 3, 0x1000, 0x01, Some(BigInt(0x55)))
      query(dut, 0x1000, 2, 4, mask = 0x07, data = 0x4455, ready = 0xfb, waitIdx = 1)
      query(dut, 0x1000, 0, 4, mask = 0x01, data = 0x55)
    }
  }

  it should "exclude stores whose address has not arrived" in {
    test(new StoreQueue(queueSize)) { dut =>
      init(dut)
      addStore(dut, 0, 0x1000, 0x01, Some(BigInt(0x11)))
      allocate(dut, 1)
      writeData(dut, 1, BigInt(0x22))
      query(dut, 0x1000, 0, 2, mask = 0x01, data = 0x11)
    }
  }

  it should "suppress forwarding for an unsupported cross-word load" in {
    test(new StoreQueue(queueSize)) { dut =>
      init(dut)
      addStore(dut, 0, 0x1000, 0xff, Some(BigInt("0807060504030201", 16)))
      query(dut, 0x1003, 3, 1, mask = 0, data = 0)
    }
  }

  it should "preserve circular age ordering and physical wait indices after wraparound" in {
    test(new StoreQueue(queueSize)) { dut =>
      init(dut)
      for (ptr <- 0 until queueSize - 2) {
        addStore(dut, ptr, 0x2000, 0x01, Some(BigInt(ptr)))
        dut.io.commit(0).bits.stq_idx.poke(ptr.U)
        dut.io.commit(0).valid.poke(true.B)
        dut.clock.step()
        dut.io.commit(0).valid.poke(false.B)
        dut.io.sbuffer.ready.poke(true.B)
        dut.io.sbuffer.valid.expect(true.B)
        dut.clock.step()
        dut.io.sbuffer.ready.poke(false.B)
      }
      addStore(dut, queueSize - 2, 0x1000, 0x01, Some(BigInt(0x66)))
      addStore(dut, queueSize - 1, 0x1000, 0x01, Some(BigInt(0x77)))
      addStore(dut, queueSize, 0x1000, 0x01, Some(BigInt(0x88)))
      query(dut, 0x1000, 0, queueSize + 1, mask = 0x01, data = 0x88)
      query(dut, 0x1000, 0, queueSize, mask = 0x01, data = 0x77)
      addStore(dut, queueSize + 1, 0x1000, 0x01, None)
      query(dut, 0x1000, 0, queueSize + 2, mask = 0x01, data = 0, ready = 0xfe, waitIdx = 1)
    }
  }

  it should "match a byte-wise reference across randomized queue contents and load ages" in {
    test(new StoreQueue(queueSize)) { dut =>
      dut.clock.setTimeout(10000)
      val random = new scala.util.Random(0x5a17)
      case class Store(address: BigInt, bytes: Int, data: Option[BigInt])
      for (_ <- 0 until 4) {
        init(dut)
        val stores = (0 until queueSize).map { ptr =>
          val bytes = 1 << random.nextInt(4)
          val address = BigInt(0x1000 + random.nextInt(2) * 8 + random.nextInt(8 / bytes) * bytes)
          val data = if (random.nextBoolean()) Some(BigInt(64, random)) else None
          addStore(dut, ptr, address, (1 << bytes) - 1, data)
          Store(address, bytes, data)
        }
        for (_ <- 0 until 8) {
          val size = random.nextInt(4)
          val bytes = 1 << size
          // LoadUnit rejects misaligned scalar accesses in S0.  Keep this
          // randomized forwarding reference on the supported path; the
          // cross-word exception behavior is covered explicitly above.
          val address = BigInt(0x1000 + random.nextInt(3) * 8 +
            random.nextInt(8 / bytes) * bytes)
          val loadPtr = random.nextInt(queueSize + 1)
          var mask = 0
          var data = BigInt(0)
          var ready = 0xff
          var waiting = Set.empty[Int]
          for (byte <- 0 until (1 << size)) {
            val byteAddress = address + byte
            val candidate = stores.zipWithIndex.take(loadPtr).filter { case (store, _) =>
              (store.address >> 3) == (byteAddress >> 3) &&
                byteAddress >= store.address && byteAddress < store.address + store.bytes
            }.lastOption
            candidate.foreach { case (store, idx) =>
              mask |= 1 << byte
              val shift = (byteAddress - store.address).toInt * 8
              data |= ((store.data.getOrElse(BigInt(0)) >> shift) & 0xff) << (8 * byte)
              if (store.data.isEmpty) {
                ready &= ~(1 << byte)
                waiting += idx
              }
            }
          }
          query(dut, address, size, loadPtr, mask, data, ready,
            if (waiting.isEmpty) 0 else waiting.min)
        }
      }
    }
  }
}
