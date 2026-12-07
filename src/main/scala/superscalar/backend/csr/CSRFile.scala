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
  private val pmpcfg_seq  = Seq.tabulate(4)(idx => (0x3A0 + idx).U(12.W))
  private val pmpaddr_seq = Seq.tabulate(16)(idx => (0x3B0 + idx).U(12.W))

  val pmpcfg0    = pmpcfg_seq(0)
  val pmpcfg1    = pmpcfg_seq(1)
  val pmpcfg2    = pmpcfg_seq(2)
  val pmpcfg3    = pmpcfg_seq(3)
  val pmpaddr0   = pmpaddr_seq(0)
  val pmpaddr1   = pmpaddr_seq(1)
  val pmpaddr2   = pmpaddr_seq(2)
  val pmpaddr3   = pmpaddr_seq(3)
  val pmpaddr4   = pmpaddr_seq(4)
  val pmpaddr5   = pmpaddr_seq(5)
  val pmpaddr6   = pmpaddr_seq(6)
  val pmpaddr7   = pmpaddr_seq(7)
  val pmpaddr8   = pmpaddr_seq(8)
  val pmpaddr9   = pmpaddr_seq(9)
  val pmpaddr10  = pmpaddr_seq(10)
  val pmpaddr11  = pmpaddr_seq(11)
  val pmpaddr12  = pmpaddr_seq(12)
  val pmpaddr13  = pmpaddr_seq(13)
  val pmpaddr14  = pmpaddr_seq(14)
  val pmpaddr15  = pmpaddr_seq(15)

  // Performance counters
  val mcycle           = 0xB00.U(12.W)
  val minstret         = 0xB02.U(12.W)
  val cycle            = 0xC00.U(12.W)
  val time             = 0xC01.U(12.W)
  val instret          = 0xC02.U(12.W)
  val mhpmcounter_base  = 0xB03.U(12.W)
  val mhpmcounter_last  = 0xB1F.U(12.W)
  val hpmcounter_base   = 0xC03.U(12.W)
  val hpmcounter_last   = 0xC1F.U(12.W)
  val mhpmevent_base    = 0x323.U(12.W)
  val mhpmevent_last    = 0x33F.U(12.W)
  val hpmCounterCount  = 29

  private val implemented = Seq(
    sstatus, sie, stvec, scounteren, senvcfg, sscratch, sepc, scause, stval, sip, satp,
    mvendorid, marchid, mimpid, mhartid,
    mstatus, misa, medeleg, mideleg, mie, mtvec, mcounteren, menvcfg, mcountinhibit, mscratch, mepc, mcause, mtval, mip,
    mcycle, minstret, cycle, time, instret,
    pmpcfg0, pmpcfg1, pmpcfg2, pmpcfg3
  ) ++ pmpaddr_seq

  def isMhpmcounter(addr: UInt): Bool =
    addr >= mhpmcounter_base && addr <= mhpmcounter_last

  def isHpmcounter(addr: UInt): Bool =
    addr >= hpmcounter_base && addr <= hpmcounter_last

  def isPerfCounter(addr: UInt): Bool =
    addr === mcycle || addr === minstret || isMhpmcounter(addr)

  def isUserPerfCounter(addr: UInt): Bool =
    addr === cycle || addr === instret || isHpmcounter(addr)

  def isMhpmevent(addr: UInt): Bool =
    addr >= mhpmevent_base && addr <= mhpmevent_last

  def mhpmcounterIdx(addr: UInt): UInt = addr(4, 0) - 3.U(5.W)

  def hpmcounterIdx(addr: UInt): UInt = addr(4, 0) - 3.U(5.W)

  def mhpmeventIdx(addr: UInt): UInt = addr(4, 0) - 3.U(5.W)

  def shouldSkipCounterRead(addr: UInt): Bool =
    addr === mcycle || addr === minstret || addr === cycle || addr === time || addr === instret

  def isPmpcfg(addr: UInt): Bool =
    addr >= pmpcfg_seq.head && addr <= pmpcfg_seq.last

  def pmpcfgIdx(addr: UInt): UInt = addr(1, 0)

  def isPmpaddr(addr: UInt): Bool =
    addr >= pmpaddr_seq.head && addr <= pmpaddr_seq.last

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
  val trap_pc = UInt(ssParams.vaddrBitsExtended.W)
  val trap_inst = UInt(32.W)
  val trap_value = UInt(ssParams.xlen.W)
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
    val trap_return = Input(Bool())
    val trap_return_mode = Input(UInt(2.W))
    val interrupts = Input(new TileInterrupts)
    val time = Input(Valid(UInt(ssParams.xlen.W)))

    val priv_mode = Output(UInt(2.W))
    val trap_target = Output(UInt(ssParams.vaddrBitsExtended.W))
    val trap_return_target = Output(UInt(ssParams.vaddrBitsExtended.W))
    val interrupt = Output(Valid(new CoreInterruptCause))
    val wfi_wake = Output(Bool())
    val hart_id = Input(UInt(ssParams.xlen.W))

    val difftest = Output(new DiffCSRState)
    val mmu = Output(new MmuCsrContext)

    // Number of instructions committed in this cycle, used by minstret.
    val commit_count = Input(UInt(log2Ceil(ssParams.commitWidth + 1).W))
  })

  private val xlen = ssParams.xlen
  private val pmpActiveEntries = 8
  private val sstatus_write_mask = "h00000000000c6122".U(xlen.W)
  private val sstatus_read_mask = "h80000003000de122".U(xlen.W)
  private val mstatus_write_mask = "h00000000007e79aa".U(xlen.W)
  private val mideleg_write_mask = "h222".U(xlen.W)
  private val medeleg_write_mask = "hcb3ff".U(xlen.W)
  private val supervisor_interrupt_mask = "h222".U(xlen.W)
  private val mip_write_mask = "h77f".U(xlen.W)
  private val pmpaddr_write_mask = "h3fffffff".U(xlen.W)
  private val counteren_write_mask = "h00000000ffffffff".U(xlen.W)
  private val mcountinhibit_write_mask = "hfffffffd".U(xlen.W)
  private val mhpmevent_write_mask = "hfc7fffffffffffff".U(xlen.W)
  private val senvcfg_write_mask = "h00000003000000fd".U(xlen.W)
  private val menvcfg_write_mask = "hf8000003000000fd".U(xlen.W)
  private val satp_mode_bare = 0.U(4.W)
  private val satp_mode_sv39 = 8.U(4.W)

  private def maskWrite(old_data: UInt, new_data: UInt, mask: UInt): UInt =
    (new_data & mask) | (old_data & ~mask)

  private def updateSdFromFs(value: UInt): UInt =
    Cat(value(14, 13) === "b11".U, value(xlen - 2, 0))

  private def overwriteBits(old_data: UInt, hi: Int, lo: Int, value: UInt): UInt = {
    val mask = (((BigInt(1) << (hi - lo + 1)) - 1) << lo).U(xlen.W)
    (old_data & ~mask) | ((value << lo) & mask)
  }

  private def overwriteBit(old_data: UInt, idx: Int, value: Bool): UInt =
    overwriteBits(old_data, idx, idx, value.asUInt)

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
  val reg_mhartid = io.hart_id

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
  val reg_pmpmask = RegInit(VecInit(Seq.fill(pmpActiveEntries)(0.U(pAddrBits.W))))
  val reg_mcycle = RegInit(0.U(xlen.W))
  val reg_time = RegInit(0.U(xlen.W))
  val reg_minstret = RegInit(0.U(xlen.W))
  val reg_mhpmevent = RegInit(VecInit(Seq.fill(CSRAddr.hpmCounterCount)(0.U(xlen.W))))

  val mcycle_after_write = WireInit(reg_mcycle)
  val minstret_after_write = WireInit(reg_minstret)
  val mcountinhibit_after_write = WireInit(reg_mcountinhibit)
  val mhpmevent_after_write = WireInit(reg_mhpmevent)

  // ========== Privilege mode ==========
  val reg_priv_mode = RegInit(PrivMode.M)
  io.priv_mode := reg_priv_mode

  // ========== CSR read path ==========
  val sie_mask = supervisor_interrupt_mask & reg_mideleg
  val sip_mask = supervisor_interrupt_mask & reg_mideleg

  val mip_with_machine_lines = (reg_mip & ~"h888".U(xlen.W)) |
    Mux(io.interrupts.msip, "h8".U(xlen.W), 0.U(xlen.W)) |
    Mux(io.interrupts.mtip, "h80".U(xlen.W), 0.U(xlen.W)) |
    Mux(io.interrupts.meip, "h800".U(xlen.W), 0.U(xlen.W))
  val mip_value = overwriteBit(mip_with_machine_lines, 9, reg_mip(9) || io.interrupts.seip.getOrElse(false.B))
  val time_value = Mux(io.time.valid, io.time.bits, reg_time)

  for (i <- 0 until io.read.length) {
    val addr = io.read(i).addr
    val read_data = WireDefault(0.U(xlen.W))

    when (addr === CSRAddr.mcycle || addr === CSRAddr.cycle) {
      read_data := reg_mcycle
    } .elsewhen (addr === CSRAddr.time) {
      read_data := time_value
    } .elsewhen (addr === CSRAddr.minstret || addr === CSRAddr.instret) {
      read_data := reg_minstret
    } .elsewhen (CSRAddr.isMhpmcounter(addr) || CSRAddr.isHpmcounter(addr)) {
      read_data := 0.U
    } .elsewhen (CSRAddr.isMhpmevent(addr)) {
      read_data := reg_mhpmevent(CSRAddr.mhpmeventIdx(addr))
    } .elsewhen (CSRAddr.isPmpcfg(addr)) {
      read_data := reg_pmpcfg(CSRAddr.pmpcfgIdx(addr))
    } .elsewhen (CSRAddr.isPmpaddr(addr)) {
      val idx = CSRAddr.pmpaddrIdx(addr)
      read_data := Mux(idx < pmpActiveEntries.U, reg_pmpaddr(idx), 0.U)
    } .otherwise {
      switch (addr) {
        is (CSRAddr.sstatus)    { read_data := reg_mstatus & sstatus_read_mask }
        is (CSRAddr.sie)        { read_data := reg_mie & sie_mask }
        is (CSRAddr.stvec)      { read_data := reg_stvec }
        is (CSRAddr.scounteren) { read_data := reg_scounteren }
        is (CSRAddr.senvcfg)    { read_data := reg_senvcfg }
        is (CSRAddr.sscratch)   { read_data := reg_sscratch }
        is (CSRAddr.sepc)       { read_data := reg_sepc }
        is (CSRAddr.scause)     { read_data := reg_scause }
        is (CSRAddr.stval)      { read_data := reg_stval }
        is (CSRAddr.sip)        { read_data := mip_value & sip_mask }
        is (CSRAddr.satp)       { read_data := reg_satp }

        is (CSRAddr.mvendorid)  { read_data := reg_mvendorid }
        is (CSRAddr.marchid)    { read_data := reg_marchid }
        is (CSRAddr.mimpid)     { read_data := reg_mimpid }
        is (CSRAddr.mhartid)    { read_data := reg_mhartid }

        is (CSRAddr.mstatus)    { read_data := reg_mstatus }
        is (CSRAddr.misa)       { read_data := reg_misa }
        is (CSRAddr.medeleg)    { read_data := reg_medeleg }
        is (CSRAddr.mideleg)    { read_data := reg_mideleg }
        is (CSRAddr.mie)        { read_data := reg_mie }
        is (CSRAddr.mtvec)      { read_data := reg_mtvec }
        is (CSRAddr.mcounteren) { read_data := reg_mcounteren }
        is (CSRAddr.menvcfg)    { read_data := reg_menvcfg }
        is (CSRAddr.mcountinhibit) { read_data := reg_mcountinhibit }
        is (CSRAddr.mscratch)   { read_data := reg_mscratch }
        is (CSRAddr.mepc)       { read_data := reg_mepc }
        is (CSRAddr.mcause)     { read_data := reg_mcause }
        is (CSRAddr.mtval)      { read_data := reg_mtval }
        is (CSRAddr.mip)        { read_data := mip_value }

      }
    }

    io.read(i).data := read_data
  }

  // ========== CSR write path ==========
  val write_addr = io.write.bits.addr
  val write_data = io.write.bits.data
  val write_has_access = reg_priv_mode >= write_addr(9, 8)
  val write_satp_legal_mode = write_data(63, 60) === satp_mode_bare || write_data(63, 60) === satp_mode_sv39

  when (io.write.valid && write_has_access && !io.trap.valid && !io.trap_return) {
    when (write_addr === CSRAddr.mcycle) {
      mcycle_after_write := write_data
    } .elsewhen (write_addr === CSRAddr.minstret) {
      minstret_after_write := write_data
    } .elsewhen (write_addr === CSRAddr.mcountinhibit) {
      mcountinhibit_after_write := maskWrite(reg_mcountinhibit, write_data, mcountinhibit_write_mask)
    } .elsewhen (CSRAddr.isMhpmcounter(write_addr)) {
      // NEMU exposes mhpmcounter3..31 as writable-no-op and read-only zero.
    } .elsewhen (CSRAddr.isMhpmevent(write_addr)) {
      val idx = CSRAddr.mhpmeventIdx(write_addr)
      val old_value = reg_mhpmevent(idx)
      val masked_write = write_data & mhpmevent_write_mask
      val keep_op0 = !hpmeventOpIsLegal(masked_write(44, 40))
      val keep_op1 = !hpmeventOpIsLegal(masked_write(49, 45))
      val keep_op2 = !hpmeventOpIsLegal(masked_write(54, 50))
      val next_after_op0 = Mux(keep_op0, overwriteBits(masked_write, 44, 40, old_value(44, 40)), masked_write)
      val next_after_op1 = Mux(keep_op1, overwriteBits(next_after_op0, 49, 45, old_value(49, 45)), next_after_op0)
      val next_after_op2 = Mux(keep_op2, overwriteBits(next_after_op1, 54, 50, old_value(54, 50)), next_after_op1)
      mhpmevent_after_write(idx) := next_after_op2
    } .elsewhen (CSRAddr.isPmpcfg(write_addr)) {
      val cfg_idx = CSRAddr.pmpcfgIdx(write_addr)
      when (cfg_idx === 0.U) {
        // RV64 pmpcfg0 packs the active entry configuration bytes into the
        // low 64 bits.  A locked entry keeps its old byte on later writes.
        val next_cfg = (0 until pmpActiveEntries).foldLeft(reg_pmpcfg(0)) {
          case (cfg, idx) =>
            val old_byte = pmpCfgByte(reg_pmpcfg(0), idx)
            val new_byte = normalizePmpCfgByte(pmpCfgByte(write_data, idx))
            Mux(old_byte(7), cfg, overwritePmpCfgByte(cfg, idx, new_byte))
        }
        reg_pmpcfg(0) := next_cfg
        for (idx <- 0 until pmpActiveEntries) {
          reg_pmpmask(idx) := PmpAddressMask(
            pmpCfgByte(next_cfg, idx),
            reg_pmpaddr(idx),
            pAddrBits
          )
        }
      } .otherwise {
        // Keep the unimplemented higher PMP banks readable without allowing
        // them to affect the eight entries exposed to the MMU.
        reg_pmpcfg(cfg_idx) := write_data
      }
    } .elsewhen (CSRAddr.isPmpaddr(write_addr)) {
      val idx = CSRAddr.pmpaddrIdx(write_addr)
      val current_cfg = MuxLookup(idx, 0.U(8.W))((0 until pmpActiveEntries).map { i =>
        i.U -> pmpCfgByte(reg_pmpcfg(0), i)
      })
      val current_locked = MuxLookup(idx, true.B)((0 until pmpActiveEntries).map { i =>
        i.U -> pmpCfgByte(reg_pmpcfg(0), i)(7)
      })
      val next_tor_locked = MuxLookup(idx, false.B)((0 until pmpActiveEntries - 1).map { i =>
        i.U -> (pmpCfgByte(reg_pmpcfg(0), i + 1)(7) &&
          pmpCfgByte(reg_pmpcfg(0), i + 1)(4, 3) === 1.U)
      })
      when (idx < pmpActiveEntries.U && !current_locked && !next_tor_locked) {
        val next_addr = maskWrite(
          reg_pmpaddr(idx),
          write_data,
          pmpaddr_write_mask
        )
        reg_pmpaddr(idx) := next_addr
        reg_pmpmask(idx(2, 0)) := PmpAddressMask(
          current_cfg,
          next_addr,
          pAddrBits
        )
      }
    } .otherwise {
      switch (write_addr) {
        is (CSRAddr.sstatus) {
          reg_mstatus := updateSdFromFs(maskWrite(reg_mstatus, write_data, sstatus_write_mask))
        }
        is (CSRAddr.sie) {
          reg_mie := maskWrite(reg_mie, write_data, sie_mask)
        }
        is (CSRAddr.stvec) {
          reg_stvec := write_data
        }
        is (CSRAddr.scounteren) {
          reg_scounteren := maskWrite(reg_scounteren, write_data, counteren_write_mask)
        }
        is (CSRAddr.senvcfg) {
          reg_senvcfg := maskWrite(reg_senvcfg, write_data, senvcfg_write_mask)
        }
        is (CSRAddr.sscratch) {
          reg_sscratch := write_data
        }
        is (CSRAddr.sepc) {
          reg_sepc := write_data
        }
        is (CSRAddr.scause) {
          reg_scause := write_data
        }
        is (CSRAddr.stval) {
          reg_stval := write_data
        }
        is (CSRAddr.sip) {
          reg_mip := maskWrite(reg_mip, write_data, sip_mask)
        }
        is (CSRAddr.satp) {
          when (write_satp_legal_mode) {
            reg_satp := write_data
          }
        }

        is (CSRAddr.mstatus) {
          reg_mstatus := updateSdFromFs(maskWrite(reg_mstatus, write_data, mstatus_write_mask))
        }
        is (CSRAddr.medeleg) {
          reg_medeleg := maskWrite(reg_medeleg, write_data, medeleg_write_mask)
        }
        is (CSRAddr.mideleg) {
          reg_mideleg := maskWrite(reg_mideleg, write_data, mideleg_write_mask)
        }
        is (CSRAddr.mie) {
          reg_mie := write_data
        }
        is (CSRAddr.mtvec) {
          reg_mtvec := write_data
        }
        is (CSRAddr.mcounteren) {
          reg_mcounteren := maskWrite(reg_mcounteren, write_data, counteren_write_mask)
        }
        is (CSRAddr.menvcfg) {
          reg_menvcfg := maskWrite(reg_menvcfg, write_data, menvcfg_write_mask)
        }
        is (CSRAddr.mscratch) {
          reg_mscratch := write_data
        }
        is (CSRAddr.mepc) {
          reg_mepc := write_data
        }
        is (CSRAddr.mcause) {
          reg_mcause := write_data
        }
        is (CSRAddr.mtval) {
          reg_mtval := write_data
        }
        is (CSRAddr.mip) {
          reg_mip := maskWrite(reg_mip, write_data, mip_write_mask)
        }

      }
    }
  }

  reg_mcountinhibit := mcountinhibit_after_write
  reg_mhpmevent := mhpmevent_after_write
  reg_mcycle := mcycle_after_write + Mux(mcountinhibit_after_write(0), 0.U, 1.U)
  when (!io.time.valid) {
    reg_time := reg_time + 1.U
  }
  reg_minstret := minstret_after_write + Mux(mcountinhibit_after_write(2), 0.U, io.commit_count)

  val machine_pending = mip_value & reg_mie & ~reg_mideleg
  val supervisor_pending = mip_value & reg_mie & reg_mideleg
  val machine_eligible = (machine_pending =/= 0.U) &&
    ((reg_priv_mode =/= PrivMode.M) || reg_mstatus(3))
  val supervisor_eligible = (supervisor_pending =/= 0.U) &&
    ((reg_priv_mode === PrivMode.U) || (reg_priv_mode === PrivMode.S && reg_mstatus(1)))
  val interrupt_cause = WireDefault(0.U(xlen.W))

  when (machine_eligible) {
    when (machine_pending(11)) {
      interrupt_cause := 11.U
    } .elsewhen (machine_pending(3)) {
      interrupt_cause := 3.U
    } .elsewhen (machine_pending(7)) {
      interrupt_cause := 7.U
    }
  } .elsewhen (supervisor_eligible) {
    when (supervisor_pending(9)) {
      interrupt_cause := 9.U
    } .elsewhen (supervisor_pending(1)) {
      interrupt_cause := 1.U
    } .elsewhen (supervisor_pending(5)) {
      interrupt_cause := 5.U
    }
  }

  io.interrupt.valid := machine_eligible || supervisor_eligible
  io.interrupt.bits.cause := interrupt_cause
  io.wfi_wake := (mip_value & reg_mie).orR || io.interrupts.debug

  // ========== Trap handling ==========
  val trap_cause = io.trap.bits.cause
  val trap_cause_idx = trap_cause(log2Ceil(xlen) - 1, 0)
  val trap_pc64 = Cat(
    Fill(xlen - ssParams.vaddrBitsExtended, io.trap.bits.trap_pc(ssParams.vaddrBitsExtended - 1)),
    io.trap.bits.trap_pc
  )
  val trap_delegated_to_s = reg_priv_mode < PrivMode.M && (
    (io.trap.bits.interrupt && reg_mideleg(trap_cause_idx)) ||
    (!io.trap.bits.interrupt && reg_medeleg(trap_cause_idx))
  )
  val trap_value = WireDefault(0.U(xlen.W))
  when (!io.trap.bits.interrupt) {
    trap_value := MuxLookup(trap_cause, 0.U(xlen.W))(Seq(
      Causes.misaligned_fetch.U(xlen.W)    -> trap_pc64,
      Causes.fetch_access.U(xlen.W)        -> io.trap.bits.trap_value,
      // Align with the current NutShell-style NEMU config where CONFIG_TVAL_EX_II is disabled.
      Causes.illegal_instruction.U(xlen.W) -> 0.U,
      Causes.breakpoint.U(xlen.W)          -> trap_pc64,
      Causes.misaligned_load.U(xlen.W)     -> io.trap.bits.trap_value,
      Causes.load_access.U(xlen.W)         -> io.trap.bits.trap_value,
      Causes.misaligned_store.U(xlen.W)    -> io.trap.bits.trap_value,
      Causes.store_access.U(xlen.W)        -> io.trap.bits.trap_value,
      Causes.fetch_page_fault.U(xlen.W)    -> io.trap.bits.trap_value,
      Causes.load_page_fault.U(xlen.W)     -> io.trap.bits.trap_value,
      Causes.store_page_fault.U(xlen.W)    -> io.trap.bits.trap_value
    ))
  }

  val trap_vector_base = Mux(trap_delegated_to_s, reg_stvec, reg_mtvec)
  val trap_vector_offset = Mux(
    io.trap.bits.interrupt && trap_vector_base(1, 0) === 1.U,
    trap_cause << 2,
    0.U
  )
  io.trap_target := ((trap_vector_base & ~3.U(xlen.W)) + trap_vector_offset)(ssParams.vaddrBitsExtended - 1, 0)
  io.trap_return_target := Mux(io.trap_return_mode === PrivMode.S, reg_sepc, reg_mepc)(ssParams.vaddrBitsExtended - 1, 0)

  when (io.trap.valid) {
    val cause = io.trap.bits.cause
    val interrupt_bit = io.trap.bits.interrupt.asUInt

    when (trap_delegated_to_s) {
      reg_scause := Cat(interrupt_bit, cause(xlen - 2, 0))
      reg_sepc := trap_pc64
      reg_stval := trap_value

      reg_mstatus := overwriteBit(
        overwriteBit(
          overwriteBit(reg_mstatus, 8, reg_priv_mode(0)),
          5,
          reg_mstatus(1).asBool
        ),
        1,
        false.B
      )
      reg_priv_mode := PrivMode.S
    } .otherwise {
      reg_mcause := Cat(interrupt_bit, cause(xlen - 2, 0))
      reg_mepc := trap_pc64
      reg_mtval := trap_value

      reg_mstatus := overwriteBit(
        overwriteBit(
          overwriteBits(reg_mstatus, 12, 11, reg_priv_mode),
          7,
          reg_mstatus(3).asBool
        ),
        3,
        false.B
      )
      reg_priv_mode := PrivMode.M
    }
  } .elsewhen (io.trap_return) {
    when (io.trap_return_mode === PrivMode.M) {
      reg_mstatus := overwriteBit(
        overwriteBit(
          overwriteBits(reg_mstatus, 12, 11, PrivMode.U),
          7,
          true.B
        ),
        3,
        reg_mstatus(7).asBool
      )
      reg_priv_mode := reg_mstatus(12, 11)
    } .elsewhen (io.trap_return_mode === PrivMode.S) {
      reg_mstatus := overwriteBit(
        overwriteBit(
          overwriteBit(reg_mstatus, 8, false.B),
          5,
          true.B
        ),
        1,
        reg_mstatus(5).asBool
      )
      reg_priv_mode := Mux(reg_mstatus(8).asBool, PrivMode.S, PrivMode.U)
    }
  }

  // ========== Difftest export ==========
  val diff_csr_state = DifftestModule(new DiffCSRState, delay = 1, dontCare = false)

  private def connectDiffState(state: DiffCSRState): Unit = {
    state.coreid := io.hart_id(7, 0)
    state.privilegeMode := reg_priv_mode
    state.mstatus := reg_mstatus
    state.sstatus := reg_mstatus & sstatus_read_mask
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

  connectDiffState(diff_csr_state)
  connectDiffState(io.difftest)

  io.mmu.satp := reg_satp
  io.mmu.mstatus := reg_mstatus
  io.mmu.priv_mode := reg_priv_mode
  io.mmu.pmpcfg := reg_pmpcfg
  for (idx <- io.mmu.pmpaddr.indices) {
    io.mmu.pmpaddr(idx) := reg_pmpaddr(idx)
    io.mmu.pmpmask(idx) := reg_pmpmask(idx)
  }
}
