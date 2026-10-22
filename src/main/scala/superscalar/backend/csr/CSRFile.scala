package superscalar.backend.csr

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import freechips.rocketchip.rocket.Causes
import difftest._
import superscalar.mmu.{MmuCsrContext, PmpAddressMask}
import freechips.rocketchip.tile.TileInterrupts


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
  val senvcfg    = 0x10A.U(12.W)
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
  val menvcfg    = 0x30A.U(12.W)
  val mcountinhibit = 0x320.U(12.W)
  val mscratch   = 0x340.U(12.W)
  val mepc       = 0x341.U(12.W)
  val mcause     = 0x342.U(12.W)
  val mtval      = 0x343.U(12.W)
  val mip        = 0x344.U(12.W)

  // PMP
  private val pmpcfgSeq  = Seq.tabulate(4)(idx => (0x3A0 + idx).U(12.W))
  private val pmpaddrSeq = Seq.tabulate(16)(idx => (0x3B0 + idx).U(12.W))

  val pmpcfg0    = pmpcfgSeq(0)
  val pmpcfg1    = pmpcfgSeq(1)
  val pmpcfg2    = pmpcfgSeq(2)
  val pmpcfg3    = pmpcfgSeq(3)
  val pmpaddr0   = pmpaddrSeq(0)
  val pmpaddr1   = pmpaddrSeq(1)
  val pmpaddr2   = pmpaddrSeq(2)
  val pmpaddr3   = pmpaddrSeq(3)
  val pmpaddr4   = pmpaddrSeq(4)
  val pmpaddr5   = pmpaddrSeq(5)
  val pmpaddr6   = pmpaddrSeq(6)
  val pmpaddr7   = pmpaddrSeq(7)
  val pmpaddr8   = pmpaddrSeq(8)
  val pmpaddr9   = pmpaddrSeq(9)
  val pmpaddr10  = pmpaddrSeq(10)
  val pmpaddr11  = pmpaddrSeq(11)
  val pmpaddr12  = pmpaddrSeq(12)
  val pmpaddr13  = pmpaddrSeq(13)
  val pmpaddr14  = pmpaddrSeq(14)
  val pmpaddr15  = pmpaddrSeq(15)

  // Performance counters
  val mcycle           = 0xB00.U(12.W)
  val minstret         = 0xB02.U(12.W)
  val cycle            = 0xC00.U(12.W)
  val time             = 0xC01.U(12.W)
  val instret          = 0xC02.U(12.W)
  val mhpmcounterBase  = 0xB03.U(12.W)
  val mhpmcounterLast  = 0xB1F.U(12.W)
  val hpmcounterBase   = 0xC03.U(12.W)
  val hpmcounterLast   = 0xC1F.U(12.W)
  val mhpmeventBase    = 0x323.U(12.W)
  val mhpmeventLast    = 0x33F.U(12.W)
  val hpmCounterCount  = 29

  private val implemented = Seq(
    sstatus, sie, stvec, scounteren, senvcfg, sscratch, sepc, scause, stval, sip, satp,
    mvendorid, marchid, mimpid, mhartid,
    mstatus, misa, medeleg, mideleg, mie, mtvec, mcounteren, menvcfg, mcountinhibit, mscratch, mepc, mcause, mtval, mip,
    mcycle, minstret, cycle, time, instret,
    pmpcfg0, pmpcfg1, pmpcfg2, pmpcfg3
  ) ++ pmpaddrSeq

  def isMhpmcounter(addr: UInt): Bool =
    addr >= mhpmcounterBase && addr <= mhpmcounterLast

  def isHpmcounter(addr: UInt): Bool =
    addr >= hpmcounterBase && addr <= hpmcounterLast

  def isPerfCounter(addr: UInt): Bool =
    addr === mcycle || addr === minstret || isMhpmcounter(addr)

  def isUserPerfCounter(addr: UInt): Bool =
    addr === cycle || addr === instret || isHpmcounter(addr)

  def isMhpmevent(addr: UInt): Bool =
    addr >= mhpmeventBase && addr <= mhpmeventLast

  def mhpmcounterIdx(addr: UInt): UInt = addr(4, 0) - 3.U(5.W)

  def hpmcounterIdx(addr: UInt): UInt = addr(4, 0) - 3.U(5.W)

  def mhpmeventIdx(addr: UInt): UInt = addr(4, 0) - 3.U(5.W)

  def shouldSkipCounterRead(addr: UInt): Bool =
    addr === mcycle || addr === minstret || addr === cycle || addr === time || addr === instret

  def isPmpcfg(addr: UInt): Bool =
    addr >= pmpcfgSeq.head && addr <= pmpcfgSeq.last

  def pmpcfgIdx(addr: UInt): UInt = addr(1, 0)

  def isPmpaddr(addr: UInt): Bool =
    addr >= pmpaddrSeq.head && addr <= pmpaddrSeq.last

  def pmpaddrIdx(addr: UInt): UInt = addr(3, 0)

  def isImplemented(addr: UInt): Bool =
    implemented.map(_ === addr).reduce(_ || _) || isPmpcfg(addr) || isPmpaddr(addr) ||
      isPerfCounter(addr) || isUserPerfCounter(addr) || isMhpmevent(addr)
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
    val interrupts = Input(new TileInterrupts)
    val time = Input(Valid(UInt(ssParams.xlen.W)))

    val privMode = Output(UInt(2.W))
    val trapTarget = Output(UInt(ssParams.vaddrBitsExtended.W))
    val trapReturnTarget = Output(UInt(ssParams.vaddrBitsExtended.W))
    val interrupt = Output(Valid(new CoreInterruptCause))
    val wfiWake = Output(Bool())
    val hartId = Input(UInt(ssParams.xlen.W))

    val difftest = Output(new DiffCSRState)
    val mmu = Output(new MmuCsrContext)

    // Number of instructions committed in this cycle, used by minstret.
    val commitCount = Input(UInt(log2Ceil(ssParams.commitWidth + 1).W))
  })

  private val xlen = ssParams.xlen
  private val pmpActiveEntries = 8
  private val sstatusWriteMask = "h00000000000c6122".U(xlen.W)
  private val sstatusReadMask = "h80000003000de122".U(xlen.W)
  private val mstatusWriteMask = "h00000000007e79aa".U(xlen.W)
  private val midelegWriteMask = "h222".U(xlen.W)
  private val medelegWriteMask = "hcb3ff".U(xlen.W)
  private val supervisorInterruptMask = "h222".U(xlen.W)
  private val mipWriteMask = "h77f".U(xlen.W)
  private val pmpaddrWriteMask = "h3fffffff".U(xlen.W)
  private val counterenWriteMask = "h00000000ffffffff".U(xlen.W)
  private val mcountinhibitWriteMask = "hfffffffd".U(xlen.W)
  private val mhpmeventWriteMask = "hfc7fffffffffffff".U(xlen.W)
  private val senvcfgWriteMask = "h00000003000000fd".U(xlen.W)
  private val menvcfgWriteMask = "hf8000003000000fd".U(xlen.W)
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

  private def hpmeventOpIsLegal(value: UInt): Bool =
    value === 0.U || value === 1.U || value === 2.U || value === 4.U

  // PMP configuration bytes are WARL.  Bits 6:5 are reserved and W=1/R=0
  // is not a legal permission combination.
  private def normalizePmpCfgByte(value: UInt): UInt = {
    Cat(value(7), 0.U(2.W), value(4, 3), value(2), value(1) && value(0), value(0))
  }

  private def pmpCfgByte(value: UInt, idx: Int): UInt =
    value(idx * 8 + 7, idx * 8)

  private def overwritePmpCfgByte(value: UInt, idx: Int, byte: UInt): UInt =
    overwriteBits(value, idx * 8 + 7, idx * 8, byte)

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
  val reg_menvcfg = RegInit(0.U(xlen.W))
  val reg_mcountinhibit = RegInit(0.U(xlen.W))
  val reg_mscratch = RegInit(0.U(xlen.W))
  val reg_mepc = RegInit(0.U(xlen.W))
  val reg_mcause = RegInit(0.U(xlen.W))
  val reg_mtval = RegInit(0.U(xlen.W))
  val reg_mip = RegInit(0.U(xlen.W))

  val reg_stvec = RegInit(0.U(xlen.W))
  val reg_scounteren = RegInit(0.U(xlen.W))
  val reg_senvcfg = RegInit(0.U(xlen.W))
  val reg_sscratch = RegInit(0.U(xlen.W))
  val reg_sepc = RegInit(0.U(xlen.W))
  val reg_scause = RegInit(0.U(xlen.W))
  val reg_stval = RegInit(0.U(xlen.W))
  val reg_satp = RegInit(0.U(xlen.W))

  val reg_pmpcfg = RegInit(VecInit(Seq.fill(4)(0.U(xlen.W))))
  val reg_pmpaddr = RegInit(VecInit(Seq.fill(16)(0.U(xlen.W))))
  val reg_pmpmask = RegInit(VecInit(Seq.fill(pmpActiveEntries)(0.U(PAddrBits.W))))
  val reg_mcycle = RegInit(0.U(xlen.W))
  val reg_time = RegInit(0.U(xlen.W))
  val reg_minstret = RegInit(0.U(xlen.W))
  val reg_mhpmevent = RegInit(VecInit(Seq.fill(CSRAddr.hpmCounterCount)(0.U(xlen.W))))

  val mcycleAfterWrite = WireInit(reg_mcycle)
  val minstretAfterWrite = WireInit(reg_minstret)
  val mcountinhibitAfterWrite = WireInit(reg_mcountinhibit)
  val mhpmeventAfterWrite = WireInit(reg_mhpmevent)

  // ========== Privilege mode ==========
  val reg_privMode = RegInit(PrivMode.M)
  io.privMode := reg_privMode

  // ========== CSR read path ==========
  val sieMask = supervisorInterruptMask & reg_mideleg
  val sipMask = supervisorInterruptMask & reg_mideleg

  val mipWithMachineLines = (reg_mip & ~"h888".U(xlen.W)) |
    Mux(io.interrupts.msip, "h8".U(xlen.W), 0.U(xlen.W)) |
    Mux(io.interrupts.mtip, "h80".U(xlen.W), 0.U(xlen.W)) |
    Mux(io.interrupts.meip, "h800".U(xlen.W), 0.U(xlen.W))
  val mipValue = overwriteBit(mipWithMachineLines, 9, reg_mip(9) || io.interrupts.seip.getOrElse(false.B))
  val timeValue = Mux(io.time.valid, io.time.bits, reg_time)

  for (i <- 0 until io.read.length) {
    val addr = io.read(i).addr
    val readData = WireDefault(0.U(xlen.W))

    when (addr === CSRAddr.mcycle || addr === CSRAddr.cycle) {
      readData := reg_mcycle
    } .elsewhen (addr === CSRAddr.time) {
      readData := timeValue
    } .elsewhen (addr === CSRAddr.minstret || addr === CSRAddr.instret) {
      readData := reg_minstret
    } .elsewhen (CSRAddr.isMhpmcounter(addr) || CSRAddr.isHpmcounter(addr)) {
      readData := 0.U
    } .elsewhen (CSRAddr.isMhpmevent(addr)) {
      readData := reg_mhpmevent(CSRAddr.mhpmeventIdx(addr))
    } .elsewhen (CSRAddr.isPmpcfg(addr)) {
      readData := reg_pmpcfg(CSRAddr.pmpcfgIdx(addr))
    } .elsewhen (CSRAddr.isPmpaddr(addr)) {
      val idx = CSRAddr.pmpaddrIdx(addr)
      readData := Mux(idx < pmpActiveEntries.U, reg_pmpaddr(idx), 0.U)
    } .otherwise {
      switch (addr) {
        is (CSRAddr.sstatus)    { readData := reg_mstatus & sstatusReadMask }
        is (CSRAddr.sie)        { readData := reg_mie & sieMask }
        is (CSRAddr.stvec)      { readData := reg_stvec }
        is (CSRAddr.scounteren) { readData := reg_scounteren }
        is (CSRAddr.senvcfg)    { readData := reg_senvcfg }
        is (CSRAddr.sscratch)   { readData := reg_sscratch }
        is (CSRAddr.sepc)       { readData := reg_sepc }
        is (CSRAddr.scause)     { readData := reg_scause }
        is (CSRAddr.stval)      { readData := reg_stval }
        is (CSRAddr.sip)        { readData := mipValue & sipMask }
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
        is (CSRAddr.menvcfg)    { readData := reg_menvcfg }
        is (CSRAddr.mcountinhibit) { readData := reg_mcountinhibit }
        is (CSRAddr.mscratch)   { readData := reg_mscratch }
        is (CSRAddr.mepc)       { readData := reg_mepc }
        is (CSRAddr.mcause)     { readData := reg_mcause }
        is (CSRAddr.mtval)      { readData := reg_mtval }
        is (CSRAddr.mip)        { readData := mipValue }

      }
    }

    io.read(i).data := readData
  }

  // ========== CSR write path ==========
  val writeAddr = io.write.bits.addr
  val writeData = io.write.bits.data
  val writeHasAccess = reg_privMode >= writeAddr(9, 8)
  val writeSatpLegalMode = writeData(63, 60) === satpModeBare || writeData(63, 60) === satpModeSv39

  when (io.write.valid && writeHasAccess && !io.trap.valid && !io.trapReturn) {
    when (writeAddr === CSRAddr.mcycle) {
      mcycleAfterWrite := writeData
    } .elsewhen (writeAddr === CSRAddr.minstret) {
      minstretAfterWrite := writeData
    } .elsewhen (writeAddr === CSRAddr.mcountinhibit) {
      mcountinhibitAfterWrite := maskWrite(reg_mcountinhibit, writeData, mcountinhibitWriteMask)
    } .elsewhen (CSRAddr.isMhpmcounter(writeAddr)) {
      // NEMU exposes mhpmcounter3..31 as writable-no-op and read-only zero.
    } .elsewhen (CSRAddr.isMhpmevent(writeAddr)) {
      val idx = CSRAddr.mhpmeventIdx(writeAddr)
      val oldValue = reg_mhpmevent(idx)
      val maskedWrite = writeData & mhpmeventWriteMask
      val keepOp0 = !hpmeventOpIsLegal(maskedWrite(44, 40))
      val keepOp1 = !hpmeventOpIsLegal(maskedWrite(49, 45))
      val keepOp2 = !hpmeventOpIsLegal(maskedWrite(54, 50))
      val nextAfterOp0 = Mux(keepOp0, overwriteBits(maskedWrite, 44, 40, oldValue(44, 40)), maskedWrite)
      val nextAfterOp1 = Mux(keepOp1, overwriteBits(nextAfterOp0, 49, 45, oldValue(49, 45)), nextAfterOp0)
      val nextAfterOp2 = Mux(keepOp2, overwriteBits(nextAfterOp1, 54, 50, oldValue(54, 50)), nextAfterOp1)
      mhpmeventAfterWrite(idx) := nextAfterOp2
    } .elsewhen (CSRAddr.isPmpcfg(writeAddr)) {
      val cfgIdx = CSRAddr.pmpcfgIdx(writeAddr)
      when (cfgIdx === 0.U) {
        // RV64 pmpcfg0 packs the active entry configuration bytes into the
        // low 64 bits.  A locked entry keeps its old byte on later writes.
        val nextCfg = (0 until pmpActiveEntries).foldLeft(reg_pmpcfg(0)) {
          case (cfg, idx) =>
            val oldByte = pmpCfgByte(reg_pmpcfg(0), idx)
            val newByte = normalizePmpCfgByte(pmpCfgByte(writeData, idx))
            Mux(oldByte(7), cfg, overwritePmpCfgByte(cfg, idx, newByte))
        }
        reg_pmpcfg(0) := nextCfg
        for (idx <- 0 until pmpActiveEntries) {
          reg_pmpmask(idx) := PmpAddressMask(
            pmpCfgByte(nextCfg, idx),
            reg_pmpaddr(idx),
            PAddrBits
          )
        }
      } .otherwise {
        // Keep the unimplemented higher PMP banks readable without allowing
        // them to affect the eight entries exposed to the MMU.
        reg_pmpcfg(cfgIdx) := writeData
      }
    } .elsewhen (CSRAddr.isPmpaddr(writeAddr)) {
      val idx = CSRAddr.pmpaddrIdx(writeAddr)
      val currentCfg = MuxLookup(idx, 0.U(8.W))((0 until pmpActiveEntries).map { i =>
        i.U -> pmpCfgByte(reg_pmpcfg(0), i)
      })
      val currentLocked = MuxLookup(idx, true.B)((0 until pmpActiveEntries).map { i =>
        i.U -> pmpCfgByte(reg_pmpcfg(0), i)(7)
      })
      val nextTorLocked = MuxLookup(idx, false.B)((0 until pmpActiveEntries - 1).map { i =>
        i.U -> (pmpCfgByte(reg_pmpcfg(0), i + 1)(7) &&
          pmpCfgByte(reg_pmpcfg(0), i + 1)(4, 3) === 1.U)
      })
      when (idx < pmpActiveEntries.U && !currentLocked && !nextTorLocked) {
        val nextAddr = maskWrite(
          reg_pmpaddr(idx),
          writeData,
          pmpaddrWriteMask
        )
        reg_pmpaddr(idx) := nextAddr
        reg_pmpmask(idx(2, 0)) := PmpAddressMask(
          currentCfg,
          nextAddr,
          PAddrBits
        )
      }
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
          reg_scounteren := maskWrite(reg_scounteren, writeData, counterenWriteMask)
        }
        is (CSRAddr.senvcfg) {
          reg_senvcfg := maskWrite(reg_senvcfg, writeData, senvcfgWriteMask)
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
          reg_mcounteren := maskWrite(reg_mcounteren, writeData, counterenWriteMask)
        }
        is (CSRAddr.menvcfg) {
          reg_menvcfg := maskWrite(reg_menvcfg, writeData, menvcfgWriteMask)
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

      }
    }
  }

  reg_mcountinhibit := mcountinhibitAfterWrite
  reg_mhpmevent := mhpmeventAfterWrite
  reg_mcycle := mcycleAfterWrite + Mux(mcountinhibitAfterWrite(0), 0.U, 1.U)
  when (!io.time.valid) {
    reg_time := reg_time + 1.U
  }
  reg_minstret := minstretAfterWrite + Mux(mcountinhibitAfterWrite(2), 0.U, io.commitCount)

  val machinePending = mipValue & reg_mie & ~reg_mideleg
  val supervisorPending = mipValue & reg_mie & reg_mideleg
  val machineEligible = (machinePending =/= 0.U) &&
    ((reg_privMode =/= PrivMode.M) || reg_mstatus(3))
  val supervisorEligible = (supervisorPending =/= 0.U) &&
    ((reg_privMode === PrivMode.U) || (reg_privMode === PrivMode.S && reg_mstatus(1)))
  val interruptCause = WireDefault(0.U(xlen.W))

  when (machineEligible) {
    when (machinePending(11)) {
      interruptCause := 11.U
    } .elsewhen (machinePending(3)) {
      interruptCause := 3.U
    } .elsewhen (machinePending(7)) {
      interruptCause := 7.U
    }
  } .elsewhen (supervisorEligible) {
    when (supervisorPending(9)) {
      interruptCause := 9.U
    } .elsewhen (supervisorPending(1)) {
      interruptCause := 1.U
    } .elsewhen (supervisorPending(5)) {
      interruptCause := 5.U
    }
  }

  io.interrupt.valid := machineEligible || supervisorEligible
  io.interrupt.bits.cause := interruptCause
  io.wfiWake := (mipValue & reg_mie).orR || io.interrupts.debug

  // ========== Trap handling ==========
  val trapCause = io.trap.bits.cause
  val trapCauseIdx = trapCause(log2Ceil(xlen) - 1, 0)
  val trapPC64 = Cat(
    Fill(xlen - ssParams.vaddrBitsExtended, io.trap.bits.trapPC(ssParams.vaddrBitsExtended - 1)),
    io.trap.bits.trapPC
  )
  val trapDelegatedToS = reg_privMode < PrivMode.M && (
    (io.trap.bits.interrupt && reg_mideleg(trapCauseIdx)) ||
    (!io.trap.bits.interrupt && reg_medeleg(trapCauseIdx))
  )
  val trapValue = WireDefault(0.U(xlen.W))
  when (!io.trap.bits.interrupt) {
    trapValue := MuxLookup(trapCause, 0.U(xlen.W))(Seq(
      Causes.misaligned_fetch.U(xlen.W)    -> trapPC64,
      Causes.fetch_access.U(xlen.W)        -> io.trap.bits.trapValue,
      // Align with the current NutShell-style NEMU config where CONFIG_TVAL_EX_II is disabled.
      Causes.illegal_instruction.U(xlen.W) -> 0.U,
      Causes.breakpoint.U(xlen.W)          -> trapPC64,
      Causes.misaligned_load.U(xlen.W)     -> io.trap.bits.trapValue,
      Causes.load_access.U(xlen.W)         -> io.trap.bits.trapValue,
      Causes.misaligned_store.U(xlen.W)    -> io.trap.bits.trapValue,
      Causes.store_access.U(xlen.W)        -> io.trap.bits.trapValue,
      Causes.fetch_page_fault.U(xlen.W)    -> io.trap.bits.trapValue,
      Causes.load_page_fault.U(xlen.W)     -> io.trap.bits.trapValue,
      Causes.store_page_fault.U(xlen.W)    -> io.trap.bits.trapValue
    ))
  }

  val trapVectorBase = Mux(trapDelegatedToS, reg_stvec, reg_mtvec)
  val trapVectorOffset = Mux(
    io.trap.bits.interrupt && trapVectorBase(1, 0) === 1.U,
    trapCause << 2,
    0.U
  )
  io.trapTarget := ((trapVectorBase & ~3.U(xlen.W)) + trapVectorOffset)(ssParams.vaddrBitsExtended - 1, 0)
  io.trapReturnTarget := Mux(io.trapReturnMode === PrivMode.S, reg_sepc, reg_mepc)(ssParams.vaddrBitsExtended - 1, 0)

  when (io.trap.valid) {
    val cause = io.trap.bits.cause
    val interruptBit = io.trap.bits.interrupt.asUInt

    when (trapDelegatedToS) {
      reg_scause := Cat(interruptBit, cause(xlen - 2, 0))
      reg_sepc := trapPC64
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
      reg_mepc := trapPC64
      reg_mtval := trapValue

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
  io.mmu.pmpcfg := reg_pmpcfg
  for (idx <- io.mmu.pmpaddr.indices) {
    io.mmu.pmpaddr(idx) := reg_pmpaddr(idx)
    io.mmu.pmpmask(idx) := reg_pmpmask(idx)
  }
}
