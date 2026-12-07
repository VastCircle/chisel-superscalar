package superscalar.backend.csr

import chisel3._
import chiseltest._
import org.scalatest.flatspec.AnyFlatSpec
import org.chipsalliance.cde.config.Parameters
import freechips.rocketchip.rocket.Causes
import freechips.rocketchip.tile.TileKey
import superscalar.common._
import superscalar.tile.SuperscalarTileParams

/**
 * CSRFile tests aligned with the CSR subset and semantics mirrored from NutShell.
 */
class CSRFileTest extends AnyFlatSpec with ChiselScalatestTester {

  implicit val p: Parameters = Parameters.empty.alterPartial {
    case SSCoreParamsKey => SSCoreParams()
    case TileKey => SuperscalarTileParams()
  }

  private def initInputs(dut: CSRFile): Unit = {
    dut.io.write.valid.poke(false.B)
    dut.io.write.bits.addr.poke(0.U)
    dut.io.write.bits.data.poke(0.U)
    dut.io.read.foreach(_.addr.poke(0.U))
    dut.io.trap.valid.poke(false.B)
    dut.io.trap.bits.exception.poke(false.B)
    dut.io.trap.bits.interrupt.poke(false.B)
    dut.io.trap.bits.cause.poke(0.U)
    dut.io.trap.bits.trap_pc.poke(0.U)
    dut.io.trap.bits.trap_inst.poke(0.U)
    dut.io.trap.bits.trap_value.poke(0.U)
    dut.io.trap_return.poke(false.B)
    dut.io.trap_return_mode.poke(PrivMode.M)
    dut.io.interrupts.debug.poke(false.B)
    dut.io.interrupts.mtip.poke(false.B)
    dut.io.interrupts.msip.poke(false.B)
    dut.io.interrupts.meip.poke(false.B)
    dut.io.interrupts.seip.foreach(_.poke(false.B))
    dut.io.interrupts.lip.foreach(_.poke(false.B))
    dut.io.interrupts.nmi.foreach { nmi =>
      nmi.rnmi.poke(false.B)
      nmi.rnmi_interrupt_vector.poke(0.U)
      nmi.rnmi_exception_vector.poke(0.U)
    }
    dut.io.commit_count.poke(0.U)
  }

  private def writeCsr(dut: CSRFile, addr: UInt, data: BigInt): Unit = {
    dut.io.write.valid.poke(true.B)
    dut.io.write.bits.addr.poke(addr)
    dut.io.write.bits.data.poke(data.U)
    dut.clock.step(1)
    dut.io.write.valid.poke(false.B)
    dut.io.write.bits.addr.poke(0.U)
    dut.io.write.bits.data.poke(0.U)
  }

  private def expectRead(dut: CSRFile, addr: UInt, expected: BigInt, port: Int = 0): Unit = {
    dut.io.read(port).addr.poke(addr)
    dut.io.read(port).data.expect(expected.U)
  }

  behavior of "CSRFile"

  it should "initialize with NutShell-compatible machine mode CSRs" in {
    test(new CSRFile) { dut =>
      initInputs(dut)
      dut.io.priv_mode.expect(PrivMode.M)
      expectRead(dut, CSRAddr.mstatus, BigInt("a00001800", 16))
      expectRead(dut, CSRAddr.misa, BigInt("8000000000141105", 16))
      expectRead(dut, CSRAddr.mhartid, 0)
    }
  }

  it should "keep read-only machine information CSRs immutable" in {
    test(new CSRFile) { dut =>
      initInputs(dut)

      writeCsr(dut, CSRAddr.mvendorid, 0x1234)
      writeCsr(dut, CSRAddr.marchid, 0x5678)
      writeCsr(dut, CSRAddr.mimpid, 0x9abc)
      writeCsr(dut, CSRAddr.misa, BigInt("ffffffffffffffff", 16))

      expectRead(dut, CSRAddr.mvendorid, 0)
      expectRead(dut, CSRAddr.marchid, 0)
      expectRead(dut, CSRAddr.mimpid, 0)
      expectRead(dut, CSRAddr.misa, BigInt("8000000000141105", 16))
    }
  }

  it should "read and write the extra NutShell CSRs" in {
    test(new CSRFile) { dut =>
      initInputs(dut)

      writeCsr(dut, CSRAddr.mtvec, BigInt("80000000", 16))
      writeCsr(dut, CSRAddr.stvec, BigInt("80001000", 16))
      writeCsr(dut, CSRAddr.mcounteren, BigInt("7", 16))
      writeCsr(dut, CSRAddr.menvcfg, BigInt("ffffffffffffffff", 16))
      writeCsr(dut, CSRAddr.mcountinhibit, BigInt("ffffffffffffffff", 16))
      writeCsr(dut, CSRAddr.scounteren, BigInt("5", 16))
      writeCsr(dut, CSRAddr.senvcfg, BigInt("ffffffffffffffff", 16))
      writeCsr(dut, CSRAddr.pmpcfg0, BigInt("12345678", 16))
      writeCsr(dut, CSRAddr.pmpaddr0, BigInt("ffffffffffffffff", 16))
      writeCsr(dut, CSRAddr.pmpaddr4, BigInt("123456789abcdef0", 16))
      writeCsr(dut, "h323".U, BigInt("ffffffffffffffff", 16))

      expectRead(dut, CSRAddr.mtvec, BigInt("80000000", 16))
      expectRead(dut, CSRAddr.stvec, BigInt("80001000", 16))
      expectRead(dut, CSRAddr.mcounteren, 0x7)
      expectRead(dut, CSRAddr.menvcfg, BigInt("f8000003000000fd", 16))
      expectRead(dut, CSRAddr.mcountinhibit, BigInt("fffffffd", 16))
      expectRead(dut, CSRAddr.scounteren, 0x5)
      expectRead(dut, CSRAddr.senvcfg, BigInt("3000000fd", 16))
      expectRead(dut, CSRAddr.pmpcfg0, BigInt("10141418", 16))
      expectRead(dut, CSRAddr.pmpaddr0, BigInt("3fffffff", 16))
      expectRead(dut, CSRAddr.pmpaddr4, BigInt("123456789abcdef0", 16) & BigInt("3fffffff", 16))
      expectRead(dut, "h323".U, BigInt("fc7fffffffffffff", 16))
    }
  }

  it should "keep predecoded PMP masks synchronized with writable CSR state" in {
    test(new CSRFile) { dut =>
      initInputs(dut)

      // Changing the address while the entry is OFF stores a temporary mask;
      // changing pmpcfg to NAPOT must recompute it from the new encoding.
      writeCsr(dut, CSRAddr.pmpaddr0, BigInt("20000001", 16))
      writeCsr(dut, CSRAddr.pmpcfg0, BigInt("19", 16))
      dut.io.mmu.pmpmask(0).expect(15.U) // 16-byte NAPOT region

      // An unlocked address write updates both the architectural address and
      // its derived mask in the same CSR update.
      writeCsr(dut, CSRAddr.pmpaddr0, BigInt("20000000", 16))
      dut.io.mmu.pmpmask(0).expect(7.U) // 8-byte NAPOT region

      // Locking the entry freezes the address and its corresponding mask.
      writeCsr(dut, CSRAddr.pmpcfg0, BigInt("99", 16))
      writeCsr(dut, CSRAddr.pmpaddr0, BigInt("20000001", 16))
      dut.io.mmu.pmpaddr(0).expect(BigInt("20000000", 16).U)
      dut.io.mmu.pmpmask(0).expect(7.U)
    }
  }

  it should "apply NutShell delegation and supervisor alias masks" in {
    test(new CSRFile) { dut =>
      initInputs(dut)

      writeCsr(dut, CSRAddr.mideleg, BigInt("ffffffffffffffff", 16))
      writeCsr(dut, CSRAddr.medeleg, BigInt("ffffffffffffffff", 16))
      writeCsr(dut, CSRAddr.mie, BigInt("ffffffffffffffff", 16))
      writeCsr(dut, CSRAddr.sie, 0)
      writeCsr(dut, CSRAddr.sip, BigInt("ffffffffffffffff", 16))

      expectRead(dut, CSRAddr.mideleg, BigInt("222", 16))
      expectRead(dut, CSRAddr.medeleg, BigInt("cb3ff", 16))
      expectRead(dut, CSRAddr.sie, 0)
      expectRead(dut, CSRAddr.sip, BigInt("222", 16))
      expectRead(dut, CSRAddr.mip, BigInt("222", 16))
    }
  }

  it should "only accept legal satp modes" in {
    test(new CSRFile) { dut =>
      initInputs(dut)

      val satpSv39 = BigInt("8000000000012345", 16)
      val satpIllegal = BigInt("90000000000abcde", 16)

      writeCsr(dut, CSRAddr.satp, satpSv39)
      expectRead(dut, CSRAddr.satp, satpSv39)

      writeCsr(dut, CSRAddr.satp, satpIllegal)
      expectRead(dut, CSRAddr.satp, satpSv39)
    }
  }

  it should "record illegal-instruction machine traps with mtval cleared" in {
    test(new CSRFile) { dut =>
      initInputs(dut)

      dut.io.trap.valid.poke(true.B)
      dut.io.trap.bits.exception.poke(true.B)
      dut.io.trap.bits.interrupt.poke(false.B)
      dut.io.trap.bits.cause.poke(2.U) // illegal instruction
      dut.io.trap.bits.trap_pc.poke(0x1000.U)
      dut.io.trap.bits.trap_inst.poke("hfeedbeef".U)
      dut.io.trap.bits.trap_value.poke(0.U)
      dut.clock.step(1)
      dut.io.trap.valid.poke(false.B)

      expectRead(dut, CSRAddr.mepc, 0x1000)
      expectRead(dut, CSRAddr.mcause, 2)
      expectRead(dut, CSRAddr.mtval, 0)
      dut.io.priv_mode.expect(PrivMode.M)
    }
  }

  it should "record breakpoint traps with mtval equal to trap PC" in {
    test(new CSRFile) { dut =>
      initInputs(dut)

      dut.io.trap.valid.poke(true.B)
      dut.io.trap.bits.exception.poke(true.B)
      dut.io.trap.bits.interrupt.poke(false.B)
      dut.io.trap.bits.cause.poke(Causes.breakpoint.U)
      dut.io.trap.bits.trap_pc.poke(0x800019b14L.U)
      dut.io.trap.bits.trap_inst.poke("h00100073".U)
      dut.io.trap.bits.trap_value.poke(0.U)
      dut.clock.step(1)
      dut.io.trap.valid.poke(false.B)

      expectRead(dut, CSRAddr.mepc, BigInt("800019b14", 16))
      expectRead(dut, CSRAddr.mcause, 3)
      expectRead(dut, CSRAddr.mtval, BigInt("800019b14", 16))
      dut.io.priv_mode.expect(PrivMode.M)
    }
  }

  it should "increment machine and user counter aliases using commitCount" in {
    test(new CSRFile) { dut =>
      initInputs(dut)

      expectRead(dut, CSRAddr.mcycle, 0)
      expectRead(dut, CSRAddr.minstret, 0)
      expectRead(dut, CSRAddr.cycle, 0)
      expectRead(dut, CSRAddr.instret, 0)

      dut.io.commit_count.poke(2.U)
      dut.clock.step(1)
      expectRead(dut, CSRAddr.mcycle, 1)
      expectRead(dut, CSRAddr.minstret, 2)
      expectRead(dut, CSRAddr.cycle, 1)
      expectRead(dut, CSRAddr.instret, 2)

      dut.io.commit_count.poke(1.U)
      dut.clock.step(1)
      expectRead(dut, CSRAddr.mcycle, 2)
      expectRead(dut, CSRAddr.minstret, 3)
      expectRead(dut, CSRAddr.cycle, 2)
      expectRead(dut, CSRAddr.instret, 3)
    }
  }

  it should "keep hpm counters read-only zero while allowing mhpmevent state" in {
    test(new CSRFile) { dut =>
      initInputs(dut)

      writeCsr(dut, "hb03".U, 0x1234)
      writeCsr(dut, "hc03".U, 0x5678)
      writeCsr(dut, "h323".U, BigInt("4000000000000000", 16))

      expectRead(dut, "hb03".U, 0)
      expectRead(dut, "hc03".U, 0)
      expectRead(dut, "h323".U, BigInt("4000000000000000", 16))
    }
  }

  it should "surface an enabled machine timer interrupt" in {
    test(new CSRFile) { dut =>
      initInputs(dut)

      writeCsr(dut, CSRAddr.mie, BigInt(1) << 7)
      writeCsr(dut, CSRAddr.mstatus, BigInt(1) << 3)

      dut.io.interrupts.mtip.poke(true.B)
      dut.io.interrupt.valid.expect(true.B)
      dut.io.interrupt.bits.cause.expect(7.U)
      dut.io.wfi_wake.expect(true.B)
      expectRead(dut, CSRAddr.mip, BigInt(1) << 7)

      dut.io.trap.valid.poke(true.B)
      dut.io.trap.bits.interrupt.poke(true.B)
      dut.io.trap.bits.cause.poke(7.U)
      dut.io.trap.bits.trap_pc.poke(BigInt("80001234", 16).U)
      dut.clock.step(1)

      expectRead(dut, CSRAddr.mcause, BigInt("8000000000000007", 16))
      expectRead(dut, CSRAddr.mepc, BigInt("80001234", 16))
      dut.io.priv_mode.expect(PrivMode.M)
    }
  }

  it should "wake WFI for a locally enabled pending interrupt with global interrupts disabled" in {
    test(new CSRFile) { dut =>
      initInputs(dut)

      writeCsr(dut, CSRAddr.mie, BigInt(1) << 7)
      dut.io.interrupts.mtip.poke(true.B)

      dut.io.interrupt.valid.expect(false.B)
      dut.io.wfi_wake.expect(true.B)
    }
  }

  it should "support multiple read ports and export difftest state" in {
    test(new CSRFile) { dut =>
      initInputs(dut)

      writeCsr(dut, CSRAddr.mepc, 0x1000)
      writeCsr(dut, CSRAddr.sepc, 0x2000)

      expectRead(dut, CSRAddr.mepc, 0x1000, port = 0)
      expectRead(dut, CSRAddr.sepc, 0x2000, port = 1)

      dut.io.commit_count.poke(1.U)
      dut.clock.step(1)

      dut.io.difftest.mepc.expect(0x1000.U)
      dut.io.difftest.sepc.expect(0x2000.U)
      dut.io.difftest.privilegeMode.expect(PrivMode.M)
    }
  }
}
