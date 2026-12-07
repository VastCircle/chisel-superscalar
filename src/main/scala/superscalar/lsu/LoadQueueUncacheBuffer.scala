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
    val src_port = UInt(log2Ceil(math.max(backendParams.numLsuExu, 1)).W)
  }

  val io = IO(new Bundle {
    val req = Vec(backendParams.numLsuExu, Flipped(Decoupled(new LoadUncacheReq)))
    val uncache_req = Decoupled(new UncacheWordReq)
    val uncache_resp = Flipped(Decoupled(new UncacheWordResp))
    val write_back = Vec(backendParams.numLsuExu, Decoupled(new ExuOutBundle))
    val lq_update = Decoupled(new LoadQueueUpdateReq)
    val rob_head = Input(new RobPtr)
    val sq_drain_ptr = Input(new StqPtr)
    val redirect = Flipped(Valid(new RedirectBundle))
  })

  private val numEntries = 4

  private val entries = Reg(Vec(numEntries, new UncacheBufferEntry))
  private val valids = RegInit(VecInit(Seq.fill(numEntries)(false.B)))

  private val inflight_valid = RegInit(false.B)
  private val inflight_entry = Reg(new UncacheBufferEntry)

  private val resp_valid = RegInit(false.B)
  private val resp_entry = Reg(new UncacheBufferEntry)
  private val resp_data_reg = Reg(UInt(ssParams.xlen.W))

  // Younger requests can be dropped locally on redirect before they ever reach the external bus.
  for (i <- 0 until numEntries) {
    when (valids(i) && entries(i).req.uop.rob_ptr.needFlush(io.redirect)) {
      valids(i) := false.B
    }
  }

  io.req.foreach { req =>
    req.ready := false.B
  }

  var free_mask = VecInit(valids.map(v => !v)).asUInt
  for (src <- 0 until backendParams.numLsuExu) {
    val alloc_oh = PriorityEncoderOH(free_mask)
    val can_alloc = io.req(src).valid && free_mask.orR
    io.req(src).ready := free_mask.orR
    when (io.req(src).fire) {
      for (idx <- 0 until numEntries) {
        when (alloc_oh(idx)) {
          entries(idx).req := io.req(src).bits
          entries(idx).src_port := src.U
          valids(idx) := true.B
        }
      }
    }
    free_mask = Mux(can_alloc, free_mask & ~alloc_oh.asUInt, free_mask)
  }

  val issue_vec = VecInit((0 until numEntries).map { i =>
    valids(i) &&
    !entries(i).req.uop.rob_ptr.needFlush(io.redirect) &&
    (entries(i).req.uop.rob_ptr === io.rob_head) &&
    (entries(i).req.uop.stq_ptr === io.sq_drain_ptr)
  })
  val has_issue = issue_vec.asUInt.orR
  val issue_idx = PriorityEncoder(issue_vec)
  val issue_entry = WireInit(0.U.asTypeOf(new UncacheBufferEntry))
  when (has_issue) {
    issue_entry := Mux1H(issue_vec, entries)
  }

  io.uncache_req.valid := !inflight_valid && has_issue
  io.uncache_req.bits.cmd := issue_entry.req.uop.mem_cmd
  io.uncache_req.bits.paddr := issue_entry.req.paddr
  io.uncache_req.bits.size := issue_entry.req.uop.mem_size
  io.uncache_req.bits.data := 0.U
  io.uncache_req.bits.mask := 0.U

  when (io.uncache_req.fire) {
    inflight_valid := true.B
    inflight_entry := issue_entry
    valids(issue_idx) := false.B
  }

  io.uncache_resp.ready := inflight_valid && !resp_valid

  io.write_back.foreach { wb =>
    wb.valid := false.B
    wb.bits := 0.U.asTypeOf(new ExuOutBundle)
  }

  io.lq_update.valid := false.B
  io.lq_update.bits := 0.U.asTypeOf(new LoadQueueUpdateReq)

  when (io.uncache_resp.fire) {
    inflight_valid := false.B
    when (!inflight_entry.req.uop.rob_ptr.needFlush(io.redirect)) {
      resp_valid := true.B
      resp_entry := inflight_entry
      resp_data_reg := io.uncache_resp.bits.data
    }
  }

  val resp_killed = resp_valid && resp_entry.req.uop.rob_ptr.needFlush(io.redirect)
  val resp_data = LoadDataGen(resp_data_reg, resp_entry.req.addr, resp_entry.req.uop.mem_size, resp_entry.req.uop.mem_signed)
  val selected_write_back_ready = Mux1H(
    (0 until backendParams.numLsuExu).map(i => (resp_entry.src_port === i.U) -> io.write_back(i).ready)
  )
  val resp_ready = selected_write_back_ready && io.lq_update.ready

  when (resp_valid && !resp_killed) {
    for (i <- 0 until backendParams.numLsuExu) {
      when (resp_entry.src_port === i.U) {
        io.write_back(i).valid := true.B
        io.write_back(i).bits.uop := resp_entry.req.uop
        io.write_back(i).bits.data := resp_data
        io.write_back(i).bits.debug_pc := resp_entry.req.uop.pc
        io.write_back(i).bits.redirect <> DontCare
        io.write_back(i).bits.rob_ptr := resp_entry.req.uop.rob_ptr
        io.write_back(i).bits.pdest := resp_entry.req.uop.pdst
        io.write_back(i).bits.exception := false.B
        io.write_back(i).bits.rf_wen := resp_entry.req.uop.dst_rtype =/= RT_X
        io.write_back(i).bits.exception_vec := 0.U
        io.write_back(i).bits.mem_addr := resp_entry.req.addr
        io.write_back(i).bits.is_mmio := resp_entry.req.mmio
      }
    }

    io.lq_update.valid := true.B
    io.lq_update.bits.lq_idx := resp_entry.req.uop.ldq_ptr.value
    io.lq_update.bits.vaddr := resp_entry.req.addr
    io.lq_update.bits.paddr.valid := true.B
    io.lq_update.bits.paddr.bits := resp_entry.req.paddr
    io.lq_update.bits.data.valid := true.B
    io.lq_update.bits.data.bits := resp_data
    io.lq_update.bits.need_replay := false.B
    io.lq_update.bits.success := true.B
    io.lq_update.bits.mshr_id := 0.U
    io.lq_update.bits.replay_case := 0.U
    io.lq_update.bits.stq_ptr := 0.U.asTypeOf(new StqPtr)
  }

  when (resp_valid && (resp_killed || resp_ready)) {
    resp_valid := false.B
  }
}

object LoadQueueUncacheBuffer {
  def apply()(implicit p: Parameters): LoadQueueUncacheBuffer = Module(new LoadQueueUncacheBuffer)
}
