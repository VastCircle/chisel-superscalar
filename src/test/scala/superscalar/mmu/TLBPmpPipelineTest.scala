package superscalar.mmu

import chisel3._
import chiseltest._
import org.chipsalliance.cde.config.Parameters
import org.scalatest.flatspec.AnyFlatSpec
import superscalar.backend.csr.PrivMode
import superscalar.common._

class TLBPmpPipelineTest extends AnyFlatSpec with ChiselScalatestTester {
  implicit val p: Parameters = Parameters.empty.alterPartial {
    case SSCoreParamsKey => SSCoreParams()
  }

  private val satpSv39 = BigInt("8000000000000001", 16)
  private val faultVaddr = BigInt("0000008000000000", 16)
  private val hitVaddr = BigInt("0000000080001000", 16)

  private def init(dut: TLB): Unit = {
    dut.io.csr.satp.poke(satpSv39.U)
    dut.io.csr.mstatus.poke(0.U)
    dut.io.csr.priv_mode.poke(PrivMode.S)
    dut.io.csr.pmpcfg.foreach(_.poke(0.U))
    dut.io.csr.pmpaddr.foreach(_.poke(0.U))
    dut.io.csr.pmpmask.foreach(_.poke(0.U))

    dut.io.lookup(0).valid.poke(false.B)
    dut.io.lookup(0).bits.vaddr.poke(0.U)
    dut.io.lookup(0).bits.asid.poke(0.U)
    dut.io.lookup(0).bits.cmd.poke(0.U)
    dut.io.lookup(0).bits.size.poke(3.U)
    dut.io.lookup(0).bits.access.poke(MmuAccessType.fetch)
    dut.io.lookup(0).bits.is_paddr.poke(false.B)

    dut.io.refill.valid.poke(false.B)
    dut.io.refill.bits.vpn.poke(0.U)
    dut.io.refill.bits.ppn.poke(0.U)
    dut.io.refill.bits.asid.poke(0.U)
    dut.io.refill.bits.level.poke(0.U)
    dut.io.refill.bits.r.poke(false.B)
    dut.io.refill.bits.w.poke(false.B)
    dut.io.refill.bits.x.poke(false.B)
    dut.io.refill.bits.u.poke(false.B)
    dut.io.refill.bits.g.poke(false.B)
    dut.io.refill.bits.a.poke(false.B)
    dut.io.refill.bits.d.poke(false.B)
    dut.io.refill.bits.page_fault.poke(false.B)
    dut.io.refill.bits.access_fault.poke(false.B)

    dut.io.sfence.valid.poke(false.B)
    dut.io.sfence.bits.addr.poke(0.U)
    dut.io.sfence.bits.asid.poke(0.U)
    dut.io.sfence.bits.rs1_zero.poke(false.B)
    dut.io.sfence.bits.rs2_zero.poke(false.B)
  }

  private def issue(dut: TLB, vaddr: BigInt): Unit = {
    dut.io.lookup(0).bits.vaddr.poke(vaddr.U)
    dut.io.lookup(0).valid.poke(true.B)
    dut.clock.step()
    dut.io.lookup(0).valid.poke(false.B)
  }

  behavior of "TLB delayed PMP sideband"

  it should "suppress a translation-fault pulse and keep the next hit result aligned" in {
    test(new TLB(4, 1, delayPmp = true)) { dut =>
      init(dut)

      dut.io.refill.valid.poke(true.B)
      dut.io.refill.bits.vpn.poke((hitVaddr >> 12).U)
      dut.io.refill.bits.ppn.poke((hitVaddr >> 12).U)
      dut.io.refill.bits.asid.poke(0.U)
      dut.io.refill.bits.level.poke(0.U)
      dut.io.refill.bits.r.poke(true.B)
      dut.io.refill.bits.w.poke(true.B)
      dut.io.refill.bits.x.poke(true.B)
      dut.io.refill.bits.u.poke(false.B)
      dut.io.refill.bits.g.poke(false.B)
      dut.io.refill.bits.a.poke(true.B)
      dut.io.refill.bits.d.poke(true.B)
      dut.io.refill.bits.page_fault.poke(false.B)
      dut.io.refill.bits.access_fault.poke(false.B)
      dut.clock.step()
      dut.io.refill.valid.poke(false.B)

      issue(dut, faultVaddr)
      issue(dut, hitVaddr)

      dut.io.resp(0).exception.expect(false.B)
      dut.io.resp(0).miss.expect(false.B)
      dut.io.resp(0).pmp_valid.expect(false.B)

      dut.clock.step()
      dut.io.resp(0).pmp_valid.expect(true.B)
      dut.io.resp(0).pmp_exception.expect(true.B)

      dut.clock.step()
      dut.io.resp(0).pmp_valid.expect(false.B)
    }
  }
}
