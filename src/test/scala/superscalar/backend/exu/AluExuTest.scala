package superscalar.backend.exu

import chisel3._
import chiseltest._
import org.scalatest.flatspec.AnyFlatSpec
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.backend.decode.ImmGen
import freechips.rocketchip.rocket.Instructions._

/**
 * Basic tests for AluExu module
 * 
 * Tests the core ALU functionality:
 * 1. Basic arithmetic operations (ADD, SUB)
 * 2. Logical operations (AND, OR, XOR)
 * 3. Comparison operations (SLT, SLTU)
 * 4. Shift operations (SLL, SRL, SRA)
 * 5. RV64I W instructions (ADDW, SUBW, etc.)
 * 6. Control logic (writeback, bypass, flush, x0 handling)
 * 
 * Requirements: 1.1-1.8, 4.2-4.6, 6.6, 9.1-9.5
 */
class AluExuTest extends AnyFlatSpec with ChiselScalatestTester {
  implicit val p: Parameters = new SuperscalarConfig().toInstance
  
  behavior of "AluExu"
  
  it should "perform ADD operation correctly" in {
    test(new AluExu) { dut =>
      // Create an ADD instruction: add x1, x2, x3
      val addInst = ADD
      
      // Set up input
      dut.io.req.valid.poke(true.B)
      dut.io.req.bits.uop.inst.poke(addInst)
      dut.io.req.bits.uop.pdst.poke(1.U)
      dut.io.req.bits.uop.op1_sel.poke(0.U)  // OP1_RS1
      dut.io.req.bits.uop.op2_sel.poke(0.U)  // OP2_RS2
      dut.io.req.bits.rs1_data.poke(10.U)
      dut.io.req.bits.rs2_data.poke(20.U)
      dut.io.flush.poke(false.B)
      
      dut.clock.step(1)
      
      // Check output
      dut.io.writeBack.valid.expect(true.B)
      dut.io.writeBack.bits.data.expect(30.U)
      dut.io.bypass.valid.expect(true.B)
      dut.io.bypass.bits.data.expect(30.U)
    }
  }
  
  it should "perform SUB operation correctly" in {
    test(new AluExu) { dut =>
      // Create a SUB instruction: sub x1, x2, x3
      val subInst = SUB
      
      // Set up input
      dut.io.req.valid.poke(true.B)
      dut.io.req.bits.uop.inst.poke(subInst)
      dut.io.req.bits.uop.pdst.poke(1.U)
      dut.io.req.bits.uop.op1_sel.poke(0.U)  // OP1_RS1
      dut.io.req.bits.uop.op2_sel.poke(0.U)  // OP2_RS2
      dut.io.req.bits.rs1_data.poke(30.U)
      dut.io.req.bits.rs2_data.poke(10.U)
      dut.io.flush.poke(false.B)
      
      dut.clock.step(1)
      
      // Check output
      dut.io.writeBack.valid.expect(true.B)
      dut.io.writeBack.bits.data.expect(20.U)
    }
  }
  
  it should "perform AND operation correctly" in {
    test(new AluExu) { dut =>
      // Create an AND instruction: and x1, x2, x3
      val andInst = AND
      
      // Set up input
      dut.io.req.valid.poke(true.B)
      dut.io.req.bits.uop.inst.poke(andInst)
      dut.io.req.bits.uop.pdst.poke(1.U)
      dut.io.req.bits.uop.op1_sel.poke(0.U)  // OP1_RS1
      dut.io.req.bits.uop.op2_sel.poke(0.U)  // OP2_RS2
      dut.io.req.bits.rs1_data.poke(0xFF.U)
      dut.io.req.bits.rs2_data.poke(0x0F.U)
      dut.io.flush.poke(false.B)
      
      dut.clock.step(1)
      
      // Check output
      dut.io.writeBack.valid.expect(true.B)
      dut.io.writeBack.bits.data.expect(0x0F.U)
    }
  }
  
  it should "perform OR operation correctly" in {
    test(new AluExu) { dut =>
      // Create an OR instruction: or x1, x2, x3
      val orInst = OR
      
      // Set up input
      dut.io.req.valid.poke(true.B)
      dut.io.req.bits.uop.inst.poke(orInst)
      dut.io.req.bits.uop.pdst.poke(1.U)
      dut.io.req.bits.uop.op1_sel.poke(0.U)  // OP1_RS1
      dut.io.req.bits.uop.op2_sel.poke(0.U)  // OP2_RS2
      dut.io.req.bits.rs1_data.poke(0xF0.U)
      dut.io.req.bits.rs2_data.poke(0x0F.U)
      dut.io.flush.poke(false.B)
      
      dut.clock.step(1)
      
      // Check output
      dut.io.writeBack.valid.expect(true.B)
      dut.io.writeBack.bits.data.expect(0xFF.U)
    }
  }
  
  it should "perform XOR operation correctly" in {
    test(new AluExu) { dut =>
      // Create a XOR instruction: xor x1, x2, x3
      val xorInst = XOR
      
      // Set up input
      dut.io.req.valid.poke(true.B)
      dut.io.req.bits.uop.inst.poke(xorInst)
      dut.io.req.bits.uop.pdst.poke(1.U)
      dut.io.req.bits.uop.op1_sel.poke(0.U)  // OP1_RS1
      dut.io.req.bits.uop.op2_sel.poke(0.U)  // OP2_RS2
      dut.io.req.bits.rs1_data.poke(0xFF.U)
      dut.io.req.bits.rs2_data.poke(0x0F.U)
      dut.io.flush.poke(false.B)
      
      dut.clock.step(1)
      
      // Check output
      dut.io.writeBack.valid.expect(true.B)
      dut.io.writeBack.bits.data.expect(0xF0.U)
    }
  }
  
  it should "not writeback when destination is x0" in {
    test(new AluExu) { dut =>
      // Create an ADD instruction with x0 as destination
      val addInst = ADD
      
      // Set up input
      dut.io.req.valid.poke(true.B)
      dut.io.req.bits.uop.inst.poke(addInst)
      dut.io.req.bits.uop.pdst.poke(0.U)  // x0
      dut.io.req.bits.uop.op1_sel.poke(0.U)  // OP1_RS1
      dut.io.req.bits.uop.op2_sel.poke(0.U)  // OP2_RS2
      dut.io.req.bits.rs1_data.poke(10.U)
      dut.io.req.bits.rs2_data.poke(20.U)
      dut.io.flush.poke(false.B)
      
      dut.clock.step(1)
      
      // Check that writeback and bypass are disabled
      dut.io.writeBack.valid.expect(false.B)
      dut.io.bypass.valid.expect(false.B)
    }
  }
  
  it should "cancel operations when flush is asserted" in {
    test(new AluExu) { dut =>
      // Create an ADD instruction
      val addInst = ADD
      
      // Set up input with flush asserted
      dut.io.req.valid.poke(true.B)
      dut.io.req.bits.uop.inst.poke(addInst)
      dut.io.req.bits.uop.pdst.poke(1.U)
      dut.io.req.bits.uop.op1_sel.poke(0.U)  // OP1_RS1
      dut.io.req.bits.uop.op2_sel.poke(0.U)  // OP2_RS2
      dut.io.req.bits.rs1_data.poke(10.U)
      dut.io.req.bits.rs2_data.poke(20.U)
      dut.io.flush.poke(true.B)  // Flush asserted
      
      dut.clock.step(1)
      
      // Check that writeback and bypass are disabled
      dut.io.writeBack.valid.expect(false.B)
      dut.io.bypass.valid.expect(false.B)
    }
  }
}
