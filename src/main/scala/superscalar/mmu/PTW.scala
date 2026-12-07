package superscalar.mmu

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.backend.csr.PrivMode
import superscalar.lsu.DCacheReadReq

class PTWIO(implicit p: Parameters) extends SSBundle {
  val req = Flipped(Decoupled(new PTWReq))
  val csr = Input(new MmuCsrContext)
  val flush = Input(Bool())
  val resp = Output(Valid(new PTWResp))
  val mem = new Bundle {
    val req = Decoupled(new DCacheReadReq)
    val resp = Input(Valid(new PTWMemResp))
    val replay = Input(Bool())
  }
}

class PTW(implicit p: Parameters) extends SSModule {
  val io = IO(new PTWIO)

  private val pteSizeBytes = 8
  private val pteSizeLog2 = log2Ceil(pteSizeBytes)
  private val ppnBits = MmuConstants.ppnBits

  private val s_idle :: s_send_mem :: s_wait_resp :: s_replay :: s_resp :: Nil = Enum(5)
  private val state = RegInit(s_idle)

  private val req_reg = Reg(new PTWReq)
  private val satp_reg = Reg(UInt(ssParams.xlen.W))
  private val mstatus_reg = Reg(UInt(ssParams.xlen.W))
  private val priv_mode_reg = Reg(UInt(2.W))
  private val pmpcfg_reg = Reg(Vec(4, UInt(ssParams.xlen.W)))
  private val pmpaddr_reg = Reg(Vec(8, UInt(ssParams.xlen.W)))
  private val pmpmask_reg = Reg(Vec(8, UInt(pAddrBits.W)))

  private val level_reg = Reg(UInt(2.W))
  private val table_ppn_reg = Reg(UInt(ppnBits.W))
  private val pte_addr_reg = Reg(UInt(pAddrBits.W))
  private val drop_resp_reg = RegInit(false.B)

  private val resp_reg = RegInit(0.U.asTypeOf(Valid(new PTWResp)))

  private val walk_checker = Module(new PmaPmpChecker)
  walk_checker.io.paddr := pte_addr_reg
  walk_checker.io.size := pteSizeLog2.U
  walk_checker.io.access := MmuAccessType.load
  walk_checker.io.priv_mode := PrivMode.S
  walk_checker.io.pmpcfg := pmpcfg_reg
  walk_checker.io.pmpaddr := pmpaddr_reg
  walk_checker.io.pmpmask := pmpmask_reg

  private def vpn(level: UInt, vaddr: UInt): UInt = {
    val vpn0 = vaddr(20, 12)
    val vpn1 = vaddr(29, 21)
    val vpn2 = vaddr(38, 30)
    MuxLookup(level, vpn0)(Seq(
      0.U -> vpn0,
      1.U -> vpn1,
      2.U -> vpn2
    ))
  }

  private val curr_pte_addr = Cat(table_ppn_reg, 0.U(MmuConstants.pageOffsetBits.W)) +
    (vpn(level_reg, req_reg.vaddr) << pteSizeLog2.U)

  io.req.ready := state === s_idle

  io.resp := resp_reg

  io.mem.req.valid := state === s_send_mem && walk_checker.io.allow && !io.flush
  io.mem.req.bits.paddr := pte_addr_reg

  private def clearResp(): Unit = {
    resp_reg.valid := false.B
    resp_reg.bits := 0.U.asTypeOf(new PTWResp)
  }

  private def satpAsid(): UInt = satp_reg(59, 44)

  private def finishPageFault(): Unit = {
    resp_reg.valid := true.B
    resp_reg.bits.target_is_inst := req_reg.target_is_inst
    resp_reg.bits.refill.vpn := req_reg.vaddr(38, 12)
    resp_reg.bits.refill.ppn := 0.U
    resp_reg.bits.refill.asid := satpAsid()
    resp_reg.bits.refill.level := 0.U
    resp_reg.bits.refill.r := false.B
    resp_reg.bits.refill.w := false.B
    resp_reg.bits.refill.x := false.B
    resp_reg.bits.refill.u := false.B
    resp_reg.bits.refill.g := false.B
    resp_reg.bits.refill.a := false.B
    resp_reg.bits.refill.d := false.B
    resp_reg.bits.refill.page_fault := true.B
    resp_reg.bits.refill.access_fault := false.B
    state := s_resp
  }

  private def finishAccessFault(): Unit = {
    resp_reg.valid := true.B
    resp_reg.bits.target_is_inst := req_reg.target_is_inst
    resp_reg.bits.refill.vpn := req_reg.vaddr(38, 12)
    resp_reg.bits.refill.ppn := 0.U
    resp_reg.bits.refill.asid := satpAsid()
    resp_reg.bits.refill.level := 0.U
    resp_reg.bits.refill.r := false.B
    resp_reg.bits.refill.w := false.B
    resp_reg.bits.refill.x := false.B
    resp_reg.bits.refill.u := false.B
    resp_reg.bits.refill.g := false.B
    resp_reg.bits.refill.a := false.B
    resp_reg.bits.refill.d := false.B
    resp_reg.bits.refill.page_fault := false.B
    resp_reg.bits.refill.access_fault := true.B
    state := s_resp
  }

  private def finishLeaf(pte: UInt): Unit = {
    resp_reg.valid := true.B
    resp_reg.bits.target_is_inst := req_reg.target_is_inst
    resp_reg.bits.refill.vpn := req_reg.vaddr(38, 12)
    resp_reg.bits.refill.ppn := pte(10 + ppnBits - 1, 10)
    resp_reg.bits.refill.asid := satpAsid()
    resp_reg.bits.refill.level := level_reg
    resp_reg.bits.refill.r := pte(1)
    resp_reg.bits.refill.w := pte(2)
    resp_reg.bits.refill.x := pte(3)
    resp_reg.bits.refill.u := pte(4)
    resp_reg.bits.refill.g := pte(5)
    resp_reg.bits.refill.a := pte(6)
    resp_reg.bits.refill.d := pte(7)
    resp_reg.bits.refill.page_fault := false.B
    resp_reg.bits.refill.access_fault := false.B
    state := s_resp
  }

  clearResp()

  when (io.flush) {
    when (state === s_send_mem) {
      state := s_idle
    } .elsewhen (state === s_wait_resp || state === s_replay) {
      drop_resp_reg := true.B
    }
  }

  when (state === s_idle && io.req.fire) {
    req_reg := io.req.bits
    satp_reg := io.csr.satp
    mstatus_reg := io.csr.mstatus
    priv_mode_reg := io.csr.priv_mode
    pmpcfg_reg := io.csr.pmpcfg
    pmpaddr_reg := io.csr.pmpaddr
    pmpmask_reg := io.csr.pmpmask
    level_reg := 2.U
    table_ppn_reg := io.csr.satp(ppnBits - 1, 0)
    pte_addr_reg := Cat(io.csr.satp(ppnBits - 1, 0), 0.U(MmuConstants.pageOffsetBits.W)) +
      (vpn(2.U, io.req.bits.vaddr) << pteSizeLog2.U)
    state := s_send_mem
  }

  when (state === s_send_mem && !walk_checker.io.allow) {
    finishAccessFault()
  }

  when (state === s_send_mem && io.mem.req.fire) {
    state := s_wait_resp
  }

  when (state === s_wait_resp && io.mem.resp.valid) {
    val pte = io.mem.resp.bits.data
    val pte_v = pte(0)
    val pte_r = pte(1)
    val pte_w = pte(2)
    val pte_x = pte(3)
    val is_leaf = pte_r || pte_x
    val pte_ppn = pte(10 + ppnBits - 1, 10)
    val misaligned_superpage = MuxLookup(level_reg, false.B)(Seq(
      0.U -> false.B,
      1.U -> pte_ppn(8, 0).orR,
      2.U -> pte_ppn(17, 0).orR
    ))

    when (drop_resp_reg) {
      drop_resp_reg := false.B
      state := s_idle
    } .elsewhen (io.mem.resp.bits.replay || io.mem.replay || io.mem.resp.bits.miss) {
      state := s_replay
    } .elsewhen (!pte_v || (!pte_r && pte_w)) {
      finishPageFault()
    } .elsewhen (is_leaf && misaligned_superpage) {
      finishPageFault()
    } .elsewhen (is_leaf) {
      finishLeaf(pte)
    } .elsewhen (level_reg === 0.U) {
      finishPageFault()
    } .otherwise {
      level_reg := level_reg - 1.U
      table_ppn_reg := pte_ppn
      pte_addr_reg := Cat(pte_ppn, 0.U(MmuConstants.pageOffsetBits.W)) +
        (vpn(level_reg - 1.U, req_reg.vaddr) << pteSizeLog2.U)
      state := s_send_mem
    }
  }

  when (state === s_replay) {
    state := s_send_mem
  }

  when (state === s_resp) {
    state := s_idle
  }
}
