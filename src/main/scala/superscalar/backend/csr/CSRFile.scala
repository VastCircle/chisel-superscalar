package superscalar.backend.csr

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import freechips.rocketchip.rocket.{CSR => RocketCSR, PRV}
import difftest._

/**
 * CSR Address Constants
 * Based on RISC-V Privileged Specification
 */
object CSRAddr {
  // Machine-mode CSRs
  val mstatus    = 0x300.U(12.W)
  val misa       = 0x301.U(12.W)
  val medeleg    = 0x302.U(12.W)
  val mideleg    = 0x303.U(12.W)
  val mie        = 0x304.U(12.W)
  val mtvec      = 0x305.U(12.W)
  val mscratch   = 0x340.U(12.W)
  val mepc       = 0x341.U(12.W)
  val mcause     = 0x342.U(12.W)
  val mtval      = 0x343.U(12.W)
  val mip        = 0x344.U(12.W)
  
  // Supervisor-mode CSRs
  val sstatus    = 0x100.U(12.W)
  val sie        = 0x104.U(12.W)
  val stvec      = 0x105.U(12.W)
  val sscratch   = 0x140.U(12.W)
  val sepc       = 0x141.U(12.W)
  val scause     = 0x142.U(12.W)
  val stval      = 0x143.U(12.W)
  val sip        = 0x144.U(12.W)
  val satp       = 0x180.U(12.W)
}

/**
 * Privilege Mode Constants
 */
object PrivMode {
  val U = 0.U(2.W)  // User mode
  val S = 1.U(2.W)  // Supervisor mode
  val M = 3.U(2.W)  // Machine mode
}

/**
 * CSR Read/Write Bundle
 */
class CSRReadIO(implicit p: Parameters) extends SSBundle {
  val addr = Input(UInt(12.W))
  val data = Output(UInt(ssParams.xlen.W))
}

class CSRWriteIO(implicit p: Parameters) extends SSBundle {
  val addr = UInt(12.W)
  val data = UInt(ssParams.xlen.W)
}

/**
 * Exception/Interrupt Bundle
 */
class TrapIO(implicit p: Parameters) extends SSBundle {
  val exception = Bool()
  val interrupt = Bool()
  val cause = UInt(ssParams.xlen.W)
  val trapPC = UInt(ssParams.vaddrBitsExtended.W)
  val trapInst = UInt(32.W)
}

/**
 * CSR File Module
 * Implements RISC-V Control and Status Registers
 * 
 * Supports:
 * - Machine-mode CSRs (mstatus, mtvec, mepc, mcause, mip, mie, mscratch, mideleg, medeleg)
 * - Supervisor-mode CSRs (sstatus, stvec, sepc, scause, stval, sscratch, satp)
 * - Privilege mode tracking
 * - Exception/interrupt handling
 */
class CSRFile(implicit p: Parameters) extends SSModule {
  val io = IO(new Bundle {
    // Read ports (multiple read ports for parallel access)
    val read = Vec(2, new CSRReadIO)
    
    // Write port (single write port for commit stage)
    val write = Flipped(Valid(new CSRWriteIO))
    
    // Trap handling
    val trap = Input(Valid(new TrapIO))
    val trapReturn = Input(Bool())  // mret/sret instruction
    val trapReturnMode = Input(UInt(2.W))  // Which mode to return to
    
    // Current privilege mode output
    val privMode = Output(UInt(2.W))
    
    // Difftest export
    val difftest = Output(new DiffCSRState)
    
    // Commit signal to trigger CSR state export
    val commitValid = Input(Bool())
  })
  
  // ========== Machine-mode CSRs ==========
  
  // mstatus - Machine Status Register
  // Simplified implementation with key fields
  val reg_mstatus = RegInit(0.U(ssParams.xlen.W))
  val mstatus_mie  = reg_mstatus(3)   // Machine Interrupt Enable
  val mstatus_mpie = reg_mstatus(7)   // Previous MIE
  val mstatus_mpp  = reg_mstatus(12, 11)  // Previous Privilege Mode
  val mstatus_sie  = reg_mstatus(1)   // Supervisor Interrupt Enable
  val mstatus_spie = reg_mstatus(5)   // Previous SIE
  val mstatus_spp  = reg_mstatus(8)   // Previous Privilege Mode (S-mode)
  
  // mtvec - Machine Trap Vector
  val reg_mtvec = RegInit(0.U(ssParams.xlen.W))
  
  // mepc - Machine Exception Program Counter
  val reg_mepc = RegInit(0.U(ssParams.xlen.W))
  
  // mcause - Machine Cause Register
  val reg_mcause = RegInit(0.U(ssParams.xlen.W))
  
  // mtval - Machine Trap Value
  val reg_mtval = RegInit(0.U(ssParams.xlen.W))
  
  // mip - Machine Interrupt Pending
  val reg_mip = RegInit(0.U(ssParams.xlen.W))
  
  // mie - Machine Interrupt Enable
  val reg_mie = RegInit(0.U(ssParams.xlen.W))
  
  // mscratch - Machine Scratch Register
  val reg_mscratch = RegInit(0.U(ssParams.xlen.W))
  
  // mideleg - Machine Interrupt Delegation
  val reg_mideleg = RegInit(0.U(ssParams.xlen.W))
  
  // medeleg - Machine Exception Delegation
  val reg_medeleg = RegInit(0.U(ssParams.xlen.W))
  
  // ========== Supervisor-mode CSRs ==========
  
  // stvec - Supervisor Trap Vector
  val reg_stvec = RegInit(0.U(ssParams.xlen.W))
  
  // sepc - Supervisor Exception Program Counter
  val reg_sepc = RegInit(0.U(ssParams.xlen.W))
  
  // scause - Supervisor Cause Register
  val reg_scause = RegInit(0.U(ssParams.xlen.W))
  
  // stval - Supervisor Trap Value
  val reg_stval = RegInit(0.U(ssParams.xlen.W))
  
  // sscratch - Supervisor Scratch Register
  val reg_sscratch = RegInit(0.U(ssParams.xlen.W))
  
  // satp - Supervisor Address Translation and Protection
  val reg_satp = RegInit(0.U(ssParams.xlen.W))
  
  // ========== Privilege Mode ==========
  val reg_privMode = RegInit(PrivMode.M)  // Start in Machine mode
  io.privMode := reg_privMode
  
  // ========== CSR Read Logic ==========
  for (i <- 0 until 2) {
    val readData = WireDefault(0.U(ssParams.xlen.W))
    
    switch (io.read(i).addr) {
      // Machine-mode CSRs
      is (CSRAddr.mstatus)  { readData := reg_mstatus }
      is (CSRAddr.mtvec)    { readData := reg_mtvec }
      is (CSRAddr.mepc)     { readData := reg_mepc }
      is (CSRAddr.mcause)   { readData := reg_mcause }
      is (CSRAddr.mtval)    { readData := reg_mtval }
      is (CSRAddr.mip)      { readData := reg_mip }
      is (CSRAddr.mie)      { readData := reg_mie }
      is (CSRAddr.mscratch) { readData := reg_mscratch }
      is (CSRAddr.mideleg)  { readData := reg_mideleg }
      is (CSRAddr.medeleg)  { readData := reg_medeleg }
      
      // Supervisor-mode CSRs
      is (CSRAddr.sstatus) {
        // sstatus is a restricted view of mstatus
        val sstatus_mask = "h80000003000de162".U(ssParams.xlen.W)
        readData := reg_mstatus & sstatus_mask
      }
      is (CSRAddr.stvec)    { readData := reg_stvec }
      is (CSRAddr.sepc)     { readData := reg_sepc }
      is (CSRAddr.scause)   { readData := reg_scause }
      is (CSRAddr.stval)    { readData := reg_stval }
      is (CSRAddr.sscratch) { readData := reg_sscratch }
      is (CSRAddr.satp)     { readData := reg_satp }
      is (CSRAddr.sip) {
        // sip is a restricted view of mip
        val sip_mask = "h222".U(ssParams.xlen.W)
        readData := reg_mip & sip_mask
      }
      is (CSRAddr.sie) {
        // sie is a restricted view of mie
        val sie_mask = "h222".U(ssParams.xlen.W)
        readData := reg_mie & sie_mask
      }
    }
    
    io.read(i).data := readData
  }
  
  // ========== CSR Write Logic ==========
  when (io.write.valid) {
    val writeAddr = io.write.bits.addr
    val writeData = io.write.bits.data
    
    // Check privilege level for access control
    val csrPriv = writeAddr(9, 8)  // Privilege level encoded in CSR address
    val hasAccess = reg_privMode >= csrPriv
    
    when (hasAccess) {
      switch (writeAddr) {
        // Machine-mode CSRs
        is (CSRAddr.mstatus) {
          // Only write legal fields of mstatus
          val mstatus_mask = "h807ff9bb".U(ssParams.xlen.W)
          reg_mstatus := (writeData & mstatus_mask) | (reg_mstatus & ~mstatus_mask)
        }
        is (CSRAddr.mtvec)    { reg_mtvec := writeData }
        is (CSRAddr.mepc)     { reg_mepc := writeData & ~1.U(ssParams.xlen.W) }  // Clear bit 0
        is (CSRAddr.mcause)   { reg_mcause := writeData }
        is (CSRAddr.mtval)    { reg_mtval := writeData }
        is (CSRAddr.mip)      { reg_mip := writeData }
        is (CSRAddr.mie)      { reg_mie := writeData }
        is (CSRAddr.mscratch) { reg_mscratch := writeData }
        is (CSRAddr.mideleg)  { reg_mideleg := writeData }
        is (CSRAddr.medeleg)  { reg_medeleg := writeData }
        
        // Supervisor-mode CSRs
        is (CSRAddr.sstatus) {
          // sstatus writes affect mstatus
          val sstatus_mask = "h80000003000de162".U(ssParams.xlen.W)
          reg_mstatus := (writeData & sstatus_mask) | (reg_mstatus & ~sstatus_mask)
        }
        is (CSRAddr.stvec)    { reg_stvec := writeData }
        is (CSRAddr.sepc)     { reg_sepc := writeData & ~1.U(ssParams.xlen.W) }  // Clear bit 0
        is (CSRAddr.scause)   { reg_scause := writeData }
        is (CSRAddr.stval)    { reg_stval := writeData }
        is (CSRAddr.sscratch) { reg_sscratch := writeData }
        is (CSRAddr.satp)     { reg_satp := writeData }
        is (CSRAddr.sip) {
          // sip writes affect mip
          val sip_mask = "h222".U(ssParams.xlen.W)
          reg_mip := (writeData & sip_mask) | (reg_mip & ~sip_mask)
        }
        is (CSRAddr.sie) {
          // sie writes affect mie
          val sie_mask = "h222".U(ssParams.xlen.W)
          reg_mie := (writeData & sie_mask) | (reg_mie & ~sie_mask)
        }
      }
    }
  }
  
  // ========== Exception/Interrupt Handling ==========
  when (io.trap.valid) {
    val isInterrupt = io.trap.bits.interrupt
    val cause = io.trap.bits.cause
    val trapPC = io.trap.bits.trapPC
    
    // Determine if trap should be delegated to S-mode
    val delegateToS = reg_privMode <= PrivMode.S && (
      (isInterrupt && reg_mideleg(cause(3, 0))) ||
      (!isInterrupt && reg_medeleg(cause(3, 0)))
    )
    
    when (delegateToS) {
      // Trap to S-mode
      // Set interrupt bit (bit 63) and cause code
      val interruptBit = Mux(isInterrupt, 1.U(1.W), 0.U(1.W))
      reg_scause := Cat(interruptBit, cause(62, 0))
      reg_sepc := trapPC
      reg_stval := io.trap.bits.trapPC  // Simplified: use PC as trap value
      
      // Update sstatus (via mstatus)
      val new_mstatus = WireDefault(reg_mstatus)
      new_mstatus := Cat(
        reg_mstatus(ssParams.xlen - 1, 9),
        reg_privMode(0),  // SPP = current privilege mode
        reg_mstatus(7, 6),
        mstatus_sie,      // SPIE = current SIE
        reg_mstatus(4, 2),
        0.U(1.W),         // SIE = 0 (disable interrupts)
        reg_mstatus(0)
      )
      reg_mstatus := new_mstatus
      
      // Update privilege mode
      reg_privMode := PrivMode.S
    } .otherwise {
      // Trap to M-mode
      // Set interrupt bit (bit 63) and cause code
      val interruptBit = Mux(isInterrupt, 1.U(1.W), 0.U(1.W))
      reg_mcause := Cat(interruptBit, cause(62, 0))
      reg_mepc := trapPC
      reg_mtval := io.trap.bits.trapPC  // Simplified: use PC as trap value
      
      // Update mstatus
      val new_mstatus = WireDefault(reg_mstatus)
      new_mstatus := Cat(
        reg_mstatus(ssParams.xlen - 1, 13),
        reg_privMode,     // MPP = current privilege mode
        reg_mstatus(10, 8),
        mstatus_mie,      // MPIE = current MIE
        reg_mstatus(6, 4),
        0.U(1.W),         // MIE = 0 (disable interrupts)
        reg_mstatus(2, 0)
      )
      reg_mstatus := new_mstatus
      
      // Update privilege mode
      reg_privMode := PrivMode.M
    }
  }
  
  // ========== Trap Return Handling (mret/sret) ==========
  when (io.trapReturn) {
    when (io.trapReturnMode === PrivMode.M) {
      // mret: return from M-mode trap
      val new_mstatus = WireDefault(reg_mstatus)
      new_mstatus := Cat(
        reg_mstatus(ssParams.xlen - 1, 13),
        PrivMode.U,       // MPP = U (least privilege)
        reg_mstatus(10, 8),
        1.U(1.W),         // MPIE = 1
        reg_mstatus(6, 4),
        mstatus_mpie,     // MIE = MPIE
        reg_mstatus(2, 0)
      )
      reg_mstatus := new_mstatus
      
      // Return to previous privilege mode
      reg_privMode := mstatus_mpp
    } .elsewhen (io.trapReturnMode === PrivMode.S) {
      // sret: return from S-mode trap
      val new_mstatus = WireDefault(reg_mstatus)
      new_mstatus := Cat(
        reg_mstatus(ssParams.xlen - 1, 9),
        0.U(1.W),         // SPP = U
        reg_mstatus(7, 6),
        1.U(1.W),         // SPIE = 1
        reg_mstatus(4, 2),
        mstatus_spie,     // SIE = SPIE
        reg_mstatus(0)
      )
      reg_mstatus := new_mstatus
      
      // Return to previous privilege mode (U or S)
      reg_privMode := Mux(mstatus_spp, PrivMode.S, PrivMode.U)
    }
  }
  
  // ========== Difftest CSR State Export ==========
  // Export CSR state when any instruction commits
  val diffCSRState = DifftestModule(new DiffCSRState, delay = 1, dontCare = false)
  
  // Always connect CSR state to difftest probe
  // The probe will only be sampled when commit occurs
  diffCSRState.privilegeMode := reg_privMode
  diffCSRState.mstatus := reg_mstatus
  diffCSRState.sstatus := reg_mstatus & "h80000003000de162".U(ssParams.xlen.W)
  diffCSRState.mepc := reg_mepc
  diffCSRState.sepc := reg_sepc
  diffCSRState.mtval := reg_mtval
  diffCSRState.stval := reg_stval
  diffCSRState.mtvec := reg_mtvec
  diffCSRState.stvec := reg_stvec
  diffCSRState.mcause := reg_mcause
  diffCSRState.scause := reg_scause
  diffCSRState.satp := reg_satp
  diffCSRState.mip := reg_mip
  diffCSRState.mie := reg_mie
  diffCSRState.mscratch := reg_mscratch
  diffCSRState.sscratch := reg_sscratch
  diffCSRState.mideleg := reg_mideleg
  diffCSRState.medeleg := reg_medeleg
  diffCSRState.coreid := 0.U  // Single core for now
  
  // Also export to io.difftest for external access
  io.difftest.privilegeMode := reg_privMode
  io.difftest.mstatus := reg_mstatus
  io.difftest.sstatus := reg_mstatus & "h80000003000de162".U(ssParams.xlen.W)
  io.difftest.mepc := reg_mepc
  io.difftest.sepc := reg_sepc
  io.difftest.mtval := reg_mtval
  io.difftest.stval := reg_stval
  io.difftest.mtvec := reg_mtvec
  io.difftest.stvec := reg_stvec
  io.difftest.mcause := reg_mcause
  io.difftest.scause := reg_scause
  io.difftest.satp := reg_satp
  io.difftest.mip := reg_mip
  io.difftest.mie := reg_mie
  io.difftest.mscratch := reg_mscratch
  io.difftest.sscratch := reg_sscratch
  io.difftest.mideleg := reg_mideleg
  io.difftest.medeleg := reg_medeleg
  io.difftest.coreid := 0.U  // Single core for now
}

