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

  private val sIdle :: sSendMem :: sWaitResp :: sReplay :: sResp :: Nil = Enum(5)
  private val state = RegInit(sIdle)

  private val reqReg = Reg(new PTWReq)
  private val satpReg = Reg(UInt(ssParams.xlen.W))
  private val mstatusReg = Reg(UInt(ssParams.xlen.W))
  private val privModeReg = Reg(UInt(2.W))
  private val pmpcfgReg = Reg(Vec(4, UInt(ssParams.xlen.W)))
  private val pmpaddrReg = Reg(Vec(8, UInt(ssParams.xlen.W)))
  private val pmpmaskReg = Reg(Vec(8, UInt(PAddrBits.W)))

  private val levelReg = Reg(UInt(2.W))
  private val tablePpnReg = Reg(UInt(ppnBits.W))
  private val pteAddrReg = Reg(UInt(PAddrBits.W))
  private val dropRespReg = RegInit(false.B)

  private val respReg = RegInit(0.U.asTypeOf(Valid(new PTWResp)))

  private val walkChecker = Module(new PmaPmpChecker)
  walkChecker.io.paddr := pteAddrReg
  walkChecker.io.size := pteSizeLog2.U
  walkChecker.io.access := MmuAccessType.load
  walkChecker.io.privMode := PrivMode.S
  walkChecker.io.pmpcfg := pmpcfgReg
  walkChecker.io.pmpaddr := pmpaddrReg
  walkChecker.io.pmpmask := pmpmaskReg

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

  private val currPteAddr = Cat(tablePpnReg, 0.U(MmuConstants.pageOffsetBits.W)) +
    (vpn(levelReg, reqReg.vaddr) << pteSizeLog2.U)

  io.req.ready := state === sIdle

  io.resp := respReg

  io.mem.req.valid := state === sSendMem && walkChecker.io.allow && !io.flush
  io.mem.req.bits.paddr := pteAddrReg

  private def clearResp(): Unit = {
    respReg.valid := false.B
    respReg.bits := 0.U.asTypeOf(new PTWResp)
  }

  private def satpAsid(): UInt = satpReg(59, 44)

  private def finishPageFault(): Unit = {
    respReg.valid := true.B
    respReg.bits.targetIsInst := reqReg.targetIsInst
    respReg.bits.refill.vpn := reqReg.vaddr(38, 12)
    respReg.bits.refill.ppn := 0.U
    respReg.bits.refill.asid := satpAsid()
    respReg.bits.refill.level := 0.U
    respReg.bits.refill.r := false.B
    respReg.bits.refill.w := false.B
    respReg.bits.refill.x := false.B
    respReg.bits.refill.u := false.B
    respReg.bits.refill.g := false.B
    respReg.bits.refill.a := false.B
    respReg.bits.refill.d := false.B
    respReg.bits.refill.pageFault := true.B
    respReg.bits.refill.accessFault := false.B
    state := sResp
  }

  private def finishAccessFault(): Unit = {
    respReg.valid := true.B
    respReg.bits.targetIsInst := reqReg.targetIsInst
    respReg.bits.refill.vpn := reqReg.vaddr(38, 12)
    respReg.bits.refill.ppn := 0.U
    respReg.bits.refill.asid := satpAsid()
    respReg.bits.refill.level := 0.U
    respReg.bits.refill.r := false.B
    respReg.bits.refill.w := false.B
    respReg.bits.refill.x := false.B
    respReg.bits.refill.u := false.B
    respReg.bits.refill.g := false.B
    respReg.bits.refill.a := false.B
    respReg.bits.refill.d := false.B
    respReg.bits.refill.pageFault := false.B
    respReg.bits.refill.accessFault := true.B
    state := sResp
  }

  private def finishLeaf(pte: UInt): Unit = {
    respReg.valid := true.B
    respReg.bits.targetIsInst := reqReg.targetIsInst
    respReg.bits.refill.vpn := reqReg.vaddr(38, 12)
    respReg.bits.refill.ppn := pte(10 + ppnBits - 1, 10)
    respReg.bits.refill.asid := satpAsid()
    respReg.bits.refill.level := levelReg
    respReg.bits.refill.r := pte(1)
    respReg.bits.refill.w := pte(2)
    respReg.bits.refill.x := pte(3)
    respReg.bits.refill.u := pte(4)
    respReg.bits.refill.g := pte(5)
    respReg.bits.refill.a := pte(6)
    respReg.bits.refill.d := pte(7)
    respReg.bits.refill.pageFault := false.B
    respReg.bits.refill.accessFault := false.B
    state := sResp
  }

  clearResp()

  when (io.flush) {
    when (state === sSendMem) {
      state := sIdle
    } .elsewhen (state === sWaitResp || state === sReplay) {
      dropRespReg := true.B
    }
  }

  when (state === sIdle && io.req.fire) {
    reqReg := io.req.bits
    satpReg := io.csr.satp
    mstatusReg := io.csr.mstatus
    privModeReg := io.csr.privMode
    pmpcfgReg := io.csr.pmpcfg
    pmpaddrReg := io.csr.pmpaddr
    pmpmaskReg := io.csr.pmpmask
    levelReg := 2.U
    tablePpnReg := io.csr.satp(ppnBits - 1, 0)
    pteAddrReg := Cat(io.csr.satp(ppnBits - 1, 0), 0.U(MmuConstants.pageOffsetBits.W)) +
      (vpn(2.U, io.req.bits.vaddr) << pteSizeLog2.U)
    state := sSendMem
  }

  when (state === sSendMem && !walkChecker.io.allow) {
    finishAccessFault()
  }

  when (state === sSendMem && io.mem.req.fire) {
    state := sWaitResp
  }

  when (state === sWaitResp && io.mem.resp.valid) {
    val pte = io.mem.resp.bits.data
    val pteV = pte(0)
    val pteR = pte(1)
    val pteW = pte(2)
    val pteX = pte(3)
    val isLeaf = pteR || pteX
    val ptePpn = pte(10 + ppnBits - 1, 10)
    val misalignedSuperpage = MuxLookup(levelReg, false.B)(Seq(
      0.U -> false.B,
      1.U -> ptePpn(8, 0).orR,
      2.U -> ptePpn(17, 0).orR
    ))

    when (dropRespReg) {
      dropRespReg := false.B
      state := sIdle
    } .elsewhen (io.mem.resp.bits.replay || io.mem.replay || io.mem.resp.bits.miss) {
      state := sReplay
    } .elsewhen (!pteV || (!pteR && pteW)) {
      finishPageFault()
    } .elsewhen (isLeaf && misalignedSuperpage) {
      finishPageFault()
    } .elsewhen (isLeaf) {
      finishLeaf(pte)
    } .elsewhen (levelReg === 0.U) {
      finishPageFault()
    } .otherwise {
      levelReg := levelReg - 1.U
      tablePpnReg := ptePpn
      pteAddrReg := Cat(ptePpn, 0.U(MmuConstants.pageOffsetBits.W)) +
        (vpn(levelReg - 1.U, reqReg.vaddr) << pteSizeLog2.U)
      state := sSendMem
    }
  }

  when (state === sReplay) {
    state := sSendMem
  }

  when (state === sResp) {
    state := sIdle
  }
}
