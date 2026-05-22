package superscalar.backend.csr

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import freechips.rocketchip.rocket.Causes
import difftest._
import superscalar.mmu.MmuCsrContext


/**
 * CSR Address Constants
 * Mirrors the CSR set implemented by NutShell's CSR mapping.
 */
object CSRAddr {
  // Supervisor trap setup / handling
  val sstatus    = 0x100.U(12.W)
  val sie        = 0x104.U(12.W)
  val stvec      = 0x105.U(12.W)
  val scounteren = 0x106.U(12.W)
  val sscratch   = 0x140.U(12.W)
  val sepc       = 0x141.U(12.W)
  val scause     = 0x142.U(12.W)
  val stval      = 0x143.U(12.W)
  val sip        = 0x144.U(12.W)
  val satp       = 0x180.U(12.W)

  // Machine information
  val mvendorid  = 0xF11.U(12.W)
  val marchid    = 0xF12.U(12.W)
  val mimpid     = 0xF13.U(12.W)
  val mhartid    = 0xF14.U(12.W)

  // Machine trap setup / handling
  val mstatus    = 0x300.U(12.W)
  val misa       = 0x301.U(12.W)
  val medeleg    = 0x302.U(12.W)
  val mideleg    = 0x303.U(12.W)
  val mie        = 0x304.U(12.W)
  val mtvec      = 0x305.U(12.W)
  val mcounteren = 0x306.U(12.W)
  val mscratch   = 0x340.U(12.W)
  val mepc       = 0x341.U(12.W)
  val mcause     = 0x342.U(12.W)
  val mtval      = 0x343.U(12.W)
  val mip        = 0x344.U(12.W)

  // PMP
  val pmpcfg0    = 0x3A0.U(12.W)
  val pmpcfg1    = 0x3A1.U(12.W)
  val pmpcfg2    = 0x3A2.U(12.W)
  val pmpcfg3    = 0x3A3.U(12.W)
  val pmpaddr0   = 0x3B0.U(12.W)
  val pmpaddr1   = 0x3B1.U(12.W)
  val pmpaddr2   = 0x3B2.U(12.W)
  val pmpaddr3   = 0x3B3.U(12.W)

  // Performance counters
  val perfCounterBase  = 0xB00.U(12.W)
  val perfCounterLast  = 0xB7F.U(12.W)
  val userPerfCounterBase = 0xC00.U(12.W)
  val userPerfCounterLast = 0xC7F.U(12.W)
  val perfCounterCount = 0x80
  val mcycle           = 0xB00.U(12.W)
  val minstret         = 0xB02.U(12.W)
  val cycle            = 0xC00.U(12.W)
  val instret          = 0xC02.U(12.W)

  private val implemented = Seq(
    sstatus, sie, stvec, scounteren, sscratch, sepc, scause, stval, sip, satp,
    mvendorid, marchid, mimpid, mhartid,
    mstatus, misa, medeleg, mideleg, mie, mtvec, mcounteren, mscratch, mepc, mcause, mtval, mip,
    pmpcfg0, pmpcfg1, pmpcfg2, pmpcfg3, pmpaddr0, pmpaddr1, pmpaddr2, pmpaddr3
  )

  def isPerfCounter(addr: UInt): Bool =
    addr >= perfCounterBase && addr <= perfCounterLast

  def isUserPerfCounter(addr: UInt): Bool =
    addr >= userPerfCounterBase && addr <= userPerfCounterLast

  def perfCounterIdx(addr: UInt): UInt = addr(log2Ceil(perfCounterCount) - 1, 0)

  def isImplemented(addr: UInt): Bool =
    implemented.map(_ === addr).reduce(_ || _) || isPerfCounter(addr) || isUserPerfCounter(addr)
}

/**
 * Privilege Mode Constants
 */
object PrivMode {
  val U = 0.U(2.W)
  val S = 1.U(2.W)
  val M = 3.U(2.W)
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
  val trapValue = UInt(ssParams.xlen.W)
}

/**
 * CSR File Module
 * Implements the CSR subset currently exposed by NutShell.
 */
class CSRFile(implicit p: Parameters) extends SSModule {
  require(ssParams.xlen == 64, "CSRFile currently assumes RV64 CSR encodings")

  val io = IO(new Bundle {
    val read = Vec(2, new CSRReadIO)
    val write = Flipped(Valid(new CSRWriteIO))

    val trap = Input(Valid(new TrapIO))
    val trapReturn = Input(Bool())
    val trapReturnMode = Input(UInt(2.W))

    val privMode = Output(UInt(2.W))
    val trapTarget = Output(UInt(ssParams.vaddrBitsExtended.W))
    val trapReturnTarget = Output(UInt(ssParams.vaddrBitsExtended.W))
    val hartId = Input(UInt(ssParams.xlen.W))

    val difftest = Output(new DiffCSRState)
    val mmu = Output(new MmuCsrContext)

    // Number of instructions committed in this cycle, used by minstret.
    val commitCount = Input(UInt(log2Ceil(ssParams.commitWidth + 1).W))
  })

  private val xlen = ssParams.xlen
  private val sstatusWriteMask = "h00000000000c6122".U(xlen.W)
  private val sstatusReadMask = "h80000003000de122".U(xlen.W)
  private val mstatusWriteMask = "h00000000007e79aa".U(xlen.W)
  private val midelegWriteMask = "h222".U(xlen.W)
  private val medelegWriteMask = "hbbff".U(xlen.W)
  private val supervisorInterruptMask = "h222".U(xlen.W)
  private val mipWriteMask = "h77f".U(xlen.W)
  private val pmpaddrWriteMask = "h3fffffff".U(xlen.W)
  private val satpModeBare = 0.U(4.W)
  private val satpModeSv39 = 8.U(4.W)

  private def maskWrite(oldData: UInt, newData: UInt, mask: UInt): UInt =
    (newData & mask) | (oldData & ~mask)

  private def updateSdFromFs(value: UInt): UInt =
    Cat(value(14, 13) === "b11".U, value(xlen - 2, 0))

  private def overwriteBits(oldData: UInt, hi: Int, lo: Int, value: UInt): UInt = {
    val mask = (((BigInt(1) << (hi - lo + 1)) - 1) << lo).U(xlen.W)
    (oldData & ~mask) | ((value << lo) & mask)
  }

  private def overwriteBit(oldData: UInt, idx: Int, value: Bool): UInt =
    overwriteBits(oldData, idx, idx, value.asUInt)

  // ========== Machine / supervisor CSR storage ==========
  val reg_mvendorid = RegInit(0.U(xlen.W))
  val reg_marchid = RegInit(0.U(xlen.W))
  val reg_mimpid = RegInit(0.U(xlen.W))
  val reg_mhartid = io.hartId

  val reg_mstatus = RegInit("ha00001800".U(xlen.W))
  val reg_misa = RegInit("h8000000000141105".U(xlen.W))
  val reg_medeleg = RegInit(0.U(xlen.W))
  val reg_mideleg = RegInit(0.U(xlen.W))
  val reg_mie = RegInit(0.U(xlen.W))
  val reg_mtvec = RegInit(0.U(xlen.W))
  val reg_mcounteren = RegInit(0.U(xlen.W))
  val reg_mscratch = RegInit(0.U(xlen.W))
  val reg_mepc = RegInit(0.U(xlen.W))
  val reg_mcause = RegInit(0.U(xlen.W))
  val reg_mtval = RegInit(0.U(xlen.W))
  val reg_mip = RegInit(0.U(xlen.W))

  val reg_stvec = RegInit(0.U(xlen.W))
  val reg_scounteren = RegInit(0.U(xlen.W))
  val reg_sscratch = RegInit(0.U(xlen.W))
  val reg_sepc = RegInit(0.U(xlen.W))
  val reg_scause = RegInit(0.U(xlen.W))
  val reg_stval = RegInit(0.U(xlen.W))
  val reg_satp = RegInit(0.U(xlen.W))

  val reg_pmpcfg0 = RegInit(0.U(xlen.W))
  val reg_pmpcfg1 = RegInit(0.U(xlen.W))
  val reg_pmpcfg2 = RegInit(0.U(xlen.W))
  val reg_pmpcfg3 = RegInit(0.U(xlen.W))
  val reg_pmpaddr0 = RegInit(0.U(xlen.W))
  val reg_pmpaddr1 = RegInit(0.U(xlen.W))
  val reg_pmpaddr2 = RegInit(0.U(xlen.W))
  val reg_pmpaddr3 = RegInit(0.U(xlen.W))

  val perfCounters = RegInit(VecInit(Seq.fill(CSRAddr.perfCounterCount)(0.U(xlen.W))))
  val perfCountersAfterWrite = WireInit(perfCounters)
  val perfCountersNext = WireInit(perfCountersAfterWrite)
  perfCountersNext(CSRAddr.perfCounterIdx(CSRAddr.mcycle)) := perfCountersAfterWrite(CSRAddr.perfCounterIdx(CSRAddr.mcycle)) + 1.U
  perfCountersNext(CSRAddr.perfCounterIdx(CSRAddr.minstret)) := perfCountersAfterWrite(CSRAddr.perfCounterIdx(CSRAddr.minstret)) + io.commitCount
  perfCounters := perfCountersNext

  // ========== Privilege mode ==========
  val reg_privMode = RegInit(PrivMode.M)
  io.privMode := reg_privMode

  // ========== CSR read path ==========
  val sieMask = supervisorInterruptMask & reg_mideleg
  val sipMask = supervisorInterruptMask & reg_mideleg

  for (i <- 0 until io.read.length) {
    val addr = io.read(i).addr
    val readData = WireDefault(0.U(xlen.W))

    when (CSRAddr.isPerfCounter(addr) || CSRAddr.isUserPerfCounter(addr)) {
      readData := perfCounters(CSRAddr.perfCounterIdx(addr))
    } .otherwise {
      switch (addr) {
        is (CSRAddr.sstatus)    { readData := reg_mstatus & sstatusReadMask }
        is (CSRAddr.sie)        { readData := reg_mie & sieMask }
        is (CSRAddr.stvec)      { readData := reg_stvec }
        is (CSRAddr.scounteren) { readData := reg_scounteren }
        is (CSRAddr.sscratch)   { readData := reg_sscratch }
        is (CSRAddr.sepc)       { readData := reg_sepc }
        is (CSRAddr.scause)     { readData := reg_scause }
        is (CSRAddr.stval)      { readData := reg_stval }
        is (CSRAddr.sip)        { readData := reg_mip & sipMask }
        is (CSRAddr.satp)       { readData := reg_satp }

        is (CSRAddr.mvendorid)  { readData := reg_mvendorid }
        is (CSRAddr.marchid)    { readData := reg_marchid }
        is (CSRAddr.mimpid)     { readData := reg_mimpid }
        is (CSRAddr.mhartid)    { readData := reg_mhartid }

        is (CSRAddr.mstatus)    { readData := reg_mstatus }
        is (CSRAddr.misa)       { readData := reg_misa }
        is (CSRAddr.medeleg)    { readData := reg_medeleg }
        is (CSRAddr.mideleg)    { readData := reg_mideleg }
        is (CSRAddr.mie)        { readData := reg_mie }
        is (CSRAddr.mtvec)      { readData := reg_mtvec }
        is (CSRAddr.mcounteren) { readData := reg_mcounteren }
        is (CSRAddr.mscratch)   { readData := reg_mscratch }
        is (CSRAddr.mepc)       { readData := reg_mepc }
        is (CSRAddr.mcause)     { readData := reg_mcause }
        is (CSRAddr.mtval)      { readData := reg_mtval }
        is (CSRAddr.mip)        { readData := reg_mip }

        is (CSRAddr.pmpcfg0)    { readData := reg_pmpcfg0 }
        is (CSRAddr.pmpcfg1)    { readData := reg_pmpcfg1 }
        is (CSRAddr.pmpcfg2)    { readData := reg_pmpcfg2 }
        is (CSRAddr.pmpcfg3)    { readData := reg_pmpcfg3 }
        is (CSRAddr.pmpaddr0)   { readData := reg_pmpaddr0 }
        is (CSRAddr.pmpaddr1)   { readData := reg_pmpaddr1 }
        is (CSRAddr.pmpaddr2)   { readData := reg_pmpaddr2 }
        is (CSRAddr.pmpaddr3)   { readData := reg_pmpaddr3 }
      }
    }

    io.read(i).data := readData
  }

  // ========== CSR write path ==========
  val writeAddr = io.write.bits.addr
  val writeData = io.write.bits.data
  val writePerfCounter = CSRAddr.isPerfCounter(writeAddr)
  val writeHasAccess = reg_privMode >= writeAddr(9, 8)
  val writeSatpLegalMode = writeData(63, 60) === satpModeBare || writeData(63, 60) === satpModeSv39

  when (io.write.valid && writeHasAccess && !io.trap.valid && !io.trapReturn) {
    when (writePerfCounter) {
      perfCountersAfterWrite(CSRAddr.perfCounterIdx(writeAddr)) := writeData
    } .otherwise {
      switch (writeAddr) {
        is (CSRAddr.sstatus) {
          reg_mstatus := updateSdFromFs(maskWrite(reg_mstatus, writeData, sstatusWriteMask))
        }
        is (CSRAddr.sie) {
          reg_mie := maskWrite(reg_mie, writeData, sieMask)
        }
        is (CSRAddr.stvec) {
          reg_stvec := writeData
        }
        is (CSRAddr.scounteren) {
          reg_scounteren := writeData
        }
        is (CSRAddr.sscratch) {
          reg_sscratch := writeData
        }
        is (CSRAddr.sepc) {
          reg_sepc := writeData
        }
        is (CSRAddr.scause) {
          reg_scause := writeData
        }
        is (CSRAddr.stval) {
          reg_stval := writeData
        }
        is (CSRAddr.sip) {
          reg_mip := maskWrite(reg_mip, writeData, sipMask)
        }
        is (CSRAddr.satp) {
          when (writeSatpLegalMode) {
            reg_satp := writeData
          }
        }

        is (CSRAddr.mstatus) {
          reg_mstatus := updateSdFromFs(maskWrite(reg_mstatus, writeData, mstatusWriteMask))
        }
        is (CSRAddr.medeleg) {
          reg_medeleg := maskWrite(reg_medeleg, writeData, medelegWriteMask)
        }
        is (CSRAddr.mideleg) {
          reg_mideleg := maskWrite(reg_mideleg, writeData, midelegWriteMask)
        }
        is (CSRAddr.mie) {
          reg_mie := writeData
        }
        is (CSRAddr.mtvec) {
          reg_mtvec := writeData
        }
        is (CSRAddr.mcounteren) {
          reg_mcounteren := writeData
        }
        is (CSRAddr.mscratch) {
          reg_mscratch := writeData
        }
        is (CSRAddr.mepc) {
          reg_mepc := writeData
        }
        is (CSRAddr.mcause) {
          reg_mcause := writeData
        }
        is (CSRAddr.mtval) {
          reg_mtval := writeData
        }
        is (CSRAddr.mip) {
          reg_mip := maskWrite(reg_mip, writeData, mipWriteMask)
        }

        is (CSRAddr.pmpcfg0) {
          reg_pmpcfg0 := writeData
        }
        is (CSRAddr.pmpcfg1) {
          reg_pmpcfg1 := writeData
        }
        is (CSRAddr.pmpcfg2) {
          reg_pmpcfg2 := writeData
        }
        is (CSRAddr.pmpcfg3) {
          reg_pmpcfg3 := writeData
        }
        is (CSRAddr.pmpaddr0) {
          reg_pmpaddr0 := maskWrite(reg_pmpaddr0, writeData, pmpaddrWriteMask)
        }
        is (CSRAddr.pmpaddr1) {
          reg_pmpaddr1 := maskWrite(reg_pmpaddr1, writeData, pmpaddrWriteMask)
        }
        is (CSRAddr.pmpaddr2) {
          reg_pmpaddr2 := maskWrite(reg_pmpaddr2, writeData, pmpaddrWriteMask)
        }
        is (CSRAddr.pmpaddr3) {
          reg_pmpaddr3 := maskWrite(reg_pmpaddr3, writeData, pmpaddrWriteMask)
        }
      }
    }
  }

  // ========== Trap handling ==========
  val trapCause = io.trap.bits.cause
  val trapCauseIdx = trapCause(log2Ceil(xlen) - 1, 0)
  val trapDelegatedToS = reg_privMode < PrivMode.M && (
    (io.trap.bits.interrupt && reg_mideleg(trapCauseIdx)) ||
    (!io.trap.bits.interrupt && reg_medeleg(trapCauseIdx))
  )
  val trapValue = WireDefault(0.U(xlen.W))
  when (!io.trap.bits.interrupt) {
    trapValue := MuxLookup(trapCause, 0.U(xlen.W))(Seq(
      Causes.misaligned_fetch.U(xlen.W)    -> io.trap.bits.trapPC,
      Causes.fetch_access.U(xlen.W)        -> io.trap.bits.trapPC,
      Causes.illegal_instruction.U(xlen.W) -> io.trap.bits.trapInst,
      Causes.breakpoint.U(xlen.W)          -> io.trap.bits.trapPC,
      Causes.misaligned_load.U(xlen.W)     -> io.trap.bits.trapValue,
      Causes.load_access.U(xlen.W)         -> io.trap.bits.trapValue,
      Causes.misaligned_store.U(xlen.W)    -> io.trap.bits.trapValue,
      Causes.store_access.U(xlen.W)        -> io.trap.bits.trapValue,
      Causes.fetch_page_fault.U(xlen.W)    -> io.trap.bits.trapPC,
      Causes.load_page_fault.U(xlen.W)     -> io.trap.bits.trapValue,
      Causes.store_page_fault.U(xlen.W)    -> io.trap.bits.trapValue
    ))
  }

  io.trapTarget := Mux(trapDelegatedToS, reg_stvec, reg_mtvec)(ssParams.vaddrBitsExtended - 1, 0)
  io.trapReturnTarget := Mux(io.trapReturnMode === PrivMode.S, reg_sepc, reg_mepc)(ssParams.vaddrBitsExtended - 1, 0)

  when (io.trap.valid) {
    val cause = io.trap.bits.cause
    val interruptBit = io.trap.bits.interrupt.asUInt

    when (trapDelegatedToS) {
      reg_scause := Cat(interruptBit, cause(xlen - 2, 0))
      reg_sepc := io.trap.bits.trapPC
      reg_stval := trapValue

      reg_mstatus := overwriteBit(
        overwriteBit(
          overwriteBit(reg_mstatus, 8, reg_privMode(0)),
          5,
          reg_mstatus(1).asBool
        ),
        1,
        false.B
      )
      reg_privMode := PrivMode.S
    } .otherwise {
      reg_mcause := Cat(interruptBit, cause(xlen - 2, 0))
      reg_mepc := io.trap.bits.trapPC
      // reg_mtval := trapValue
      reg_mtval := 0.U // TODO :对齐一下nutshell的nemu

      reg_mstatus := overwriteBit(
        overwriteBit(
          overwriteBits(reg_mstatus, 12, 11, reg_privMode),
          7,
          reg_mstatus(3).asBool
        ),
        3,
        false.B
      )
      reg_privMode := PrivMode.M
    }
  } .elsewhen (io.trapReturn) {
    when (io.trapReturnMode === PrivMode.M) {
      reg_mstatus := overwriteBit(
        overwriteBit(
          overwriteBits(reg_mstatus, 12, 11, PrivMode.U),
          7,
          true.B
        ),
        3,
        reg_mstatus(7).asBool
      )
      reg_privMode := reg_mstatus(12, 11)
    } .elsewhen (io.trapReturnMode === PrivMode.S) {
      reg_mstatus := overwriteBit(
        overwriteBit(
          overwriteBit(reg_mstatus, 8, false.B),
          5,
          true.B
        ),
        1,
        reg_mstatus(5).asBool
      )
      reg_privMode := Mux(reg_mstatus(8).asBool, PrivMode.S, PrivMode.U)
    }
  }

  // ========== Difftest export ==========
  val diffCSRState = DifftestModule(new DiffCSRState, delay = 1, dontCare = false)

  private def connectDiffState(state: DiffCSRState): Unit = {
    state.coreid := io.hartId(7, 0)
    state.privilegeMode := reg_privMode
    state.mstatus := reg_mstatus
    state.sstatus := reg_mstatus & sstatusReadMask
    state.mepc := reg_mepc
    state.sepc := reg_sepc
    state.mtval := reg_mtval
    state.stval := reg_stval
    state.mtvec := reg_mtvec
    state.stvec := reg_stvec
    state.mcause := reg_mcause
    state.scause := reg_scause
    state.satp := reg_satp
    state.mip := reg_mip
    state.mie := reg_mie
    state.mscratch := reg_mscratch
    state.sscratch := reg_sscratch
    state.mideleg := reg_mideleg
    state.medeleg := reg_medeleg
  }

  connectDiffState(diffCSRState)
  connectDiffState(io.difftest)

  io.mmu.satp := reg_satp
  io.mmu.mstatus := reg_mstatus
  io.mmu.privMode := reg_privMode
  io.mmu.pmpcfg(0) := reg_pmpcfg0
  io.mmu.pmpcfg(1) := reg_pmpcfg1
  io.mmu.pmpcfg(2) := reg_pmpcfg2
  io.mmu.pmpcfg(3) := reg_pmpcfg3
  io.mmu.pmpaddr(0) := reg_pmpaddr0
  io.mmu.pmpaddr(1) := reg_pmpaddr1
  io.mmu.pmpaddr(2) := reg_pmpaddr2
  io.mmu.pmpaddr(3) := reg_pmpaddr3
}
