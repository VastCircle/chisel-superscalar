package superscalar.lsu

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import freechips.rocketchip.tilelink._
import bus.tilelink._
import freechips.rocketchip.rocket.M_XWR

class Uncache(nLoadPipes: Int)(implicit p: Parameters) extends SSModule {
  val io = IO(new Bundle {
    val load_req = Vec(nLoadPipes, Flipped(Decoupled(new UncacheWordReq)))
    val load_resp = Vec(nLoadPipes, Decoupled(new UncacheWordResp))
    val store_req = Flipped(Decoupled(new UncacheWordReq))
    val store_busy = Output(Bool())
    val mem = new TLBundle(SSTileLink.uncacheBundleParams(1))
  })

  private val beatBytes = SSTileLink.beatBytes
  private val lgBeatBytes = log2Ceil(beatBytes)

  private val s_idle :: s_wait_resp :: s_send_load_resp :: Nil = Enum(3)
  private val state = RegInit(s_idle)

  private val load_arb = Module(new RRArbiter(new UncacheWordReq, nLoadPipes))
  for (i <- 0 until nLoadPipes) {
    load_arb.io.in(i) <> io.load_req(i)
    io.load_resp(i).valid := false.B
    io.load_resp(i).bits := 0.U.asTypeOf(new UncacheWordResp)
  }

  val chosen_req = WireDefault(0.U.asTypeOf(new UncacheWordReq))
  val chosen_is_load = WireDefault(false.B)
  val chosen_load_id = WireDefault(0.U(log2Ceil(math.max(nLoadPipes, 1)).W))

  io.store_req.ready := false.B
  io.store_busy := state =/= s_idle || io.store_req.valid

  when (io.store_req.valid) {
    chosen_req := io.store_req.bits
    chosen_is_load := false.B
  } .otherwise {
    chosen_req := load_arb.io.out.bits
    chosen_is_load := load_arb.io.out.valid
    chosen_load_id := load_arb.io.chosen
  }

  load_arb.io.out.ready := state === s_idle && !io.store_req.valid && io.mem.a.ready
  io.store_req.ready := state === s_idle && io.mem.a.ready

  val req_reg = Reg(new UncacheWordReq)
  val is_load_reg = RegInit(false.B)
  val load_id_reg = RegInit(0.U(log2Ceil(math.max(nLoadPipes, 1)).W))
  val load_resp_data_reg = Reg(UInt(ssParams.xlen.W))

  val byte_offset = chosen_req.paddr(lgBeatBytes - 1, 0)
  val shifted_mask = (chosen_req.mask << byte_offset)(beatBytes - 1, 0)
  val shifted_data = chosen_req.data << (byte_offset << 3)
  val req_is_write = chosen_req.cmd === M_XWR
  val req_byte_mask = MuxLookup(chosen_req.size, 1.U(beatBytes.W))(Seq(
    0.U -> "b00000001".U(beatBytes.W),
    1.U -> "b00000011".U(beatBytes.W),
    2.U -> "b00001111".U(beatBytes.W),
    3.U -> "b11111111".U(beatBytes.W)
  ))
  val read_mask = (req_byte_mask << byte_offset)(beatBytes - 1, 0)
  val issue_req = state === s_idle && (io.store_req.valid || load_arb.io.out.valid)

  io.mem.a.valid := issue_req
  io.mem.a.bits := 0.U.asTypeOf(io.mem.a.bits)
  io.mem.a.bits.opcode := Mux(req_is_write, TLMessages.PutPartialData, TLMessages.Get)
  io.mem.a.bits.param := 0.U
  io.mem.a.bits.size := chosen_req.size
  io.mem.a.bits.source := 0.U
  io.mem.a.bits.address := chosen_req.paddr
  io.mem.a.bits.mask := Mux(req_is_write, shifted_mask, read_mask)
  io.mem.a.bits.data := shifted_data
  io.mem.a.bits.corrupt := false.B

  io.mem.b.ready := false.B
  io.mem.c.valid := false.B
  io.mem.c.bits := 0.U.asTypeOf(io.mem.c.bits)
  io.mem.d.ready := state === s_wait_resp || issue_req
  io.mem.e.valid := false.B
  io.mem.e.bits := 0.U.asTypeOf(io.mem.e.bits)

  when (state === s_idle) {
    when (io.mem.a.fire && io.mem.d.fire) {
      assert(!io.mem.d.bits.denied, "Uncache request should not be denied")
      when (chosen_is_load) {
        load_id_reg := chosen_load_id
        load_resp_data_reg := io.mem.d.bits.data >> (chosen_req.paddr(lgBeatBytes - 1, 0) << 3)
        state := s_send_load_resp
      } .otherwise {
        state := s_idle
      }
    } .elsewhen (io.mem.a.fire) {
      req_reg := chosen_req
      is_load_reg := chosen_is_load
      load_id_reg := chosen_load_id
      state := s_wait_resp
    }
  } .elsewhen (state === s_wait_resp && io.mem.d.fire) {
    assert(!io.mem.d.bits.denied, "Uncache request should not be denied")
    when (is_load_reg) {
      load_resp_data_reg := io.mem.d.bits.data >> (req_reg.paddr(lgBeatBytes - 1, 0) << 3)
      state := s_send_load_resp
    } .otherwise {
      state := s_idle
    }
  }

  when (state === s_send_load_resp) {
    io.load_resp(load_id_reg).valid := true.B
    io.load_resp(load_id_reg).bits.data := load_resp_data_reg
    when (io.load_resp(load_id_reg).fire) {
      state := s_idle
    }
  }
}

object Uncache {
  def apply(nLoadPipes: Int)(implicit p: Parameters): Uncache = Module(new Uncache(nLoadPipes))
}
