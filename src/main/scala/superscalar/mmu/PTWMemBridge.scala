package superscalar.mmu

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.lsu.DCacheReadReq
import freechips.rocketchip.tilelink._
import bus.tilelink._

class PTWMemBridge(implicit p: Parameters) extends SSModule {
  val io = IO(new Bundle {
    val req = Flipped(Decoupled(new DCacheReadReq))
    val resp = Output(Valid(new PTWMemResp))
    val replay = Output(Bool())
    val mem = new TLBundle(SSTileLink.ptwBundleParams(1))
  })

  private val beatBytes = SSTileLink.beatBytes
  private val lgBeatBytes = log2Ceil(beatBytes)
  private val pte_lg_size = log2Ceil(8).U(io.mem.a.bits.size.getWidth.W)

  private val s_idle :: s_wait_resp :: Nil = Enum(2)
  private val state = RegInit(s_idle)

  private val resp_reg = RegInit(0.U.asTypeOf(Valid(new PTWMemResp)))

  io.req.ready := state === s_idle && !resp_reg.valid && io.mem.a.ready

  io.resp := resp_reg
  io.replay := false.B

  io.mem.a.valid := state === s_idle && !resp_reg.valid && io.req.valid
  io.mem.a.bits := 0.U.asTypeOf(io.mem.a.bits)
  io.mem.a.bits.opcode := TLMessages.Get
  io.mem.a.bits.param := 0.U
  io.mem.a.bits.size := pte_lg_size
  io.mem.a.bits.source := 0.U
  io.mem.a.bits.address := io.req.bits.paddr
  io.mem.a.bits.mask := Fill(beatBytes, 1.U(1.W))
  io.mem.a.bits.data := 0.U
  io.mem.a.bits.corrupt := false.B

  io.mem.b.ready := false.B
  io.mem.c.valid := false.B
  io.mem.c.bits := 0.U.asTypeOf(io.mem.c.bits)
  io.mem.d.ready := state === s_wait_resp || (state === s_idle && !resp_reg.valid && io.req.valid)
  io.mem.e.valid := false.B
  io.mem.e.bits := 0.U.asTypeOf(io.mem.e.bits)

  when (resp_reg.valid) {
    resp_reg.valid := false.B
  }

  when (io.mem.a.fire) {
    assert(io.req.bits.paddr(lgBeatBytes - 1, 0) === 0.U,
      "PTWMemBridge expects beat-aligned PTE addresses")
    when (!io.mem.d.fire) {
      state := s_wait_resp
    }
  }

  when (io.mem.d.fire) {
    assert(!io.mem.d.bits.denied, "PTW request should not be denied")
    resp_reg.valid := true.B
    resp_reg.bits.data := io.mem.d.bits.data
    resp_reg.bits.miss := false.B
    resp_reg.bits.replay := false.B
    resp_reg.bits.mshr_id := 0.U
    state := s_idle
  }
}

object PTWMemBridge {
  def apply()(implicit p: Parameters): PTWMemBridge = Module(new PTWMemBridge)
}
