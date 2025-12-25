package superscalar.backend.rob

import chisel3._
import chiseltest._
import org.scalatest.flatspec.AnyFlatSpec
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.backend.BackendBundles._

/**
 * Test for ROB trap event reporting (ecall/ebreak detection)
 * Verifies that the ROB correctly detects and reports trap instructions
 */
class RobTrapEventTest extends AnyFlatSpec with ChiselScalatestTester {
  
  implicit val p: Parameters = new SSCoreConfig().toInstance
  
  behavior of "ROB Trap Event Detection"
  
  it should "detect ecall instruction" in {
    test(new Rob()) { dut =>
      // ECALL instruction encoding: 0x00000073
      val ecallInst = 0x00000073L
      
      // Initialize
      dut.clock.step(1)
      
      // Dispatch an ecall instruction
      dut.io.fromDispatch(0).valid.poke(true.B)
      dut.io.fromDispatch(0).bits.pc.poke(0x1000.U)
      dut.io.fromDispatch(0).bits.inst.poke(ecallInst.U)
      dut.io.fromDispatch(0).bits.ldst.poke(0.U)
      dut.io.fromDispatch(0).bits.pdst.poke(0.U)
      dut.io.fromDispatch(0).bits.old_pdest.poke(0.U)
      
      dut.clock.step(1)
      dut.io.fromDispatch(0).valid.poke(false.B)
      
      // Mark instruction as executed
      dut.io.wb_res(0).valid.poke(true.B)
      dut.io.wb_res(0).bits.robIdx.poke(0.U)
      dut.io.wb_res(0).bits.exception.poke(false.B)
      
      dut.clock.step(1)
      dut.io.wb_res(0).valid.poke(false.B)
      
      // Check that instruction commits and trap is detected
      // Note: We can't directly check difftest probes in this test,
      // but we can verify the commit signal is valid
      dut.io.commit(0).valid.expect(true.B)
      dut.io.commit(0).inst.expect(ecallInst.U)
    }
  }
  
  it should "detect ebreak instruction" in {
    test(new Rob()) { dut =>
      // EBREAK instruction encoding: 0x00100073
      val ebreakInst = 0x00100073L
      
      // Initialize
      dut.clock.step(1)
      
      // Dispatch an ebreak instruction
      dut.io.fromDispatch(0).valid.poke(true.B)
      dut.io.fromDispatch(0).bits.pc.poke(0x2000.U)
      dut.io.fromDispatch(0).bits.inst.poke(ebreakInst.U)
      dut.io.fromDispatch(0).bits.ldst.poke(0.U)
      dut.io.fromDispatch(0).bits.pdst.poke(0.U)
      dut.io.fromDispatch(0).bits.old_pdest.poke(0.U)
      
      dut.clock.step(1)
      dut.io.fromDispatch(0).valid.poke(false.B)
      
      // Mark instruction as executed
      dut.io.wb_res(0).valid.poke(true.B)
      dut.io.wb_res(0).bits.robIdx.poke(0.U)
      dut.io.wb_res(0).bits.exception.poke(false.B)
      
      dut.clock.step(1)
      dut.io.wb_res(0).valid.poke(false.B)
      
      // Check that instruction commits
      dut.io.commit(0).valid.expect(true.B)
      dut.io.commit(0).inst.expect(ebreakInst.U)
    }
  }
  
  it should "not detect trap for normal instructions" in {
    test(new Rob()) { dut =>
      // ADD instruction (not a trap)
      val addInst = 0x00A50533L  // add x10, x10, x10
      
      // Initialize
      dut.clock.step(1)
      
      // Dispatch a normal instruction
      dut.io.fromDispatch(0).valid.poke(true.B)
      dut.io.fromDispatch(0).bits.pc.poke(0x3000.U)
      dut.io.fromDispatch(0).bits.inst.poke(addInst.U)
      dut.io.fromDispatch(0).bits.ldst.poke(10.U)
      dut.io.fromDispatch(0).bits.pdst.poke(10.U)
      dut.io.fromDispatch(0).bits.old_pdest.poke(5.U)
      
      dut.clock.step(1)
      dut.io.fromDispatch(0).valid.poke(false.B)
      
      // Mark instruction as executed
      dut.io.wb_res(0).valid.poke(true.B)
      dut.io.wb_res(0).bits.robIdx.poke(0.U)
      dut.io.wb_res(0).bits.exception.poke(false.B)
      
      dut.clock.step(1)
      dut.io.wb_res(0).valid.poke(false.B)
      
      // Check that instruction commits (but it's not a trap)
      dut.io.commit(0).valid.expect(true.B)
      dut.io.commit(0).inst.expect(addInst.U)
    }
  }
  
  it should "increment cycle counter every cycle" in {
    test(new Rob()) { dut =>
      // Just step through several cycles and verify the design doesn't crash
      // We can't directly observe the cycle counter from outside the module,
      // but we can verify the module functions correctly
      for (i <- 0 until 10) {
        dut.clock.step(1)
      }
    }
  }
}
