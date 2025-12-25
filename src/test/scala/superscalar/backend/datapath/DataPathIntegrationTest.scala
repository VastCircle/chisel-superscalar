package superscalar.backend.datapath

import chisel3._
import chiseltest._
import org.scalatest.flatspec.AnyFlatSpec
import org.chipsalliance.cde.config.Parameters
import superscalar.common._

/**
 * Integration tests for DataPath module
 * 
 * Tests the complete DataPath module with RegFile and RegisterReadControl integration
 * 
 * Requirements: 1.1, 1.2, 1.3, 2.1, 2.2, 2.3, 2.4, 3.1, 3.2, 3.3, 3.4, 3.5, 4.1, 4.2
 */
class DataPathIntegrationTest extends AnyFlatSpec with ChiselScalatestTester {
  implicit val p: Parameters = new SuperscalarConfig().toInstance
  
  behavior of "DataPath"
  
  it should "instantiate successfully with default configuration" in {
    val config = DataPathConfig(
      issueWidth = 2,
      writebackWidth = 2,
      numPhysRegs = 96,
      xlen = 64,
      enableExuBypass = false,
      enableDebug = false
    )
    
    test(new DataPath(config)) { dut =>
      // Just verify the module instantiates
      dut.clock.step(1)
    }
  }
  
  it should "perform basic read-write operations" in {
    val config = DataPathConfig(
      issueWidth = 1,
      writebackWidth = 1,
      numPhysRegs = 32,
      xlen = 64,
      enableExuBypass = false
    )
    
    test(new DataPath(config)) { dut =>
      // Initialize
      dut.io.flush.poke(false.B)
      dut.io.readReq(0).valid.poke(false.B)
      dut.io.readResp(0).ready.poke(true.B)
      dut.io.writeBack(0).valid.poke(false.B)
      
      // Step 1: Write data to register 5
      dut.io.writeBack(0).valid.poke(true.B)
      dut.io.writeBack(0).bits.pdest.poke(5.U)
      dut.io.writeBack(0).bits.data.poke(12345.U)
      dut.clock.step(1)
      
      // Step 2: Read from register 5 (should get the written value)
      dut.io.writeBack(0).valid.poke(false.B)
      dut.io.readReq(0).valid.poke(true.B)
      dut.io.readReq(0).bits.uop.prs1.poke(5.U)
      dut.io.readReq(0).bits.uop.prs2.poke(0.U)
      dut.io.readReq(0).bits.uop.prs3.poke(0.U)
      dut.clock.step(1)
      
      // Verify read response
      dut.io.readResp(0).valid.expect(true.B)
      dut.io.readResp(0).bits.rs1_data.expect(12345.U)
      dut.io.readResp(0).bits.rs2_data.expect(0.U)
      dut.io.readResp(0).bits.rs3_data.expect(0.U)
    }
  }
  
  it should "implement WriteBack bypass correctly" in {
    val config = DataPathConfig(
      issueWidth = 1,
      writebackWidth = 1,
      numPhysRegs = 32,
      xlen = 64,
      enableExuBypass = false
    )
    
    test(new DataPath(config)) { dut =>
      // Initialize
      dut.io.flush.poke(false.B)
      dut.io.readResp(0).ready.poke(true.B)
      
      // Simultaneously write to register 10 and read from register 10
      // The bypass should forward the write data to the read
      dut.io.writeBack(0).valid.poke(true.B)
      dut.io.writeBack(0).bits.pdest.poke(10.U)
      dut.io.writeBack(0).bits.data.poke(99999.U)
      
      dut.io.readReq(0).valid.poke(true.B)
      dut.io.readReq(0).bits.uop.prs1.poke(10.U)
      dut.io.readReq(0).bits.uop.prs2.poke(0.U)
      dut.io.readReq(0).bits.uop.prs3.poke(0.U)
      
      dut.clock.step(1)
      
      // Verify bypass forwarding
      // Requirement 3.4: WriteBack bypass should forward data
      dut.io.readResp(0).valid.expect(true.B)
      dut.io.readResp(0).bits.rs1_data.expect(99999.U)
    }
  }
  
  it should "handle multiple concurrent reads and writes" in {
    val config = DataPathConfig(
      issueWidth = 2,
      writebackWidth = 2,
      numPhysRegs = 32,
      xlen = 64,
      enableExuBypass = false
    )
    
    test(new DataPath(config)) { dut =>
      // Initialize
      dut.io.flush.poke(false.B)
      dut.io.readResp(0).ready.poke(true.B)
      dut.io.readResp(1).ready.poke(true.B)
      
      // Write to registers 1 and 2
      dut.io.writeBack(0).valid.poke(true.B)
      dut.io.writeBack(0).bits.pdest.poke(1.U)
      dut.io.writeBack(0).bits.data.poke(111.U)
      
      dut.io.writeBack(1).valid.poke(true.B)
      dut.io.writeBack(1).bits.pdest.poke(2.U)
      dut.io.writeBack(1).bits.data.poke(222.U)
      
      dut.clock.step(1)
      
      // Read from registers 1 and 2 simultaneously
      dut.io.writeBack(0).valid.poke(false.B)
      dut.io.writeBack(1).valid.poke(false.B)
      
      dut.io.readReq(0).valid.poke(true.B)
      dut.io.readReq(0).bits.uop.prs1.poke(1.U)
      dut.io.readReq(0).bits.uop.prs2.poke(0.U)
      dut.io.readReq(0).bits.uop.prs3.poke(0.U)
      
      dut.io.readReq(1).valid.poke(true.B)
      dut.io.readReq(1).bits.uop.prs1.poke(2.U)
      dut.io.readReq(1).bits.uop.prs2.poke(0.U)
      dut.io.readReq(1).bits.uop.prs3.poke(0.U)
      
      dut.clock.step(1)
      
      // Verify both reads
      // Requirement 2.4: Parallel reads should work independently
      dut.io.readResp(0).valid.expect(true.B)
      dut.io.readResp(0).bits.rs1_data.expect(111.U)
      
      dut.io.readResp(1).valid.expect(true.B)
      dut.io.readResp(1).bits.rs1_data.expect(222.U)
    }
  }
  
  it should "always return 0 for register 0" in {
    val config = DataPathConfig(
      issueWidth = 1,
      writebackWidth = 1,
      numPhysRegs = 32,
      xlen = 64,
      enableExuBypass = false
    )
    
    test(new DataPath(config)) { dut =>
      // Initialize
      dut.io.flush.poke(false.B)
      dut.io.readResp(0).ready.poke(true.B)
      
      // Try to write to register 0 (should be ignored)
      dut.io.writeBack(0).valid.poke(true.B)
      dut.io.writeBack(0).bits.pdest.poke(0.U)
      dut.io.writeBack(0).bits.data.poke(12345.U)
      dut.clock.step(1)
      
      // Read from register 0
      dut.io.writeBack(0).valid.poke(false.B)
      dut.io.readReq(0).valid.poke(true.B)
      dut.io.readReq(0).bits.uop.prs1.poke(0.U)
      dut.io.readReq(0).bits.uop.prs2.poke(0.U)
      dut.io.readReq(0).bits.uop.prs3.poke(0.U)
      dut.clock.step(1)
      
      // Verify register 0 is always 0
      // Requirement 2.5: Register 0 should always return 0
      dut.io.readResp(0).valid.expect(true.B)
      dut.io.readResp(0).bits.rs1_data.expect(0.U)
      dut.io.readResp(0).bits.rs2_data.expect(0.U)
      dut.io.readResp(0).bits.rs3_data.expect(0.U)
    }
  }
  
  it should "handle flush signal correctly" in {
    val config = DataPathConfig(
      issueWidth = 1,
      writebackWidth = 1,
      numPhysRegs = 32,
      xlen = 64,
      enableExuBypass = false
    )
    
    test(new DataPath(config)) { dut =>
      // Initialize
      dut.io.flush.poke(false.B)
      dut.io.readResp(0).ready.poke(true.B)
      
      // Set up a read request
      dut.io.readReq(0).valid.poke(true.B)
      dut.io.readReq(0).bits.uop.prs1.poke(5.U)
      dut.io.readReq(0).bits.uop.prs2.poke(0.U)
      dut.io.readReq(0).bits.uop.prs3.poke(0.U)
      
      // Assert flush
      dut.io.flush.poke(true.B)
      dut.clock.step(1)
      
      // Response should be invalid after flush
      dut.io.readResp(0).valid.expect(false.B)
      
      // Deassert flush
      dut.io.flush.poke(false.B)
      dut.clock.step(1)
      
      // Normal operation should resume
      dut.io.readResp(0).valid.expect(true.B)
    }
  }
  
  it should "work with Execute bypass enabled" in {
    val config = DataPathConfig(
      issueWidth = 1,
      writebackWidth = 1,
      numPhysRegs = 32,
      xlen = 64,
      enableExuBypass = true  // Enable Execute bypass
    )
    
    test(new DataPath(config)) { dut =>
      // Initialize
      dut.io.flush.poke(false.B)
      dut.io.readResp(0).ready.poke(true.B)
      
      // Set up Execute bypass
      dut.io.exuBypass.get(0).valid.poke(true.B)
      dut.io.exuBypass.get(0).bits.pdest.poke(7.U)
      dut.io.exuBypass.get(0).bits.data.poke(77777.U)
      
      // No WriteBack bypass
      dut.io.writeBack(0).valid.poke(false.B)
      
      // Read from register 7
      dut.io.readReq(0).valid.poke(true.B)
      dut.io.readReq(0).bits.uop.prs1.poke(7.U)
      dut.io.readReq(0).bits.uop.prs2.poke(0.U)
      dut.io.readReq(0).bits.uop.prs3.poke(0.U)
      
      dut.clock.step(1)
      
      // Verify Execute bypass forwarding
      // Requirement 3.5: Execute bypass should forward data
      dut.io.readResp(0).valid.expect(true.B)
      dut.io.readResp(0).bits.rs1_data.expect(77777.U)
    }
  }
  
  it should "prioritize WriteBack bypass over Execute bypass" in {
    val config = DataPathConfig(
      issueWidth = 1,
      writebackWidth = 1,
      numPhysRegs = 32,
      xlen = 64,
      enableExuBypass = true
    )
    
    test(new DataPath(config)) { dut =>
      // Initialize
      dut.io.flush.poke(false.B)
      dut.io.readResp(0).ready.poke(true.B)
      
      // Set up both WriteBack and Execute bypass for the same register
      dut.io.writeBack(0).valid.poke(true.B)
      dut.io.writeBack(0).bits.pdest.poke(8.U)
      dut.io.writeBack(0).bits.data.poke(88888.U)  // WriteBack data
      
      dut.io.exuBypass.get(0).valid.poke(true.B)
      dut.io.exuBypass.get(0).bits.pdest.poke(8.U)
      dut.io.exuBypass.get(0).bits.data.poke(99999.U)  // Execute data
      
      // Read from register 8
      dut.io.readReq(0).valid.poke(true.B)
      dut.io.readReq(0).bits.uop.prs1.poke(8.U)
      dut.io.readReq(0).bits.uop.prs2.poke(0.U)
      dut.io.readReq(0).bits.uop.prs3.poke(0.U)
      
      dut.clock.step(1)
      
      // Verify WriteBack bypass has priority
      // Requirement 3.3: WriteBack bypass should have higher priority
      dut.io.readResp(0).valid.expect(true.B)
      dut.io.readResp(0).bits.rs1_data.expect(88888.U)  // Should use WriteBack data
    }
  }
}
