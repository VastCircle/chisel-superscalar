package superscalar.backend.csr

import chisel3._
import chiseltest._
import org.scalatest.flatspec.AnyFlatSpec
import org.chipsalliance.cde.config.Parameters
import superscalar.common._

/**
 * Basic CSR File Tests
 * Tests core CSR read/write functionality and privilege mode tracking
 */
class CSRFileTest extends AnyFlatSpec with ChiselScalatestTester {
  
  implicit val p: Parameters = Parameters.empty.alterPartial {
    case SSCoreParamsKey => SSCoreParams()
  }
  
  behavior of "CSRFile"
  
  it should "initialize with machine mode privilege" in {
    test(new CSRFile) { dut =>
      dut.io.privMode.expect(PrivMode.M)
    }
  }
  
  it should "read and write machine-mode CSRs" in {
    test(new CSRFile) { dut =>
      // Write to mtvec
      dut.io.write.valid.poke(true.B)
      dut.io.write.bits.addr.poke(CSRAddr.mtvec)
      dut.io.write.bits.data.poke(0x80000000L.U)
      dut.clock.step(1)
      
      // Read from mtvec
      dut.io.write.valid.poke(false.B)
      dut.io.read(0).addr.poke(CSRAddr.mtvec)
      dut.clock.step(1)
      dut.io.read(0).data.expect(0x80000000L.U)
    }
  }
  
  it should "read and write mepc CSR" in {
    test(new CSRFile) { dut =>
      // Write to mepc
      dut.io.write.valid.poke(true.B)
      dut.io.write.bits.addr.poke(CSRAddr.mepc)
      dut.io.write.bits.data.poke(0x1000L.U)
      dut.clock.step(1)
      
      // Read from mepc
      dut.io.write.valid.poke(false.B)
      dut.io.read(0).addr.poke(CSRAddr.mepc)
      dut.clock.step(1)
      dut.io.read(0).data.expect(0x1000L.U)
    }
  }
  
  it should "read and write mcause CSR" in {
    test(new CSRFile) { dut =>
      // Write to mcause
      dut.io.write.valid.poke(true.B)
      dut.io.write.bits.addr.poke(CSRAddr.mcause)
      dut.io.write.bits.data.poke(0x8000000000000005L.U)  // Interrupt bit set, cause 5
      dut.clock.step(1)
      
      // Read from mcause
      dut.io.write.valid.poke(false.B)
      dut.io.read(0).addr.poke(CSRAddr.mcause)
      dut.clock.step(1)
      dut.io.read(0).data.expect(0x8000000000000005L.U)
    }
  }
  
  it should "read and write supervisor-mode CSRs" in {
    test(new CSRFile) { dut =>
      // Write to stvec
      dut.io.write.valid.poke(true.B)
      dut.io.write.bits.addr.poke(CSRAddr.stvec)
      dut.io.write.bits.data.poke(0x80001000L.U)
      dut.clock.step(1)
      
      // Read from stvec
      dut.io.write.valid.poke(false.B)
      dut.io.read(0).addr.poke(CSRAddr.stvec)
      dut.clock.step(1)
      dut.io.read(0).data.expect(0x80001000L.U)
    }
  }
  
  it should "handle exception trap to machine mode" in {
    test(new CSRFile) { dut =>
      // Set up mtvec
      dut.io.write.valid.poke(true.B)
      dut.io.write.bits.addr.poke(CSRAddr.mtvec)
      dut.io.write.bits.data.poke(0x80000000L.U)
      dut.clock.step(1)
      dut.io.write.valid.poke(false.B)
      
      // Trigger exception
      dut.io.trap.valid.poke(true.B)
      dut.io.trap.bits.exception.poke(true.B)
      dut.io.trap.bits.interrupt.poke(false.B)
      dut.io.trap.bits.cause.poke(2.U)  // Illegal instruction
      dut.io.trap.bits.trapPC.poke(0x1000L.U)
      dut.io.trap.bits.trapInst.poke(0.U)
      dut.clock.step(1)
      
      // Check that mepc was updated
      dut.io.trap.valid.poke(false.B)
      dut.io.read(0).addr.poke(CSRAddr.mepc)
      dut.clock.step(1)
      dut.io.read(0).data.expect(0x1000L.U)
      
      // Check that mcause was updated
      dut.io.read(0).addr.poke(CSRAddr.mcause)
      dut.clock.step(1)
      dut.io.read(0).data.expect(2.U)  // Exception cause 2
      
      // Check privilege mode is still M
      dut.io.privMode.expect(PrivMode.M)
    }
  }
  
  it should "handle interrupt trap to machine mode" in {
    test(new CSRFile) { dut =>
      // Trigger interrupt
      dut.io.trap.valid.poke(true.B)
      dut.io.trap.bits.exception.poke(false.B)
      dut.io.trap.bits.interrupt.poke(true.B)
      dut.io.trap.bits.cause.poke(7.U)  // Timer interrupt
      dut.io.trap.bits.trapPC.poke(0x2000L.U)
      dut.io.trap.bits.trapInst.poke(0.U)
      dut.clock.step(1)
      
      // Check that mepc was updated
      dut.io.trap.valid.poke(false.B)
      dut.io.read(0).addr.poke(CSRAddr.mepc)
      dut.clock.step(1)
      dut.io.read(0).data.expect(0x2000L.U)
      
      // Check that mcause was updated with interrupt bit set
      dut.io.read(0).addr.poke(CSRAddr.mcause)
      dut.clock.step(1)
      // Interrupt bit (bit 63) should be set
      val expectedCause = (1L << 63) | 7L
      dut.io.read(0).data.expect(expectedCause.U)
    }
  }
  
  it should "read and write mscratch" in {
    test(new CSRFile) { dut =>
      // Write to mscratch
      dut.io.write.valid.poke(true.B)
      dut.io.write.bits.addr.poke(CSRAddr.mscratch)
      dut.io.write.bits.data.poke(0xdeadbeefL.U)
      dut.clock.step(1)
      
      // Read from mscratch
      dut.io.write.valid.poke(false.B)
      dut.io.read(0).addr.poke(CSRAddr.mscratch)
      dut.clock.step(1)
      dut.io.read(0).data.expect(0xdeadbeefL.U)
    }
  }
  
  it should "read and write sscratch" in {
    test(new CSRFile) { dut =>
      // Write to sscratch
      dut.io.write.valid.poke(true.B)
      dut.io.write.bits.addr.poke(CSRAddr.sscratch)
      dut.io.write.bits.data.poke(0xcafebabeL.U)
      dut.clock.step(1)
      
      // Read from sscratch
      dut.io.write.valid.poke(false.B)
      dut.io.read(0).addr.poke(CSRAddr.sscratch)
      dut.clock.step(1)
      dut.io.read(0).data.expect(0xcafebabeL.U)
    }
  }
  
  it should "support multiple read ports" in {
    test(new CSRFile) { dut =>
      // Write to two different CSRs
      dut.io.write.valid.poke(true.B)
      dut.io.write.bits.addr.poke(CSRAddr.mepc)
      dut.io.write.bits.data.poke(0x1000L.U)
      dut.clock.step(1)
      
      dut.io.write.bits.addr.poke(CSRAddr.sepc)
      dut.io.write.bits.data.poke(0x2000L.U)
      dut.clock.step(1)
      
      // Read from both ports simultaneously
      dut.io.write.valid.poke(false.B)
      dut.io.read(0).addr.poke(CSRAddr.mepc)
      dut.io.read(1).addr.poke(CSRAddr.sepc)
      dut.clock.step(1)
      
      dut.io.read(0).data.expect(0x1000L.U)
      dut.io.read(1).data.expect(0x2000L.U)
    }
  }
  
  it should "export CSR state to difftest on commit" in {
    test(new CSRFile) { dut =>
      // Write some CSR values
      dut.io.write.valid.poke(true.B)
      dut.io.write.bits.addr.poke(CSRAddr.mepc)
      dut.io.write.bits.data.poke(0x1000L.U)
      dut.clock.step(1)
      
      // Trigger commit
      dut.io.write.valid.poke(false.B)
      dut.io.commitValid.poke(true.B)
      dut.clock.step(1)
      
      // Check difftest output
      dut.io.difftest.mepc.expect(0x1000L.U)
      dut.io.difftest.privilegeMode.expect(PrivMode.M)
    }
  }
}

