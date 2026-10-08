package top

import chisel3._
import chisel3.experimental.ExtModule
import chisel3.util._
import difftest.common.DifftestMem
import org.chipsalliance.cde.config.Parameters
import org.chipsalliance.diplomacy.lazymodule.{InModuleBody, LazyModule, LazyModuleImp}

import freechips.rocketchip.amba.AMBACorrupt
import freechips.rocketchip.amba.axi4._
import freechips.rocketchip.diplomacy.{AddressSet, RegionType, TransferSizes}
import freechips.rocketchip.resources.DiplomaticSRAM
import freechips.rocketchip.subsystem.{CanHaveMasterAXI4MemPort, ExtMem}
import freechips.rocketchip.util.BundleMap

private class DramSim3RequestHelper(requestType: Int)
    extends ExtModule(Map("REQUEST_TYPE" -> requestType)) with HasExtModuleInline {
  val clock = IO(Input(Clock()))
  val reset = IO(Input(Reset()))
  val io = IO(new Bundle {
    val req = Flipped(Valid(new Bundle {
      val addr = UInt(64.W)
      val id = UInt(32.W)
    }))
    val response = Output(Bool())
  })

  setInline(
    s"$desiredName.v",
    s"""
       |import "DPI-C" function bit memory_request (
       |  input longint address,
       |  input int id,
       |  input bit isWrite
       |);
       |
       |module $desiredName #(
       |  parameter REQUEST_TYPE
       |)(
       |  input clock,
       |  input reset,
       |  input io_req_valid,
       |  input [63:0] io_req_bits_addr,
       |  input [31:0] io_req_bits_id,
       |  output reg io_response
       |);
       |
       |always @(posedge clock or posedge reset) begin
       |  if (reset) begin
       |    io_response <= 1'b0;
       |  end else if (io_req_valid) begin
       |    io_response <= memory_request(io_req_bits_addr, io_req_bits_id, REQUEST_TYPE);
       |  end else begin
       |    io_response <= 1'b0;
       |  end
       |end
       |
       |endmodule
       |""".stripMargin
  )
}

private class DramSim3ResponseHelper(requestType: Int)
    extends ExtModule(Map("REQUEST_TYPE" -> requestType)) with HasExtModuleInline {
  val clock = IO(Input(Clock()))
  val reset = IO(Input(Reset()))
  val enable = IO(Input(Bool()))
  val response = IO(Output(UInt(64.W)))

  setInline(
    s"$desiredName.v",
    s"""
       |import "DPI-C" function longint memory_response (
       |  input bit isWrite
       |);
       |
       |module $desiredName #(
       |  parameter REQUEST_TYPE
       |)(
       |  input clock,
       |  input reset,
       |  input enable,
       |  output reg [63:0] response
       |);
       |
       |always @(posedge clock or posedge reset) begin
       |  if (reset) begin
       |    response <= 64'b0;
       |  end else if (enable) begin
       |    response <= memory_response(REQUEST_TYPE);
       |  end else begin
       |    response <= 64'b0;
       |  end
       |end
       |
       |endmodule
       |""".stripMargin
  )
}

trait DramSim3MemoryHelper { this: Module =>
  private def requestType(isWrite: Boolean): Int = if (isWrite) 1 else 0

  private def request(valid: Bool, addr: UInt, id: UInt, isWrite: Boolean): Bool = {
    val helper = Module(new DramSim3RequestHelper(requestType(isWrite)))
    helper.clock := clock
    helper.reset := reset
    helper.io.req.valid := valid
    helper.io.req.bits.addr := addr
    helper.io.req.bits.id := id
    helper.io.response
  }

  protected def readRequest(valid: Bool, addr: UInt, id: UInt): Bool =
    request(valid, addr, id, isWrite = false)

  protected def writeRequest(valid: Bool, addr: UInt, id: UInt): Bool =
    request(valid, addr, id, isWrite = true)

  private def response(enable: Bool, isWrite: Boolean): (Bool, UInt) = {
    val helper = Module(new DramSim3ResponseHelper(requestType(isWrite)))
    helper.clock := clock
    helper.reset := reset
    helper.enable := enable
    (helper.response(32).asBool, helper.response(31, 0))
  }

  protected def readResponse(enable: Bool): (Bool, UInt) =
    response(enable, isWrite = false)

  protected def writeResponse(enable: Bool): (Bool, UInt) =
    response(enable, isWrite = true)
}

class AXI4DramSim3RAM(
    address: AddressSet,
    cacheable: Boolean = true,
    executable: Boolean = true,
    beatBytes: Int = 4,
    devName: Option[String] = None,
    errors: Seq[AddressSet] = Nil,
    wcorrupt: Boolean = true
  )(implicit p: Parameters) extends DiplomaticSRAM(address, beatBytes, devName) {
  val node = AXI4SlaveNode(Seq(AXI4SlavePortParameters(
    Seq(AXI4SlaveParameters(
      address = List(address) ++ errors,
      resources = resources,
      regionType = if (cacheable) RegionType.UNCACHED else RegionType.IDEMPOTENT,
      executable = executable,
      supportsRead = TransferSizes(1, beatBytes),
      supportsWrite = TransferSizes(1, beatBytes),
      interleavedId = Some(0))),
    beatBytes = beatBytes,
    requestKeys = if (wcorrupt) Seq(AMBACorrupt) else Seq(),
    minLatency = 1)))

  private val outer = this

  lazy val module = new Impl

  class Impl extends LazyModuleImp(this) with DramSim3MemoryHelper {
    val (in, _) = node.in(0)
    val memByte = BigInt(1) << mask.count(identity)
    val ramBaseAddr = outer.address.base
    val ramIndexBits = log2Ceil(beatBytes)
    val ramOffsetBits = log2Ceil(memByte)
    val ramHelper = DifftestMem(memByte, beatBytes, 8, singlePort = false)

    def ramIndex(addr: UInt): UInt =
      ((addr - ramBaseAddr.U)(ramOffsetBits - 1, 0) >> ramIndexBits).asUInt

    val dramReqIdWidth = 8
    val numOutstanding = 1 << dramReqIdWidth
    val addressMem = Reg(Vec(numOutstanding, UInt((in.ar.bits.addr.getWidth - ramIndexBits).W)))
    val arlenMem = Reg(Vec(numOutstanding, UInt(in.ar.bits.len.getWidth.W)))
    val externalIdMem = Reg(Vec(numOutstanding, UInt(in.ar.bits.id.getWidth.W)))
    val readEchoMem = Reg(Vec(numOutstanding, BundleMap(in.params.echoFields)))

    val dramReadReqId = RegInit(0.U(dramReqIdWidth.W))
    val pendingReadReqValid = RegInit(false.B)
    val pendingReadReqBits = RegEnable(in.ar.bits, in.ar.fire)
    val pendingReadReqDramId = Reg(UInt(dramReqIdWidth.W))
    val pendingReadReqReady = Wire(Bool())
    val pendingReadNeedReq = pendingReadReqValid && !pendingReadReqReady
    val readReqValid = pendingReadNeedReq || in.ar.valid
    val readReqBits = Mux(pendingReadNeedReq, pendingReadReqBits, in.ar.bits)
    val readReqDramId = Mux(pendingReadNeedReq, pendingReadReqDramId, dramReadReqId)
    pendingReadReqReady := readRequest(readReqValid, readReqBits.addr, readReqDramId)

    when (in.ar.fire) {
      pendingReadReqValid := true.B
      pendingReadReqDramId := dramReadReqId
      dramReadReqId := dramReadReqId + 1.U
      addressMem(dramReadReqId) := ramIndex(readReqBits.addr)
      arlenMem(dramReadReqId) := readReqBits.len
      externalIdMem(dramReadReqId) := readReqBits.id
      readEchoMem(dramReadReqId) :<= readReqBits.echo
    }.elsewhen (pendingReadReqReady) {
      pendingReadReqValid := false.B
    }
    in.ar.ready := !pendingReadReqValid || pendingReadReqReady

    val pendingWriteReqValid = RegInit(VecInit.fill(2)(false.B))
    val pendingWriteReqBits = RegEnable(in.aw.bits, in.aw.fire)
    val pendingWriteReqReady = Wire(Bool())
    val pendingWriteNeedReq = pendingWriteReqValid.last && !pendingWriteReqReady
    val writeReqValid = pendingWriteReqValid.head &&
      (pendingWriteNeedReq || in.w.valid && in.w.bits.last)
    pendingWriteReqReady := writeRequest(writeReqValid, pendingWriteReqBits.addr, pendingWriteReqBits.id)

    when (in.aw.fire) {
      pendingWriteReqValid.head := true.B
    }.elsewhen (pendingWriteReqReady) {
      pendingWriteReqValid.head := false.B
    }
    val writeReqLast = in.w.fire && in.w.bits.last
    when (writeReqLast) {
      pendingWriteReqValid.last := true.B
    }.elsewhen (pendingWriteReqReady) {
      pendingWriteReqValid.last := false.B
    }
    in.aw.ready := !pendingWriteReqValid.head || pendingWriteReqReady
    in.w.ready := in.aw.ready || !pendingWriteReqValid.last

    val wdataCnt = Counter(1 << AXI4Parameters.lenBits)
    val writeReqAddr = Mux(in.aw.fire, in.aw.bits.addr, pendingWriteReqBits.addr)
    val writeReqIndex = ramIndex(writeReqAddr) + wdataCnt.value
    when (in.w.fire) {
      ramHelper.write(
        addr = writeReqIndex,
        data = in.w.bits.data.asTypeOf(Vec(beatBytes, UInt(8.W))),
        mask = in.w.bits.strb.asBools
      )
    }
    when (writeReqLast) {
      wdataCnt.reset()
    }.elsewhen (in.w.fire) {
      wdataCnt.inc()
    }

    val rResp = Wire(Decoupled(chiselTypeOf(in.r.bits)))
    val pendingReadRespValid = RegInit(false.B)
    val pendingReadRespDramId = Reg(UInt(dramReqIdWidth.W))
    val hasReadResp = Wire(Bool())
    val readRespLast = rResp.fire && rResp.bits.last
    val readRequestCnt = RegInit(0.U(8.W))
    val readHaveReqCnt = readRequestCnt =/= 0.U
    val (readRespValid, readRespId) = readResponse((!hasReadResp || readRespLast) && readHaveReqCnt)
    val readRespDramId = readRespId(dramReqIdWidth - 1, 0)
    val activeReadRespDramId = Mux(pendingReadRespValid, pendingReadRespDramId, readRespDramId)
    hasReadResp := (readRespValid && !readRespLast) || pendingReadRespValid
    val rdataCnt = Counter(1 << AXI4Parameters.lenBits)
    val readRespAddr = addressMem(activeReadRespDramId) + rdataCnt.value
    val readRespLen = arlenMem(activeReadRespDramId)
    val readRespExternalId = externalIdMem(activeReadRespDramId)
    rResp.valid := readRespValid || pendingReadRespValid
    rResp.bits := DontCare
    rResp.bits.id := readRespExternalId
    rResp.bits.resp := AXI4Parameters.RESP_OKAY
    rResp.bits.last := rdataCnt.value === readRespLen
    rResp.bits.echo :<= readEchoMem(activeReadRespDramId)

    when (pendingReadReqReady && !readRespValid) {
      readRequestCnt := readRequestCnt + 1.U
    }.elsewhen (readRespValid && !pendingReadReqReady) {
      readRequestCnt := readRequestCnt - 1.U
    }
    when (!pendingReadRespValid && readRespValid && !readRespLast) {
      pendingReadRespValid := true.B
      pendingReadRespDramId := readRespDramId
    }.elsewhen (pendingReadRespValid && !readRespValid && readRespLast) {
      pendingReadRespValid := false.B
    }
    when (readRespLast) {
      rdataCnt.reset()
    }.elsewhen (rResp.fire) {
      rdataCnt.inc()
    }

    val rPipeValid = RegInit(false.B)
    when (in.r.fire) {
      rPipeValid := false.B
    }
    when (rResp.fire) {
      rPipeValid := true.B
    }
    in.r.valid := rPipeValid
    in.r.bits := RegEnable(rResp.bits, rResp.fire)
    rResp.ready := !rPipeValid || in.r.ready
    in.r.bits.data := ramHelper.readAndHold(readRespAddr, rResp.fire).asUInt

    val pendingWriteRespValid = RegInit(false.B)
    val pendingWriteRespId = Reg(UInt(in.b.bits.id.getWidth.W))
    val hasWriteResp = Wire(Bool())
    val writeRequestCnt = RegInit(0.U(8.W))
    val writeHaveReqCnt = writeRequestCnt =/= 0.U
    val (writeRespValid, writeRespId) = writeResponse((!hasWriteResp || in.b.fire) && writeHaveReqCnt)
    hasWriteResp := writeRespValid || pendingWriteRespValid
    in.b.valid := writeRespValid || pendingWriteRespValid
    in.b.bits := DontCare
    in.b.bits.id := Mux(pendingWriteRespValid, pendingWriteRespId, writeRespId)
    in.b.bits.resp := AXI4Parameters.RESP_OKAY

    when (pendingWriteReqReady && !writeRespValid) {
      writeRequestCnt := writeRequestCnt + 1.U
    }.elsewhen (writeRespValid && !pendingWriteReqReady) {
      writeRequestCnt := writeRequestCnt - 1.U
    }
    when (!pendingWriteRespValid && writeRespValid && !in.b.ready) {
      pendingWriteRespValid := true.B
      pendingWriteRespId := writeRespId
    }.elsewhen (pendingWriteRespValid && !writeRespValid && in.b.ready) {
      pendingWriteRespValid := false.B
    }
  }
}

class SimDramSim3AXIMem(edge: AXI4EdgeParameters, size: BigInt, base: BigInt = 0)(implicit p: Parameters)
    extends LazyModule {
  val node = AXI4MasterNode(List(edge.master))
  val srams = AddressSet.misaligned(base, size).map { addressSet =>
    LazyModule(new AXI4DramSim3RAM(
      address = addressSet,
      beatBytes = edge.bundle.dataBits / 8,
      wcorrupt = edge.slave.requestKeys.contains(AMBACorrupt)))
  }
  val xbar = AXI4Xbar()
  srams.foreach { s => s.node := AXI4Buffer() := AXI4Fragmenter() := xbar }
  xbar := node
  lazy val module = new LazyModuleImp(this) {}
  val io_axi4 = InModuleBody { node.makeIOs() }
}

object SimDramSim3AXIMem {
  def connectMem(dut: CanHaveMasterAXI4MemPort)(implicit p: Parameters): Seq[SimDramSim3AXIMem] = {
    dut.mem_axi4.zip(dut.memAXI4Node.in).map { case (io, (_, edge)) =>
      val mem = LazyModule(new SimDramSim3AXIMem(
        edge,
        base = p(ExtMem).get.master.base,
        size = p(ExtMem).get.master.size))
      Module(mem.module).suggestName("dramSim3Mem")
      mem.io_axi4.head <> io
      mem
    }.toSeq
  }
}
