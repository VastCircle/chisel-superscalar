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
    val loadReq = Vec(nLoadPipes, Flipped(Decoupled(new UncacheWordReq)))
    val loadResp = Vec(nLoadPipes, Decoupled(new UncacheWordResp))
    val storeReq = Flipped(Decoupled(new UncacheWordReq))
    val storeBusy = Output(Bool())
    val mem = new TLBundle(SSTileLink.uncacheBundleParams(1))
  })

  private val beatBytes = SSTileLink.beatBytes
  private val lgBeatBytes = log2Ceil(beatBytes)

  private val sIdle :: sWaitResp :: sSendLoadResp :: Nil = Enum(3)
  private val state = RegInit(sIdle)

  private val loadArb = Module(new RRArbiter(new UncacheWordReq, nLoadPipes))
  for (i <- 0 until nLoadPipes) {
    loadArb.io.in(i) <> io.loadReq(i)
    io.loadResp(i).valid := false.B
    io.loadResp(i).bits := 0.U.asTypeOf(new UncacheWordResp)
  }

  val chosenReq = WireDefault(0.U.asTypeOf(new UncacheWordReq))
  val chosenIsLoad = WireDefault(false.B)
  val chosenLoadId = WireDefault(0.U(log2Ceil(math.max(nLoadPipes, 1)).W))

  io.storeReq.ready := false.B
  io.storeBusy := state =/= sIdle || io.storeReq.valid

  when (io.storeReq.valid) {
    chosenReq := io.storeReq.bits
    chosenIsLoad := false.B
  } .otherwise {
    chosenReq := loadArb.io.out.bits
    chosenIsLoad := loadArb.io.out.valid
    chosenLoadId := loadArb.io.chosen
  }

  loadArb.io.out.ready := state === sIdle && !io.storeReq.valid && io.mem.a.ready
  io.storeReq.ready := state === sIdle && io.mem.a.ready

  val reqReg = Reg(new UncacheWordReq)
  val isLoadReg = RegInit(false.B)
  val loadIdReg = RegInit(0.U(log2Ceil(math.max(nLoadPipes, 1)).W))
  val loadRespDataReg = Reg(UInt(ssParams.xlen.W))

  val byteOffset = chosenReq.paddr(lgBeatBytes - 1, 0)
  val shiftedMask = (chosenReq.mask << byteOffset)(beatBytes - 1, 0)
  val shiftedData = chosenReq.data << (byteOffset << 3)
  val reqIsWrite = chosenReq.cmd === M_XWR
  val reqByteMask = MuxLookup(chosenReq.size, 1.U(beatBytes.W))(Seq(
    0.U -> "b00000001".U(beatBytes.W),
    1.U -> "b00000011".U(beatBytes.W),
    2.U -> "b00001111".U(beatBytes.W),
    3.U -> "b11111111".U(beatBytes.W)
  ))
  val readMask = (reqByteMask << byteOffset)(beatBytes - 1, 0)
  val issueReq = state === sIdle && (io.storeReq.valid || loadArb.io.out.valid)

  io.mem.a.valid := issueReq
  io.mem.a.bits := 0.U.asTypeOf(io.mem.a.bits)
  io.mem.a.bits.opcode := Mux(reqIsWrite, TLMessages.PutPartialData, TLMessages.Get)
  io.mem.a.bits.param := 0.U
  io.mem.a.bits.size := chosenReq.size
  io.mem.a.bits.source := 0.U
  io.mem.a.bits.address := chosenReq.paddr
  io.mem.a.bits.mask := Mux(reqIsWrite, shiftedMask, readMask)
  io.mem.a.bits.data := shiftedData
  io.mem.a.bits.corrupt := false.B

  io.mem.b.ready := false.B
  io.mem.c.valid := false.B
  io.mem.c.bits := 0.U.asTypeOf(io.mem.c.bits)
  io.mem.d.ready := state === sWaitResp || issueReq
  io.mem.e.valid := false.B
  io.mem.e.bits := 0.U.asTypeOf(io.mem.e.bits)

  when (state === sIdle) {
    when (io.mem.a.fire && io.mem.d.fire) {
      assert(!io.mem.d.bits.denied, "Uncache request should not be denied")
      when (chosenIsLoad) {
        loadIdReg := chosenLoadId
        loadRespDataReg := io.mem.d.bits.data >> (chosenReq.paddr(lgBeatBytes - 1, 0) << 3)
        state := sSendLoadResp
      } .otherwise {
        state := sIdle
      }
    } .elsewhen (io.mem.a.fire) {
      reqReg := chosenReq
      isLoadReg := chosenIsLoad
      loadIdReg := chosenLoadId
      state := sWaitResp
    }
  } .elsewhen (state === sWaitResp && io.mem.d.fire) {
    assert(!io.mem.d.bits.denied, "Uncache request should not be denied")
    when (isLoadReg) {
      loadRespDataReg := io.mem.d.bits.data >> (reqReg.paddr(lgBeatBytes - 1, 0) << 3)
      state := sSendLoadResp
    } .otherwise {
      state := sIdle
    }
  }

  when (state === sSendLoadResp) {
    io.loadResp(loadIdReg).valid := true.B
    io.loadResp(loadIdReg).bits.data := loadRespDataReg
    when (io.loadResp(loadIdReg).fire) {
      state := sIdle
    }
  }
}

object Uncache {
  def apply(nLoadPipes: Int)(implicit p: Parameters): Uncache = Module(new Uncache(nLoadPipes))
}
