package superscalar.frontend.icache

import chisel3._
import chisel3.util.log2Ceil
import chiseltest._
import freechips.rocketchip.tilelink.TLMessages
import org.chipsalliance.cde.config.Parameters
import org.scalatest.flatspec.AnyFlatSpec
import superscalar.common._

class ICacheTest extends AnyFlatSpec with ChiselScalatestTester {
  implicit val p: Parameters = Parameters.empty.alterPartial {
    case SSCoreParamsKey => SSCoreParams()
  }

  private val cacheConfig = ICacheConfig(
    numSets = 4,
    blockSize = 16,
    numWays = 2,
    fetchBytes = 8,
    numBanks = 2
  )

  private val fetch_mask_value = ((1 << p(SSCoreParamsKey).fetchWidth) - 1).U
  private val refill_size_value = log2Ceil(cacheConfig.blockSize).U

  private def stepUntil(dut: ICache, maxCycles: Int = 20)(cond: => Boolean): Unit = {
    var cycles = 0
    while (!cond && cycles < maxCycles) {
      dut.clock.step()
      cycles += 1
    }
    assert(cond, s"condition not met after $maxCycles cycles")
  }

  private def pokeDefaultReq(dut: ICache): Unit = {
    dut.io.req.valid.poke(false.B)
    dut.io.req.bits.ftq_ptr.flag.poke(false.B)
    dut.io.req.bits.ftq_ptr.value.poke(0.U)
    dut.io.req.bits.epoch.poke(0.U)
    dut.io.req.bits.start_pc.poke(0.U)
    dut.io.req.bits.fall_through_pc.poke(0.U)
    dut.io.req.bits.fetch_mask.poke(0.U)
    dut.io.req.bits.cfi_idx.valid.poke(false.B)
    dut.io.req.bits.cfi_idx.bits.poke(0.U)
  }

  private def pokeFetchReq(dut: ICache, ftqPtr: Int, startPC: BigInt, epoch: Int = 0): Unit = {
    dut.io.req.valid.poke(true.B)
    dut.io.req.bits.ftq_ptr.flag.poke(false.B)
    dut.io.req.bits.ftq_ptr.value.poke(ftqPtr.U)
    dut.io.req.bits.epoch.poke(epoch.U)
    dut.io.req.bits.start_pc.poke(startPC.U)
    dut.io.req.bits.fall_through_pc.poke((startPC + cacheConfig.fetchBytes).U)
    dut.io.req.bits.fetch_mask.poke(fetch_mask_value)
    dut.io.req.bits.cfi_idx.valid.poke(false.B)
    dut.io.req.bits.cfi_idx.bits.poke(0.U)
  }

  private def pokeDefaultTlbResp(dut: ICache): Unit = {
    dut.io.tlb.resp.paddr.poke(0.U)
    dut.io.tlb.resp.miss.poke(false.B)
    dut.io.tlb.resp.exception.poke(false.B)
    dut.io.tlb.resp.exc_cause.poke(0.U)
    dut.io.tlb.resp.cacheable.poke(true.B)
    dut.io.tlb.resp.mmio.poke(false.B)
    dut.io.tlb.resp.pmp_valid.poke(false.B)
    dut.io.tlb.resp.pmp_exception.poke(false.B)
  }

  private def pokeDefaultMemD(dut: ICache): Unit = {
    dut.io.mem.d.valid.poke(false.B)
    dut.io.mem.d.bits.opcode.poke(0.U)
    dut.io.mem.d.bits.param.poke(0.U)
    dut.io.mem.d.bits.size.poke(0.U)
    dut.io.mem.d.bits.source.poke(0.U)
    dut.io.mem.d.bits.sink.poke(0.U)
    dut.io.mem.d.bits.denied.poke(false.B)
    dut.io.mem.d.bits.data.poke(0.U)
    dut.io.mem.d.bits.corrupt.poke(false.B)
  }

  private def initDut(dut: ICache): Unit = {
    pokeDefaultReq(dut)
    dut.io.resp.ready.poke(false.B)
    dut.io.redirect.poke(false.B)
    dut.io.fencei.poke(false.B)
    dut.io.tlb.req.ready.poke(false.B)
    pokeDefaultTlbResp(dut)
    dut.io.mem.a.ready.poke(false.B)
    pokeDefaultMemD(dut)
    dut.clock.step()
  }

  private def pulseRedirect(dut: ICache): Unit = {
    dut.io.redirect.poke(true.B)
    dut.clock.step()
    dut.io.redirect.poke(false.B)
  }

  private def pulseFencei(dut: ICache): Unit = {
    dut.io.fencei.poke(true.B)
    dut.clock.step()
    dut.io.fencei.poke(false.B)
  }

  private def issueFetchReq(dut: ICache, ftqPtr: Int, startPC: BigInt, epoch: Int = 0): Unit = {
    pokeFetchReq(dut, ftqPtr, startPC, epoch)
  }

  private def acceptTlbLookup(
    dut: ICache,
    expectedVaddr: BigInt,
    paddr: BigInt,
    miss: Boolean = false,
    exception: Boolean = false,
    excCause: BigInt = 0,
    pmpValid: Boolean = true
  ): Unit = {
    stepUntil(dut) {
      dut.io.tlb.req.valid.peek().litToBoolean
    }
    dut.io.tlb.req.bits.vaddr.expect(expectedVaddr.U)
    dut.io.tlb.req.ready.poke(true.B)
    dut.io.tlb.resp.paddr.poke(paddr.U)
    dut.io.tlb.resp.miss.poke(miss.B)
    dut.io.tlb.resp.exception.poke(exception.B)
    dut.io.tlb.resp.exc_cause.poke(excCause.U)
    dut.io.tlb.resp.cacheable.poke(true.B)
    dut.io.tlb.resp.mmio.poke(false.B)
    dut.io.tlb.resp.pmp_valid.poke((pmpValid && !miss && !exception).B)
    dut.io.tlb.resp.pmp_exception.poke(false.B)
    dut.clock.step()
    pokeDefaultReq(dut)
    dut.io.tlb.req.ready.poke(false.B)
    dut.clock.step()
    pokeDefaultTlbResp(dut)
  }

  private def acceptMemAcquire(dut: ICache, expectedAddress: BigInt): Int = {
    stepUntil(dut, maxCycles = 40) {
      dut.io.mem.a.valid.peek().litToBoolean
    }
    dut.io.mem.a.bits.opcode.expect(TLMessages.Get)
    dut.io.mem.a.bits.address.expect(expectedAddress.U)
    dut.io.mem.a.bits.size.expect(refill_size_value)
    val source = dut.io.mem.a.bits.source.peek().litValue.toInt
    dut.io.mem.a.ready.poke(true.B)
    dut.clock.step()
    dut.io.mem.a.ready.poke(false.B)
    source
  }

  private def sendRefillBeat(dut: ICache, source: Int, data: BigInt): Unit = {
    dut.io.mem.d.valid.poke(true.B)
    dut.io.mem.d.bits.opcode.poke(TLMessages.AccessAckData)
    dut.io.mem.d.bits.param.poke(0.U)
    dut.io.mem.d.bits.size.poke(refill_size_value)
    dut.io.mem.d.bits.source.poke(source.U)
    dut.io.mem.d.bits.sink.poke(0.U)
    dut.io.mem.d.bits.denied.poke(false.B)
    dut.io.mem.d.bits.data.poke(data.U)
    dut.io.mem.d.bits.corrupt.poke(false.B)
    dut.clock.step()
    dut.io.mem.d.valid.poke(false.B)
  }

  private def expectFrontendResp(dut: ICache, ftqPtr: Int, startPC: BigInt, data: BigInt): Unit = {
    stepUntil(dut, maxCycles = 20) {
      dut.io.resp.valid.peek().litToBoolean
    }
    dut.io.resp.bits.ftq_ptr.flag.expect(false.B)
    dut.io.resp.bits.ftq_ptr.value.expect(ftqPtr.U)
    dut.io.resp.bits.start_pc.expect(startPC.U)
    dut.io.resp.bits.data.expect(data.U)
    dut.io.resp.bits.fetch_mask.expect(fetch_mask_value)
    dut.io.resp.bits.ae.expect(false.B)
    dut.io.resp.bits.pf.expect(false.B)
  }

  private def consumeFrontendResp(dut: ICache): Unit = {
    dut.io.resp.ready.poke(true.B)
    dut.clock.step()
    dut.io.resp.ready.poke(false.B)
  }

  behavior of "ICache"

  it should "refill a missing line and hit on a later access" in {
    test(new ICache(cacheConfig)) { dut =>
      initDut(dut)

      val vaddr = BigInt("1000", 16)
      val paddr = BigInt("1000", 16)
      val beat0 = BigInt("8877665544332211", 16)
      val beat1 = BigInt("00ffeeddccbbaa99", 16)

      issueFetchReq(dut, ftqPtr = 0, startPC = vaddr)
      acceptTlbLookup(dut, expectedVaddr = vaddr, paddr = paddr)
      val source = acceptMemAcquire(dut, expectedAddress = paddr)

      sendRefillBeat(dut, source, beat0)
      dut.io.resp.valid.expect(false.B)

      sendRefillBeat(dut, source, beat1)
      expectFrontendResp(dut, ftqPtr = 0, startPC = vaddr, data = beat0)
      consumeFrontendResp(dut)

      issueFetchReq(dut, ftqPtr = 1, startPC = vaddr)
      acceptTlbLookup(dut, expectedVaddr = vaddr, paddr = paddr)
      dut.io.mem.a.valid.expect(false.B)
      expectFrontendResp(dut, ftqPtr = 1, startPC = vaddr, data = beat0)

      consumeFrontendResp(dut)

      issueFetchReq(dut, ftqPtr = 2, startPC = vaddr + cacheConfig.fetchBytes)
      acceptTlbLookup(dut, expectedVaddr = vaddr + cacheConfig.fetchBytes, paddr = paddr + cacheConfig.fetchBytes)
      dut.io.mem.a.valid.expect(false.B)
      expectFrontendResp(dut, ftqPtr = 2, startPC = vaddr + cacheConfig.fetchBytes, data = beat1)
    }
  }

  it should "retry a request after tlb miss before refilling" in {
    test(new ICache(cacheConfig)) { dut =>
      initDut(dut)

      val vaddr = BigInt("2000", 16)
      val paddr = BigInt("2000", 16)
      val beat0 = BigInt("1122334455667788", 16)
      val beat1 = BigInt("99aabbccddeeff00", 16)

      issueFetchReq(dut, ftqPtr = 1, startPC = vaddr)
      acceptTlbLookup(dut, expectedVaddr = vaddr, paddr = 0, miss = true)
      dut.io.mem.a.valid.expect(false.B)
      dut.io.resp.valid.expect(false.B)

      acceptTlbLookup(dut, expectedVaddr = vaddr, paddr = paddr)
      val source = acceptMemAcquire(dut, expectedAddress = paddr)

      sendRefillBeat(dut, source, beat0)
      dut.io.resp.valid.expect(false.B)

      sendRefillBeat(dut, source, beat1)
      expectFrontendResp(dut, ftqPtr = 1, startPC = vaddr, data = beat0)
    }
  }

  it should "wait for delayed ITLB PMP before allocating or responding and retain faults under backpressure" in {
    test(new ICache(cacheConfig)) { dut =>
      initDut(dut)

      val vaddr = BigInt("3000", 16)
      issueFetchReq(dut, ftqPtr = 3, startPC = vaddr)
      acceptTlbLookup(dut, expectedVaddr = vaddr, paddr = vaddr, pmpValid = false)

      dut.io.mem.a.valid.expect(false.B)
      dut.io.resp.valid.expect(false.B)

      dut.io.tlb.resp.pmp_valid.poke(true.B)
      dut.io.tlb.resp.pmp_exception.poke(true.B)
      dut.io.resp.ready.poke(false.B)
      dut.clock.step()
      dut.io.resp.valid.expect(true.B)
      dut.io.resp.bits.ae.expect(true.B)
      dut.io.resp.bits.pf.expect(false.B)

      dut.clock.step()
      dut.io.tlb.resp.pmp_valid.poke(false.B)
      dut.io.tlb.resp.pmp_exception.poke(false.B)
      dut.io.resp.valid.expect(true.B)
      dut.io.resp.bits.ae.expect(true.B)
      dut.io.mem.a.valid.expect(false.B)

      dut.io.resp.ready.poke(true.B)
      dut.clock.step()
      dut.io.resp.valid.expect(false.B)
    }
  }

  it should "block new requests while a miss waits for refill" in {
    test(new ICache(cacheConfig)) { dut =>
      initDut(dut)

      val missVaddr = BigInt("4000", 16)

      issueFetchReq(dut, ftqPtr = 0, startPC = missVaddr)
      acceptTlbLookup(dut, expectedVaddr = missVaddr, paddr = missVaddr)
      val source = acceptMemAcquire(dut, expectedAddress = missVaddr)

      pokeFetchReq(dut, ftqPtr = 1, startPC = BigInt("5000", 16))
      dut.io.req.ready.expect(false.B)
      dut.clock.step(2)
      dut.io.req.ready.expect(false.B)
      pokeDefaultReq(dut)

      sendRefillBeat(dut, source, BigInt("2122232425262728", 16))
      dut.io.resp.valid.expect(false.B)
      sendRefillBeat(dut, source, BigInt("3132333435363738", 16))
      expectFrontendResp(dut, ftqPtr = 0, startPC = missVaddr, data = BigInt("2122232425262728", 16))
      consumeFrontendResp(dut)

      dut.io.tlb.req.ready.poke(true.B)
      dut.io.req.ready.expect(true.B)
      dut.io.tlb.req.ready.poke(false.B)
    }
  }

  it should "stall a miss in pipe when no free mshr exists" in {
    test(new ICache(cacheConfig)) { dut =>
      initDut(dut)

      val missA = BigInt("6000", 16)
      val missB = BigInt("7000", 16)
      val missC = BigInt("8000", 16)

      issueFetchReq(dut, ftqPtr = 0, startPC = missA)
      acceptTlbLookup(dut, expectedVaddr = missA, paddr = missA)
      val sourceA = acceptMemAcquire(dut, expectedAddress = missA)
      pulseRedirect(dut)

      issueFetchReq(dut, ftqPtr = 1, startPC = missB)
      acceptTlbLookup(dut, expectedVaddr = missB, paddr = missB)
      val sourceB = acceptMemAcquire(dut, expectedAddress = missB)
      pulseRedirect(dut)

      issueFetchReq(dut, ftqPtr = 2, startPC = missC)
      acceptTlbLookup(dut, expectedVaddr = missC, paddr = missC)

      dut.clock.step(3)
      dut.io.mem.a.valid.expect(false.B)

      sendRefillBeat(dut, sourceA, BigInt("6162636465666768", 16))
      sendRefillBeat(dut, sourceA, BigInt("7172737475767778", 16))

      stepUntil(dut, maxCycles = 40) {
        dut.io.mem.a.valid.peek().litToBoolean
      }
      dut.io.mem.a.bits.address.expect(missC.U)

      dut.io.mem.a.ready.poke(true.B)
      dut.clock.step()
      dut.io.mem.a.ready.poke(false.B)

      sendRefillBeat(dut, sourceB, BigInt("8182838485868788", 16))
      sendRefillBeat(dut, sourceB, BigInt("9192939495969798", 16))
    }
  }

  it should "drop frontend responses after redirect while refill completes" in {
    test(new ICache(cacheConfig)) { dut =>
      initDut(dut)

      val vaddr = BigInt("5000", 16)
      val beat0 = BigInt("4142434445464748", 16)
      val beat1 = BigInt("5152535455565758", 16)

      issueFetchReq(dut, ftqPtr = 0, startPC = vaddr)
      acceptTlbLookup(dut, expectedVaddr = vaddr, paddr = vaddr)
      val source = acceptMemAcquire(dut, expectedAddress = vaddr)

      pulseRedirect(dut)

      sendRefillBeat(dut, source, beat0)
      dut.io.resp.valid.expect(false.B)
      sendRefillBeat(dut, source, beat1)
      dut.io.resp.valid.expect(false.B)
      dut.clock.step(2)
      dut.io.resp.valid.expect(false.B)

      issueFetchReq(dut, ftqPtr = 1, startPC = vaddr)
      acceptTlbLookup(dut, expectedVaddr = vaddr, paddr = vaddr)
      dut.io.mem.a.valid.expect(false.B)
      expectFrontendResp(dut, ftqPtr = 1, startPC = vaddr, data = beat0)
    }
  }

  it should "merge a same-block request after redirect without issuing another acquire" in {
    test(new ICache(cacheConfig)) { dut =>
      initDut(dut)

      val vaddr = BigInt("9000", 16)
      val beat0 = BigInt("0102030405060708", 16)
      val beat1 = BigInt("1112131415161718", 16)

      issueFetchReq(dut, ftqPtr = 0, startPC = vaddr)
      acceptTlbLookup(dut, expectedVaddr = vaddr, paddr = vaddr)
      val source = acceptMemAcquire(dut, expectedAddress = vaddr)

      pulseRedirect(dut)

      issueFetchReq(dut, ftqPtr = 1, startPC = vaddr)
      acceptTlbLookup(dut, expectedVaddr = vaddr, paddr = vaddr)
      dut.clock.step(3)
      dut.io.mem.a.valid.expect(false.B)

      sendRefillBeat(dut, source, beat0)
      dut.io.resp.valid.expect(false.B)
      sendRefillBeat(dut, source, beat1)
      expectFrontendResp(dut, ftqPtr = 1, startPC = vaddr, data = beat0)
    }
  }

  it should "drain an issued miss on fencei without filling the cache or responding" in {
    test(new ICache(cacheConfig)) { dut =>
      initDut(dut)

      val vaddr = BigInt("a000", 16)
      val beat0 = BigInt("2122232425262728", 16)
      val beat1 = BigInt("3132333435363738", 16)
      val beat2 = BigInt("4142434445464748", 16)
      val beat3 = BigInt("5152535455565758", 16)

      issueFetchReq(dut, ftqPtr = 0, startPC = vaddr)
      acceptTlbLookup(dut, expectedVaddr = vaddr, paddr = vaddr)
      val source = acceptMemAcquire(dut, expectedAddress = vaddr)

      pulseFencei(dut)
      dut.io.mem.a.valid.expect(false.B)
      dut.io.resp.valid.expect(false.B)
      dut.io.idle.expect(false.B)

      sendRefillBeat(dut, source, beat0)
      dut.io.resp.valid.expect(false.B)
      dut.io.idle.expect(false.B)
      sendRefillBeat(dut, source, beat1)
      dut.io.resp.valid.expect(false.B)
      dut.io.idle.expect(true.B)

      issueFetchReq(dut, ftqPtr = 1, startPC = vaddr)
      acceptTlbLookup(dut, expectedVaddr = vaddr, paddr = vaddr)
      val sourceRetry = acceptMemAcquire(dut, expectedAddress = vaddr)

      sendRefillBeat(dut, sourceRetry, beat2)
      dut.io.resp.valid.expect(false.B)
      sendRefillBeat(dut, sourceRetry, beat3)
      expectFrontendResp(dut, ftqPtr = 1, startPC = vaddr, data = beat2)
    }
  }

  it should "drop an unissued miss immediately on fencei and allow reallocation" in {
    test(new ICache(cacheConfig)) { dut =>
      initDut(dut)

      val vaddr = BigInt("b000", 16)
      val beat0 = BigInt("6162636465666768", 16)
      val beat1 = BigInt("7172737475767778", 16)

      issueFetchReq(dut, ftqPtr = 0, startPC = vaddr)
      acceptTlbLookup(dut, expectedVaddr = vaddr, paddr = vaddr)
      stepUntil(dut, maxCycles = 20) {
        dut.io.mem.a.valid.peek().litToBoolean
      }
      dut.io.mem.a.valid.expect(true.B)

      pulseFencei(dut)
      dut.io.mem.a.valid.expect(false.B)
      dut.io.resp.valid.expect(false.B)
      dut.io.idle.expect(true.B)

      issueFetchReq(dut, ftqPtr = 1, startPC = vaddr)
      acceptTlbLookup(dut, expectedVaddr = vaddr, paddr = vaddr)
      val source = acceptMemAcquire(dut, expectedAddress = vaddr)

      sendRefillBeat(dut, source, beat0)
      dut.io.resp.valid.expect(false.B)
      sendRefillBeat(dut, source, beat1)
      expectFrontendResp(dut, ftqPtr = 1, startPC = vaddr, data = beat0)
    }
  }
}
