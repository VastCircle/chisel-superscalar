package superscalar.mmu

import chisel3._
import chiseltest._
import freechips.rocketchip.rocket.{Causes, M_XRD, M_XWR}
import org.chipsalliance.cde.config.Parameters
import org.scalatest.flatspec.AnyFlatSpec
import superscalar.common._
import superscalar.backend.csr.PrivMode

class TLBTest extends AnyFlatSpec with ChiselScalatestTester {
  implicit val p: Parameters = Parameters.empty.alterPartial {
    case SSCoreParamsKey => SSCoreParams()
  }

  private def initCsr(dut: TLB, satp: BigInt = 0): Unit = {
    dut.io.csr.satp.poke(satp.U)
    dut.io.csr.mstatus.poke(0.U)
    dut.io.csr.priv_mode.poke(PrivMode.M)
    dut.io.csr.pmpcfg.foreach(_.poke(0.U))
    dut.io.csr.pmpaddr.foreach(_.poke(0.U))
    dut.io.flush.poke(false.B)
    dut.io.refill.valid.poke(false.B)
    dut.io.lookup(0).valid.poke(false.B)
    dut.io.lookup(0).bits.vaddr.poke(0.U)
    dut.io.lookup(0).bits.cmd.poke(0.U)
    dut.io.lookup(0).bits.access.poke(MmuAccessType.load)
    dut.io.lookup(0).bits.is_paddr.poke(false.B)
  }

  private def issueReq(dut: TLB, vaddr: BigInt, access: UInt, cmd: UInt = M_XRD, isPaddr: Boolean = false): Unit = {
    dut.io.lookup(0).valid.poke(true.B)
    dut.io.lookup(0).bits.vaddr.poke(vaddr.U)
    dut.io.lookup(0).bits.cmd.poke(cmd)
    dut.io.lookup(0).bits.access.poke(access)
    dut.io.lookup(0).bits.is_paddr.poke(isPaddr.B)
    dut.clock.step()
    dut.io.lookup(0).valid.poke(false.B)
  }

  private def refillLeaf(
    dut: TLB,
    vpn: BigInt,
    ppn: BigInt,
    level: Int = 0,
    r: Boolean = true,
    w: Boolean = true,
    x: Boolean = false,
    u: Boolean = false,
    a: Boolean = true,
    d: Boolean = true,
    pageFault: Boolean = false,
    accessFault: Boolean = false
  ): Unit = {
    dut.io.refill.valid.poke(true.B)
    dut.io.refill.bits.vpn.poke(vpn.U)
    dut.io.refill.bits.ppn.poke(ppn.U)
    dut.io.refill.bits.level.poke(level.U)
    dut.io.refill.bits.r.poke(r.B)
    dut.io.refill.bits.w.poke(w.B)
    dut.io.refill.bits.x.poke(x.B)
    dut.io.refill.bits.u.poke(u.B)
    dut.io.refill.bits.g.poke(false.B)
    dut.io.refill.bits.a.poke(a.B)
    dut.io.refill.bits.d.poke(d.B)
    dut.io.refill.bits.page_fault.poke(pageFault.B)
    dut.io.refill.bits.access_fault.poke(accessFault.B)
    dut.clock.step()
    dut.io.refill.valid.poke(false.B)
  }

  behavior of "TLB"

  it should "bypass translation in bare mode and keep PMA attributes" in {
    test(new TLB(4, 1)) { dut =>
      initCsr(dut)

      issueReq(dut, BigInt("80000040", 16), MmuAccessType.load, isPaddr = false)
      dut.io.resp(0).miss.expect(false.B)
      dut.io.resp(0).exception.expect(false.B)
      dut.io.resp(0).paddr.expect(BigInt("80000040", 16).U)
      dut.io.resp(0).cacheable.expect(true.B)
      dut.io.resp(0).mmio.expect(false.B)
    }
  }

  it should "translate a refilled Sv39 leaf entry" in {
    test(new TLB(4, 1)) { dut =>
      initCsr(dut, satp = BigInt("8000000000000001", 16))
      dut.io.csr.priv_mode.poke(PrivMode.S)

      val vaddr = BigInt("0000000080001000", 16)
      refillLeaf(dut, vpn = vaddr >> 12, ppn = BigInt("80002", 16))

      issueReq(dut, vaddr, MmuAccessType.load)
      dut.io.resp(0).miss.expect(false.B)
      dut.io.resp(0).exception.expect(false.B)
      dut.io.resp(0).paddr.expect(BigInt("80002000", 16).U)
      dut.io.resp(0).cacheable.expect(true.B)
    }
  }

  it should "raise page fault when A/D bits deny the access" in {
    test(new TLB(4, 1)) { dut =>
      initCsr(dut, satp = BigInt("8000000000000001", 16))
      dut.io.csr.priv_mode.poke(PrivMode.S)

      val vaddr = BigInt("0000000080002000", 16)
      refillLeaf(dut, vpn = vaddr >> 12, ppn = BigInt("80003", 16), d = false)

      issueReq(dut, vaddr, MmuAccessType.store, cmd = M_XWR)
      dut.io.resp(0).miss.expect(false.B)
      dut.io.resp(0).exception.expect(true.B)
      dut.io.resp(0).exc_cause.expect(Causes.store_page_fault.U)
    }
  }

  it should "derive cached fault causes from the current access type" in {
    test(new TLB(4, 1)) { dut =>
      initCsr(dut, satp = BigInt("8000000000000001", 16))
      dut.io.csr.priv_mode.poke(PrivMode.S)

      val vaddr = BigInt("0000000080004000", 16)
      refillLeaf(dut, vpn = vaddr >> 12, ppn = BigInt("80005", 16), pageFault = true)

      issueReq(dut, vaddr, MmuAccessType.fetch, cmd = 0.U)
      dut.io.resp(0).exception.expect(true.B)
      dut.io.resp(0).exc_cause.expect(Causes.fetch_page_fault.U)

      issueReq(dut, vaddr, MmuAccessType.load)
      dut.io.resp(0).exception.expect(true.B)
      dut.io.resp(0).exc_cause.expect(Causes.load_page_fault.U)

      issueReq(dut, vaddr, MmuAccessType.store, cmd = M_XWR)
      dut.io.resp(0).exception.expect(true.B)
      dut.io.resp(0).exc_cause.expect(Causes.store_page_fault.U)
    }
  }

  it should "derive cached access-fault causes from the current access type" in {
    test(new TLB(4, 1)) { dut =>
      initCsr(dut, satp = BigInt("8000000000000001", 16))
      dut.io.csr.priv_mode.poke(PrivMode.S)

      val vaddr = BigInt("0000000080005000", 16)
      refillLeaf(dut, vpn = vaddr >> 12, ppn = BigInt("80006", 16), accessFault = true)

      issueReq(dut, vaddr, MmuAccessType.fetch, cmd = 0.U)
      dut.io.resp(0).exception.expect(true.B)
      dut.io.resp(0).exc_cause.expect(Causes.fetch_access.U)

      issueReq(dut, vaddr, MmuAccessType.load)
      dut.io.resp(0).exception.expect(true.B)
      dut.io.resp(0).exc_cause.expect(Causes.load_access.U)

      issueReq(dut, vaddr, MmuAccessType.store, cmd = M_XWR)
      dut.io.resp(0).exception.expect(true.B)
      dut.io.resp(0).exc_cause.expect(Causes.store_access.U)
    }
  }

  it should "drop cached entries after sfence" in {
    test(new TLB(4, 1)) { dut =>
      initCsr(dut, satp = BigInt("8000000000000001", 16))
      dut.io.csr.priv_mode.poke(PrivMode.S)

      val vaddr = BigInt("0000000080003000", 16)
      refillLeaf(dut, vpn = vaddr >> 12, ppn = BigInt("80004", 16))

      issueReq(dut, vaddr, MmuAccessType.load)
      dut.io.resp(0).miss.expect(false.B)

      dut.io.flush.poke(true.B)
      dut.clock.step()
      dut.io.flush.poke(false.B)

      issueReq(dut, vaddr, MmuAccessType.load)
      dut.io.resp(0).miss.expect(true.B)
    }
  }
}
