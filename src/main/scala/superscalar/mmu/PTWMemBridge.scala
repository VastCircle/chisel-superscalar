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
  private val pteLgSize = log2Ceil(8).U(io.mem.a.bits.size.getWidth.W)

  private val sIdle :: sWaitResp :: Nil = Enum(2)
  private val state = RegInit(sIdle)

  private val respReg = RegInit(0.U.asTypeOf(Valid(new PTWMemResp)))

  io.req.ready := state === sIdle && !respReg.valid && io.mem.a.ready

  io.resp := respReg
  io.replay := false.B

  io.mem.a.valid := state === sIdle && !respReg.valid && io.req.valid
  io.mem.a.bits := 0.U.asTypeOf(io.mem.a.bits)
  io.mem.a.bits.opcode := TLMessages.Get
  io.mem.a.bits.param := 0.U
  io.mem.a.bits.size := pteLgSize
  io.mem.a.bits.source := 0.U
  io.mem.a.bits.address := io.req.bits.paddr
  io.mem.a.bits.mask := Fill(beatBytes, 1.U(1.W))
  io.mem.a.bits.data := 0.U
  io.mem.a.bits.corrupt := false.B

  io.mem.b.ready := false.B
  io.mem.c.valid := false.B
  io.mem.c.bits := 0.U.asTypeOf(io.mem.c.bits)
  io.mem.d.ready := state === sWaitResp || (state === sIdle && !respReg.valid && io.req.valid)
  io.mem.e.valid := false.B
  io.mem.e.bits := 0.U.asTypeOf(io.mem.e.bits)

  when (respReg.valid) {
    respReg.valid := false.B
  }

  when (io.mem.a.fire) {
    assert(io.req.bits.paddr(lgBeatBytes - 1, 0) === 0.U,
      "PTWMemBridge expects beat-aligned PTE addresses")
    when (!io.mem.d.fire) {
      state := sWaitResp
    }
  }

  when (io.mem.d.fire) {
    assert(!io.mem.d.bits.denied, "PTW request should not be denied")
    respReg.valid := true.B
    respReg.bits.data := io.mem.d.bits.data
    respReg.bits.miss := false.B
    respReg.bits.replay := false.B
    respReg.bits.mshr_id := 0.U
    state := sIdle
  }
}

object PTWMemBridge {
  def apply()(implicit p: Parameters): PTWMemBridge = Module(new PTWMemBridge)
}
