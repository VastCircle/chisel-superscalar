package bus.tilelink

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import freechips.rocketchip.tilelink._

import bus.simplebus._
import superscalar.common._
import superscalar.lsu.dcache.NonBlockingDCacheParams

object SSTileLink extends HasSuperScalarCoreParameter {
  private val dcacheParams = NonBlockingDCacheParams()
  val corkSinkIds: Int = TLCacheCorkParams().sinkIds
  val corkSinkBits: Int = math.max(log2Ceil(corkSinkIds), 1)

  val beatBytes: Int = DataBytes
  val beatSize: Int = log2Ceil(beatBytes)
  val maxTransferBytes: Int = dcacheParams.blockBytes
  val maxTransferBeats: Int = maxTransferBytes / beatBytes
  val lineSize: Int = log2Ceil(maxTransferBytes)

  def imemBundleParams(sourceBits: Int): TLBundleParameters = TLBundleParameters(
    addressBits = PAddrBits,
    dataBits = DataBits,
    sourceBits = math.max(sourceBits, 1),
    sinkBits = 1,
    sizeBits = log2Ceil(lineSize + 1),
    echoFields = Nil,
    requestFields = Nil,
    responseFields = Nil,
    hasBCE = false
  )

  def dmemBundleParams(sourceBits: Int): TLBundleParameters = TLBundleParameters(
    addressBits = PAddrBits,
    dataBits = DataBits,
    sourceBits = math.max(sourceBits, 1),
    sinkBits = corkSinkBits,
    sizeBits = log2Ceil(lineSize + 1),
    echoFields = Nil,
    requestFields = Nil,
    responseFields = Nil,
    hasBCE = true
  )

  def uncacheBundleParams(sourceBits: Int): TLBundleParameters = TLBundleParameters(
    addressBits = PAddrBits,
    dataBits = DataBits,
    sourceBits = math.max(sourceBits, 1),
    sinkBits = 1,
    sizeBits = log2Ceil(lineSize + 1),
    echoFields = Nil,
    requestFields = Nil,
    responseFields = Nil,
    hasBCE = false
  )
}

class TileLinkToSimpleBus(sourceBits: Int, idBits: Int = 0)(implicit p: Parameters)
  extends Module
  with HasSuperScalarCoreParameter {
  private val tlParams = SSTileLink.dmemBundleParams(sourceBits)
  private val beatSize = SSTileLink.beatSize.U(tlParams.sizeBits.W)
  private val maxBeats = SSTileLink.maxTransferBeats
  private val beatCountBits = log2Ceil(maxBeats + 1)

  require(idBits == 0 || idBits >= sourceBits, s"SimpleBus idBits($idBits) must cover TL sourceBits($sourceBits)")

  val io = IO(new Bundle {
    val in = Flipped(new TLBundle(tlParams))
    val out = new SimpleBusUC(idBits = idBits)
  })

  val sIdle :: sSendC :: sWaitGrantResp :: sSendGrant :: sWaitGrantAck :: sWaitReleaseAck :: sWaitProbeWriteResp :: Nil = Enum(7)
  val state = RegInit(sIdle)

  val heldSize = Reg(UInt(tlParams.sizeBits.W))
  val heldSource = Reg(UInt(tlParams.sourceBits.W))
  val heldAddress = Reg(UInt(tlParams.addressBits.W))
  val heldRelease = RegInit(false.B)
  val heldCData = RegInit(false.B)
  val cBeatIdx = RegInit(0.U(log2Ceil(maxBeats).W))

  private def beatsForSize(size: UInt): UInt = {
    Mux(size <= beatSize, 1.U(beatCountBits.W), (1.U(beatCountBits.W) << (size - beatSize)))
  }

  private def simpleBusBeatSize(size: UInt): UInt = Mux(size > beatSize, beatSize, size)

  val tl_b_bits = WireDefault(0.U.asTypeOf(new TLBundleB(tlParams)))
  val tl_d_bits = WireDefault(0.U.asTypeOf(new TLBundleD(tlParams)))
  val sb_req_bits = WireDefault(0.U.asTypeOf(new SimpleBusReqBundle(addrBits = PAddrBits, idBits = idBits)))

  io.in.a.ready := false.B
  io.in.b.valid := false.B
  io.in.b.bits := tl_b_bits
  io.in.c.ready := false.B
  io.in.d.valid := false.B
  io.in.d.bits := tl_d_bits
  io.in.e.ready := false.B

  io.out.req.valid := false.B
  io.out.req.bits := sb_req_bits
  io.out.resp.ready := false.B

  tl_d_bits.param := 0.U
  tl_d_bits.sink := 0.U
  tl_d_bits.denied := false.B
  tl_d_bits.corrupt := false.B

  val aIsAcquireBlock = io.in.a.bits.opcode === TLMessages.AcquireBlock
  val aIsAcquirePerm = io.in.a.bits.opcode === TLMessages.AcquirePerm
  val aSupported = aIsAcquireBlock || aIsAcquirePerm

  val aTotalBeats = beatsForSize(io.in.a.bits.size)
  val aLastBeat = aTotalBeats === 1.U

  val cIsReleaseData = io.in.c.bits.opcode === TLMessages.ReleaseData
  val cIsProbeAckData = io.in.c.bits.opcode === TLMessages.ProbeAckData
  val cIsProbeAck = io.in.c.bits.opcode === TLMessages.ProbeAck
  val cSupported = cIsReleaseData || cIsProbeAckData || cIsProbeAck
  val cHasData = cIsReleaseData || cIsProbeAckData

  val heldCTotalBeats = beatsForSize(heldSize)
  val heldCLastBeat = cBeatIdx === (heldCTotalBeats - 1.U)

  switch (state) {
    is (sIdle) {
      when (io.in.c.valid) {
        assert(cSupported, "TileLinkToSimpleBus only supports ReleaseData/ProbeAck/ProbeAckData on C")
      }

      when (io.in.a.valid && !io.in.c.valid) {
        assert(aSupported, "TileLinkToSimpleBus only supports AcquireBlock/AcquirePerm on A")
      }

      when (io.in.c.valid) {
        when (cHasData) {
          io.out.req.valid := true.B
          io.in.c.ready := io.out.req.ready
          sb_req_bits.addr := io.in.c.bits.address
          sb_req_bits.size := simpleBusBeatSize(io.in.c.bits.size)
          sb_req_bits.cmd := Mux(beatsForSize(io.in.c.bits.size) === 1.U, SimpleBusCmd.write, SimpleBusCmd.writeBurst)
          sb_req_bits.wmask := Fill(SSTileLink.beatBytes, 1.U(1.W))
          sb_req_bits.wdata := io.in.c.bits.data
          sb_req_bits.id.foreach(_ := io.in.c.bits.source)
        } .otherwise {
          io.in.c.ready := true.B
        }

        when (io.in.c.fire) {
          heldSize := io.in.c.bits.size
          heldSource := io.in.c.bits.source
          heldAddress := io.in.c.bits.address
          heldRelease := cIsReleaseData
          heldCData := cHasData
          cBeatIdx := 1.U

          when (!cHasData) {
            state := sIdle
          } .elsewhen (beatsForSize(io.in.c.bits.size) === 1.U) {
            state := Mux(cIsReleaseData, sWaitReleaseAck, sWaitProbeWriteResp)
          } .otherwise {
            state := sSendC
          }
        }
      } .elsewhen (io.in.a.valid) {
        when (aIsAcquireBlock) {
          io.out.req.valid := true.B
          io.in.a.ready := io.out.req.ready
          sb_req_bits.addr := io.in.a.bits.address
          sb_req_bits.size := simpleBusBeatSize(io.in.a.bits.size)
          sb_req_bits.cmd := Mux(aLastBeat, SimpleBusCmd.read, SimpleBusCmd.readBurst)
          sb_req_bits.id.foreach(_ := io.in.a.bits.source)
        } .otherwise {
          io.in.a.ready := true.B
        }

        when (io.in.a.fire) {
          heldSize := io.in.a.bits.size
          heldSource := io.in.a.bits.source
          heldAddress := io.in.a.bits.address
          state := Mux(aIsAcquireBlock, sWaitGrantResp, sSendGrant)
        }
      }
    }

    is (sSendC) {
      when (io.in.c.valid) {
        assert(cSupported, "TileLink C burst changed to unsupported opcode")
        assert(io.in.c.bits.address === heldAddress, "TileLink multibeat C address changed")
        assert(io.in.c.bits.source === heldSource, "TileLink multibeat C source changed")
        assert(io.in.c.bits.size === heldSize, "TileLink multibeat C size changed")
      }

      io.out.req.valid := io.in.c.valid
      io.in.c.ready := io.out.req.ready
      sb_req_bits.addr := heldAddress
      sb_req_bits.size := simpleBusBeatSize(heldSize)
      sb_req_bits.cmd := Mux(heldCLastBeat, SimpleBusCmd.writeLast, SimpleBusCmd.writeBurst)
      sb_req_bits.wmask := Fill(SSTileLink.beatBytes, 1.U(1.W))
      sb_req_bits.wdata := io.in.c.bits.data
      sb_req_bits.id.foreach(_ := heldSource)

      when (io.in.c.fire) {
        when (heldCLastBeat) {
          cBeatIdx := 0.U
          state := Mux(heldRelease, sWaitReleaseAck, sWaitProbeWriteResp)
        } .otherwise {
          cBeatIdx := cBeatIdx + 1.U
        }
      }
    }

    is (sWaitGrantResp) {
      io.in.d.valid := io.out.resp.valid
      tl_d_bits.opcode := TLMessages.GrantData
      tl_d_bits.param := TLPermissions.toT
      tl_d_bits.size := heldSize
      tl_d_bits.source := heldSource
      tl_d_bits.data := io.out.resp.bits.rdata
      io.out.resp.ready := io.in.d.ready

      when (io.out.resp.fire) {
        io.out.resp.bits.id.foreach { id =>
          assert(id === heldSource, "SimpleBus read response id mismatch")
        }
        when (io.out.resp.bits.isReadLast) {
          state := sWaitGrantAck
        }
      }
    }

    is (sSendGrant) {
      io.in.d.valid := true.B
      tl_d_bits.opcode := TLMessages.Grant
      tl_d_bits.param := TLPermissions.toT
      tl_d_bits.size := heldSize
      tl_d_bits.source := heldSource
      tl_d_bits.data := 0.U

      when (io.in.d.fire) {
        state := sWaitGrantAck
      }
    }

    is (sWaitGrantAck) {
      io.in.e.ready := true.B

      when (io.in.e.fire) {
        assert(io.in.e.bits.sink === 0.U, "TileLinkToSimpleBus only supports sink 0")
        state := sIdle
      }
    }

    is (sWaitReleaseAck) {
      io.in.d.valid := io.out.resp.valid
      tl_d_bits.opcode := TLMessages.ReleaseAck
      tl_d_bits.size := heldSize
      tl_d_bits.source := heldSource
      tl_d_bits.data := 0.U
      io.out.resp.ready := io.in.d.ready

      when (io.out.resp.fire) {
        io.out.resp.bits.id.foreach { id =>
          assert(id === heldSource, "SimpleBus write response id mismatch")
        }
        state := sIdle
      }
    }

    is (sWaitProbeWriteResp) {
      io.out.resp.ready := true.B

      when (io.out.resp.fire) {
        state := sIdle
      }
    }
  }
}
