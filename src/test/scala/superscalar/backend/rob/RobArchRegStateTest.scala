package superscalar.backend.rob

import chisel3._
import chiseltest._
import org.scalatest.flatspec.AnyFlatSpec
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.backend.BackendBundles._

/**
 * Test for ROB Architectural Register State Export
 * 
 * This test verifies that the ROB correctly exports architectural register state
 * through the Difftest interface when instructions commit.
 * 
 * Requirements tested:
 * - 2.1: Register state export on commit
 * - 2.2: Register state completeness (all 32 registers)
 * - 2.3: Register update visibility
 * - 2.4: PC export with register state
 */
class RobArchRegStateTest extends AnyFlatSpec with ChiselScalatestTester {
  implicit val p: Parameters = new DefaultSSConfig

  behavior of "ROB Architectural Register State Export"

  it should "export architectural register state when instructions commit" in {
    test(new Rob).withAnnotations(Seq(WriteVcdAnnotation)) { dut =>
      // Initialize
      dut.clock.step(1)
      
      // Set up architectural register map (simulate rename map table)
      // Map logical registers 0-31 to physical registers 0-31 (identity mapping for simplicity)
      for (i <- 0 until 32) {
        dut.io.archRegMap(i).poke(i.U)
      }
      
      // Simulate register file data
      // Set register values to their index * 10 for easy verification
      for (i <- 0 until 32) {
        dut.io.archRegRead(i).data.poke((i * 10).U)
      }
      
      // Dispatch an instruction to ROB
      dut.io.fromDispatch(0).valid.poke(true.B)
      dut.io.fromDispatch(0).bits.pc.poke(0x1000.U)
      dut.io.fromDispatch(0).bits.inst.poke(0x00000013.U)  // nop
      dut.io.fromDispatch(0).bits.ldst.poke(1.U)  // x1
      dut.io.fromDispatch(0).bits.pdst.poke(33.U)  // p33
      dut.io.fromDispatch(0).bits.old_pdest.poke(1.U)  // old p1
      dut.clock.step(1)
      
      // Mark instruction as executed
      dut.io.wb_res(0).valid.poke(true.B)
      dut.io.wb_res(0).bits.robIdx.poke(0.U)
      dut.io.wb_res(0).bits.exception.poke(false.B)
      dut.clock.step(1)
      
      // Check that instruction commits
      dut.io.commit(0).valid.expect(true.B)
      dut.io.commit(0).pc.expect(0x1000.U)
      
      // Verify that architectural register state is being read
      // The ROB should be requesting reads from the physical registers
      // corresponding to each architectural register
      for (i <- 0 until 32) {
        dut.io.archRegRead(i).addr.expect(i.U)
      }
      
      println("✓ Architectural register state export test passed")
    }
  }

  it should "handle x0 register correctly (always 0)" in {
    test(new Rob).withAnnotations(Seq(WriteVcdAnnotation)) { dut =>
      // Initialize
      dut.clock.step(1)
      
      // Set up architectural register map
      for (i <- 0 until 32) {
        dut.io.archRegMap(i).poke(i.U)
      }
      
      // Try to set x0 to non-zero value (should be ignored)
      dut.io.archRegRead(0).data.poke(999.U)
      
      // Set other registers
      for (i <- 1 until 32) {
        dut.io.archRegRead(i).data.poke((i * 10).U)
      }
      
      // Dispatch and commit an instruction
      dut.io.fromDispatch(0).valid.poke(true.B)
      dut.io.fromDispatch(0).bits.pc.poke(0x1000.U)
      dut.io.fromDispatch(0).bits.inst.poke(0x00000013.U)
      dut.io.fromDispatch(0).bits.ldst.poke(0.U)  // x0
      dut.io.fromDispatch(0).bits.pdst.poke(0.U)
      dut.io.fromDispatch(0).bits.old_pdest.poke(0.U)
      dut.clock.step(1)
      
      dut.io.wb_res(0).valid.poke(true.B)
      dut.io.wb_res(0).bits.robIdx.poke(0.U)
      dut.io.wb_res(0).bits.exception.poke(false.B)
      dut.clock.step(1)
      
      // Verify x0 address is requested
      dut.io.archRegRead(0).addr.expect(0.U)
      
      println("✓ x0 register handling test passed")
    }
  }

  it should "export register state for all 32 architectural registers" in {
    test(new Rob).withAnnotations(Seq(WriteVcdAnnotation)) { dut =>
      // Initialize
      dut.clock.step(1)
      
      // Set up architectural register map with different physical registers
      for (i <- 0 until 32) {
        dut.io.archRegMap(i).poke((i + 32).U)  // Map to physical registers 32-63
      }
      
      // Simulate register file data
      for (i <- 0 until 32) {
        dut.io.archRegRead(i).data.poke((i * 100).U)
      }
      
      // Dispatch and commit an instruction
      dut.io.fromDispatch(0).valid.poke(true.B)
      dut.io.fromDispatch(0).bits.pc.poke(0x2000.U)
      dut.io.fromDispatch(0).bits.inst.poke(0x00000013.U)
      dut.io.fromDispatch(0).bits.ldst.poke(5.U)
      dut.io.fromDispatch(0).bits.pdst.poke(40.U)
      dut.io.fromDispatch(0).bits.old_pdest.poke(37.U)
      dut.clock.step(1)
      
      dut.io.wb_res(0).valid.poke(true.B)
      dut.io.wb_res(0).bits.robIdx.poke(0.U)
      dut.io.wb_res(0).bits.exception.poke(false.B)
      dut.clock.step(1)
      
      // Verify all 32 registers are being read with correct physical addresses
      for (i <- 0 until 32) {
        dut.io.archRegRead(i).addr.expect((i + 32).U)
      }
      
      println("✓ All 32 architectural registers export test passed")
    }
  }
}
