package superscalar.lsu

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.backend.BackendBundles.ExuOutBundle
import superscalar.backend.BackendParams
import superscalar.backend.rob.RobPtr
import superscalar._


class LoadQueueUncacheBuffer(implicit p: Parameters) extends SSModule {
  private val backendParams = BackendParams()

  class UncacheBufferEntry extends Bundle {
    val req = new LoadUncacheReq()
    val srcPort = UInt(log2Ceil(math.max(backendParams.numLsuExu, 1)).W)
  }

  val io = IO(new Bundle {
    val req = Vec(backendParams.numLsuExu, Flipped(Decoupled(new LoadUncacheReq)))
    val uncacheReq = Decoupled(new UncacheWordReq)
    val uncacheResp = Flipped(Decoupled(new UncacheWordResp))
    val writeBack = Vec(backendParams.numLsuExu, Decoupled(new ExuOutBundle))
    val lqUpdate = Decoupled(new LoadQueueUpdateReq)
    val robHead = Input(new RobPtr)
    val sqDrainPtr = Input(new stqPtr)
    val redirect = Flipped(Valid(new RedirectBundle))
  })

  private val numEntries = 4

  private val entries = Reg(Vec(numEntries, new UncacheBufferEntry))
  private val valids = RegInit(VecInit(Seq.fill(numEntries)(false.B)))

  private val inflightValid = RegInit(false.B)
  private val inflightEntry = Reg(new UncacheBufferEntry)

  private val respValid = RegInit(false.B)
  private val respEntry = Reg(new UncacheBufferEntry)
  private val respDataReg = Reg(UInt(ssParams.xlen.W))

  // Younger requests can be dropped locally on redirect before they ever reach the external bus.
  for (i <- 0 until numEntries) {
    when (valids(i) && entries(i).req.uop.rob_ptr.needFlush(io.redirect)) {
      valids(i) := false.B
    }
  }

  io.req.foreach { req =>
    req.ready := false.B
  }

  var freeMask = VecInit(valids.map(v => !v)).asUInt
  for (src <- 0 until backendParams.numLsuExu) {
    val allocOH = PriorityEncoderOH(freeMask)
    val canAlloc = io.req(src).valid && freeMask.orR
    io.req(src).ready := freeMask.orR
    when (io.req(src).fire) {
      for (idx <- 0 until numEntries) {
        when (allocOH(idx)) {
          entries(idx).req := io.req(src).bits
          entries(idx).srcPort := src.U
          valids(idx) := true.B
        }
      }
    }
    freeMask = Mux(canAlloc, freeMask & ~allocOH.asUInt, freeMask)
  }

  val issueVec = VecInit((0 until numEntries).map { i =>
    valids(i) &&
    !entries(i).req.uop.rob_ptr.needFlush(io.redirect) &&
    (entries(i).req.uop.rob_ptr === io.robHead) &&
    (entries(i).req.uop.stq_ptr === io.sqDrainPtr)
  })
  val hasIssue = issueVec.asUInt.orR
  val issueIdx = PriorityEncoder(issueVec)
  val issueEntry = WireInit(0.U.asTypeOf(new UncacheBufferEntry))
  when (hasIssue) {
    issueEntry := Mux1H(issueVec, entries)
  }

  io.uncacheReq.valid := !inflightValid && hasIssue
  io.uncacheReq.bits.cmd := issueEntry.req.uop.mem_cmd
  io.uncacheReq.bits.paddr := issueEntry.req.paddr
  io.uncacheReq.bits.size := issueEntry.req.uop.mem_size
  io.uncacheReq.bits.data := 0.U
  io.uncacheReq.bits.mask := 0.U

  when (io.uncacheReq.fire) {
    inflightValid := true.B
    inflightEntry := issueEntry
    valids(issueIdx) := false.B
  }

  io.uncacheResp.ready := inflightValid && !respValid

  io.writeBack.foreach { wb =>
    wb.valid := false.B
    wb.bits := 0.U.asTypeOf(new ExuOutBundle)
  }

  io.lqUpdate.valid := false.B
  io.lqUpdate.bits := 0.U.asTypeOf(new LoadQueueUpdateReq)

  when (io.uncacheResp.fire) {
    inflightValid := false.B
    when (!inflightEntry.req.uop.rob_ptr.needFlush(io.redirect)) {
      respValid := true.B
      respEntry := inflightEntry
      respDataReg := io.uncacheResp.bits.data
    }
  }

  val respKilled = respValid && respEntry.req.uop.rob_ptr.needFlush(io.redirect)
  val respData = LoadDataGen(respDataReg, respEntry.req.addr, respEntry.req.uop.mem_size, respEntry.req.uop.mem_signed)
  val selectedWriteBackReady = Mux1H(
    (0 until backendParams.numLsuExu).map(i => (respEntry.srcPort === i.U) -> io.writeBack(i).ready)
  )
  val respReady = selectedWriteBackReady && io.lqUpdate.ready

  when (respValid && !respKilled) {
    for (i <- 0 until backendParams.numLsuExu) {
      when (respEntry.srcPort === i.U) {
        io.writeBack(i).valid := true.B
        io.writeBack(i).bits.uop := respEntry.req.uop
        io.writeBack(i).bits.data := respData
        io.writeBack(i).bits.debug_pc := respEntry.req.uop.pc
        io.writeBack(i).bits.redirect <> DontCare
        io.writeBack(i).bits.robPtr := respEntry.req.uop.rob_ptr
        io.writeBack(i).bits.pdest := respEntry.req.uop.pdst
        io.writeBack(i).bits.exception := false.B
        io.writeBack(i).bits.rfWen := respEntry.req.uop.dst_rtype =/= RT_X
        io.writeBack(i).bits.exceptionVec := 0.U
        io.writeBack(i).bits.memAddr := respEntry.req.addr
        io.writeBack(i).bits.isMMIO := respEntry.req.mmio
      }
    }

    io.lqUpdate.valid := true.B
    io.lqUpdate.bits.lqIdx := respEntry.req.uop.ldq_ptr.value
    io.lqUpdate.bits.vaddr := respEntry.req.addr
    io.lqUpdate.bits.paddr.valid := true.B
    io.lqUpdate.bits.paddr.bits := respEntry.req.paddr
    io.lqUpdate.bits.data.valid := true.B
    io.lqUpdate.bits.data.bits := respData
    io.lqUpdate.bits.need_replay := false.B
    io.lqUpdate.bits.success := true.B
    io.lqUpdate.bits.mshr_id := 0.U
    io.lqUpdate.bits.replay_case := 0.U
    io.lqUpdate.bits.stq_ptr := 0.U.asTypeOf(new stqPtr)
  }

  when (respValid && (respKilled || respReady)) {
    respValid := false.B
  }
}

object LoadQueueUncacheBuffer {
  def apply()(implicit p: Parameters): LoadQueueUncacheBuffer = Module(new LoadQueueUncacheBuffer)
}
