package bus.tilelink

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import difftest.common.DifftestMem
import freechips.rocketchip.diplomacy._
import freechips.rocketchip.regmapper.RegField
import freechips.rocketchip.resources.SimpleDevice
import freechips.rocketchip.tilelink._
import superscalar.common._
import superscalar.frontend.icache._
import superscalar.system.SimPrintIO

class TLDifftestRAM(
  address: AddressSet,
  memByte: BigInt,
  executable: Boolean = true
)(implicit p: Parameters) extends LazyModule with HasSuperScalarCoreParameter {
  private val beatBytes = SSTileLink.beatBytes
  private val maxTransfer = SSTileLink.maxTransferBytes

  val node = TLManagerNode(Seq(TLSlavePortParameters.v1(
    Seq(TLSlaveParameters.v1(
      address = Seq(address),
      regionType = RegionType.UNCACHED,
      executable = executable,
      supportsGet = TransferSizes(1, maxTransfer),
      supportsPutFull = TransferSizes(1, maxTransfer),
      supportsPutPartial = TransferSizes(1, maxTransfer),
      fifoId = Some(0)
    )),
    beatBytes = beatBytes,
    minLatency = 1
  )))

  lazy val module = new Impl
  class Impl extends LazyModuleImp(this) {
    private val (in, edge) = node.in(0)
    private val mem = DifftestMem(memByte, beatBytes)

    private val lgBeatBytes = log2Ceil(beatBytes)
    private val maxBeats = SSTileLink.maxTransferBeats
    private val beatCountBits = log2Ceil(maxBeats + 1)

    private def beatsForSize(size: UInt): UInt = {
      val beatLg = lgBeatBytes.U(size.getWidth.W)
      Mux(size <= beatLg, 1.U(beatCountBits.W), (1.U(beatCountBits.W) << (size - beatLg)))
    }

    private def index(addr: UInt): UInt = addr(log2Ceil(memByte) - 1, lgBeatBytes)

    val sIdle :: sWriteData :: sWriteResp :: sReadResp :: Nil = Enum(4)
    val state = RegInit(sIdle)

    val reqAddress = Reg(UInt(PAddrBits.W))
    val reqSize = Reg(UInt(in.a.bits.size.getWidth.W))
    val reqSource = Reg(UInt(in.a.bits.source.getWidth.W))
    val writeBeatIdx = RegInit(0.U(log2Ceil(maxBeats).W))
    val readBeatIdx = RegInit(0.U(log2Ceil(maxBeats).W))

    val aIsGet = in.a.bits.opcode === TLMessages.Get
    val aIsPut = in.a.bits.opcode === TLMessages.PutFullData || in.a.bits.opcode === TLMessages.PutPartialData
    val (_, aLast, _) = edge.firstlast(in.a)

    val writeAddr = Mux(state === sIdle, in.a.bits.address, reqAddress + (writeBeatIdx << lgBeatBytes))
    when (in.a.fire && aIsPut) {
      mem.write(index(writeAddr), in.a.bits.data.asTypeOf(Vec(beatBytes, UInt(8.W))), in.a.bits.mask.asBools)
    }

    val issueRead = WireDefault(false.B)
    val readReqBeatIdx = WireDefault(0.U(log2Ceil(maxBeats).W))
    readReqBeatIdx := Mux(state === sIdle, 0.U, readBeatIdx + 1.U)
    val readReqAddr = Mux(state === sIdle, in.a.bits.address, reqAddress + (readReqBeatIdx << lgBeatBytes))
    val rdata = mem.readAndHold(index(readReqAddr), issueRead).asUInt
    val readDataNow = RegNext(issueRead, false.B)
    val readHoldValid = RegInit(false.B)

    val readLast = readBeatIdx === (beatsForSize(reqSize) - 1.U)

    in.a.ready := false.B
    in.d.valid := false.B
    in.d.bits := 0.U.asTypeOf(in.d.bits)
    in.b.valid := false.B
    in.c.ready := false.B
    in.e.ready := false.B

    switch(state) {
      is(sIdle) {
        when (in.a.valid) {
          assert(aIsGet || aIsPut, "TLDifftestRAM only supports Get/PutFullData/PutPartialData")
        }

        in.a.ready := aIsGet || aIsPut
        issueRead := in.a.fire && aIsGet

        when (in.a.fire) {
          reqAddress := in.a.bits.address
          reqSize := in.a.bits.size
          reqSource := in.a.bits.source
          writeBeatIdx := 1.U
          readBeatIdx := 0.U
          state := Mux(aIsGet, sReadResp, Mux(aLast, sWriteResp, sWriteData))
        }
      }

      is(sWriteData) {
        when (in.a.valid) {
          assert(aIsPut, "TLDifftestRAM write burst changed opcode")
          assert(in.a.bits.address === reqAddress, "TLDifftestRAM write burst address changed")
          assert(in.a.bits.source === reqSource, "TLDifftestRAM write burst source changed")
          assert(in.a.bits.size === reqSize, "TLDifftestRAM write burst size changed")
        }

        in.a.ready := true.B

        when (in.a.fire) {
          when (aLast) {
            state := sWriteResp
            writeBeatIdx := 0.U
          }.otherwise {
            writeBeatIdx := writeBeatIdx + 1.U
          }
        }
      }

      is(sWriteResp) {
        in.d.valid := true.B
        in.d.bits := edge.AccessAck(reqSource, reqSize)

        when (in.d.fire) {
          state := sIdle
        }
      }

      is(sReadResp) {
        in.d.valid := readHoldValid || readDataNow
        in.d.bits := edge.AccessAck(reqSource, reqSize, rdata)

        issueRead := in.d.fire && !readLast

        when (readDataNow && !in.d.ready) {
          readHoldValid := true.B
        }.elsewhen (readHoldValid && in.d.fire) {
          readHoldValid := false.B
        }

        when (in.d.fire) {
          when (readLast) {
            state := sIdle
            readBeatIdx := 0.U
          }.otherwise {
            readBeatIdx := readBeatIdx + 1.U
          }
        }
      }
    }

    when (state =/= sReadResp) {
      readHoldValid := false.B
    }
  }
}

class TLDifftestSimPrint(address: BigInt = 0x10000000L)(implicit p: Parameters)
  extends LazyModule
  with HasSuperScalarCoreParameter {
  private val beatBytes = SSTileLink.beatBytes

  val device = new SimpleDevice("sim-print", Seq("superscalar,sim-print0"))
  val node = TLRegisterNode(
    address = Seq(AddressSet(address, 0xfff)),
    device = device,
    deviceKey = "reg/control",
    beatBytes = beatBytes
  )

  lazy val module = new Impl
  class Impl extends LazyModuleImp(this) {
    val outValid = IO(Output(Bool()))
    val outCh = IO(Output(UInt(8.W)))

    val outValidReg = RegInit(false.B)
    val outChReg = RegInit(0.U(8.W))
    val txWrite = Wire(Decoupled(UInt(8.W)))

    txWrite.ready := true.B

    when (txWrite.fire) {
      outValidReg := true.B
      outChReg := txWrite.bits
    }.otherwise {
      outValidReg := false.B
    }

    outValid := outValidReg
    outCh := outChReg

    node.regmap(
      0x00 -> Seq(RegField.w(8, txWrite))
    )
  }
}

class SuperscalarTLBusFabric(memByte: BigInt = 2L * 1024 * 1024 * 1024)(implicit p: Parameters)
  extends LazyModule
  with HasSSCoreParams {
  private val memBase = BigInt("80000000", 16)
  private val memAddress = AddressSet(memBase, memByte - 1)
  private val icacheConfig = ICacheConfig(nMSHRs = ssParams.icacheMSHRs)

  private val imemClient = LazyModule(new TLMasterBundleBridge(TLMasterPortParameters.v1(
    clients = Seq(TLMasterParameters.v2(
      name = "Superscalar ICache",
      // ICacheMissUnit uses the MSHR index as TL source, so the sourceId
      // range must cover the configured number of MSHRs.
      sourceId = IdRange(0, icacheConfig.nMSHRs),
      requestFifo = true,
      emits = TLMasterToSlaveTransferSizes(
        get = TransferSizes(1, SSTileLink.maxTransferBytes)
      )
    ))
  )))

  private val dmemClient = LazyModule(new TLMasterBundleBridge(TLMasterPortParameters.v1(
    clients = Seq(TLMasterParameters.v1(
      name = "Superscalar DCache",
      sourceId = IdRange(0, 1 << ssParams.idBits),
      supportsProbe = TransferSizes(SSTileLink.maxTransferBytes, SSTileLink.maxTransferBytes)
    )),
    minLatency = 1
  )))

  private val dcacheCork = LazyModule(new TLCacheCork())
  private val uncacheClient = LazyModule(new TLMasterBundleBridge(TLMasterPortParameters.v1(
    clients = Seq(TLMasterParameters.v2(
      name = "Superscalar Uncache",
      sourceId = IdRange(0, 1),
      requestFifo = true,
      emits = TLMasterToSlaveTransferSizes(
        get = TransferSizes(1, SSTileLink.beatBytes),
        putPartial = TransferSizes(1, SSTileLink.beatBytes)
      )
    )),
    minLatency = 1
  )))
  private val ptwClient = LazyModule(new TLMasterBundleBridge(TLMasterPortParameters.v1(
    clients = Seq(TLMasterParameters.v2(
      name = "Superscalar PTW",
      sourceId = IdRange(0, 1),
      requestFifo = true,
      emits = TLMasterToSlaveTransferSizes(
        get = TransferSizes(SSTileLink.beatBytes, SSTileLink.beatBytes)
      )
    )),
    minLatency = 1
  )))
  private val xbar = LazyModule(new TLXbar)
  private val mem = LazyModule(new TLDifftestRAM(memAddress, memByte))
  private val simPrint = LazyModule(new TLDifftestSimPrint)

  xbar.node := imemClient.node
  xbar.node := dcacheCork.node := dmemClient.node
  xbar.node := uncacheClient.node
  xbar.node := ptwClient.node
  mem.node := xbar.node
  simPrint.node := xbar.node

  lazy val module = new Impl
  class Impl extends LazyModuleImp(this) {
    val io = IO(new Bundle {
      val imem = chiselTypeOf(imemClient.module.io.tl)
      val dmem = chiselTypeOf(dmemClient.module.io.tl)
      val uncacheMem = chiselTypeOf(uncacheClient.module.io.tl)
      val ptwMem = chiselTypeOf(ptwClient.module.io.tl)
      val simPrint = Output(new SimPrintIO)
    })

    io.imem <> imemClient.module.io.tl
    io.dmem <> dmemClient.module.io.tl
    io.uncacheMem <> uncacheClient.module.io.tl
    io.ptwMem <> ptwClient.module.io.tl
    io.simPrint.valid := simPrint.module.outValid
    io.simPrint.ch := simPrint.module.outCh
  }
}
