package superscalar.frontend.icache

import bus.tilelink.SSTileLink
import chisel3._
import chisel3.util._
import freechips.rocketchip.tilelink._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.frontend._
import superscalar.mmu._

class ICache(cacheConfig: ICacheConfig = ICacheConfig())(implicit p: Parameters) extends SSModule {
  val io = IO(new Bundle {
    val req = Flipped(Decoupled(new ICacheFetchReq))
    val resp = Decoupled(new ICacheFetchResp(cacheConfig))
    val redirect = Input(Bool())
    val fencei = Input(Bool())
    val tlb = new ITLBReq
    val perf = Output(new Bundle {
      val acquire = Bool()
    })
    val mem = new TLBundle(SSTileLink.imemBundleParams(cacheConfig.sourceBits))
    val idle = Output(Bool())
  })

  import cacheConfig._

  val nMSHR = nMSHRs

  // Arrays stay simple:
  // - tag/data are the backing SRAMs
  // - vbArray is the valid-bit array written on allocate/refill
  val tagArray = SyncReadMem(numSets, Vec(numWays, UInt(tagBits.W)))
  // Data array is banked by cache line chunks.
  // One refill collects the whole line in registers first, then all banks are
  // updated together in the last refill beat.
  val dataBanks = Seq.fill(numBanks)(SyncReadMem(numSets, Vec(numWays, Vec(rowsPerBank, UInt(wordBits.W)))))
  val vbArray = RegInit(0.U((numSets * numWays).W))

  val mshrFile = Module(new ICacheMSHRFile(cacheConfig, nMSHR))

  // Main pipe owns the single active demand request.
  // It does TLB lookup, hit/miss classification, and decides whether to
  // respond directly or allocate/wait for a miss backend entry.
  val pipe = Module(new ICachePipe(cacheConfig, nMSHR))
  pipe.io.req <> io.req
  pipe.io.resp <> io.resp
  pipe.io.redirect := io.redirect
  pipe.io.vbArray := vbArray
  pipe.io.mshrs := mshrFile.io.mshrs
  io.tlb.req <> pipe.io.tlb.req
  pipe.io.tlb.resp := io.tlb.resp

  val pipeTagRead = tagArray.read(pipe.io.readReq.setIdx, pipe.io.readReq.valid)
  val readBankIdx = ICacheUtils.bankIndex(cacheConfig, pipe.io.readReq.rowIdx)
  val readBankRowIdx = ICacheUtils.bankRowIndex(cacheConfig, pipe.io.readReq.rowIdx)
  val readBankIdxReg = RegEnable(readBankIdx, 0.U(bankIdxBits.W), pipe.io.readReq.valid)
  val readBankRowIdxReg = RegEnable(readBankRowIdx, 0.U(bankRowBits.W), pipe.io.readReq.valid)
  val bankReadData = dataBanks.zipWithIndex.map { case (bankMem, bankIdx) =>
    bankMem.read(pipe.io.readReq.setIdx, pipe.io.readReq.valid && readBankIdx === bankIdx.U(bankIdxBits.W))
  }
  val selectedBankData = Mux1H(
    (0 until numBanks).map(bankIdx => readBankIdxReg === bankIdx.U(bankIdxBits.W)),
    bankReadData
  )
  val pipeDataRead =
    if (rowsPerBank == 1) {
      VecInit((0 until numWays).map(way => selectedBankData(way)(0)))
    } else {
      VecInit((0 until numWays).map(way => selectedBankData(way)(readBankRowIdxReg)))
    }
  pipe.io.tagReadData := pipeTagRead
  pipe.io.dataReadData := pipeDataRead

  // Miss unit is the backend refill engine.
  // It issues TileLink Get, collects the whole line, updates arrays, then
  // sends a full-line response back to the pipe.
  val miss = Module(new ICacheMissUnit(cacheConfig, nMSHR))
  miss.io.mshrs := mshrFile.io.mshrs
  pipe.io.missResp := miss.io.fetchResp
  io.mem <> miss.io.mem

  mshrFile.io.mainWrite := pipe.io.mshrWrite
  mshrFile.io.missWrite := miss.io.mshrWrite

  when(miss.io.dataWrite.valid) {
    for (bankIdx <- 0 until numBanks) {
      val bankWords = VecInit((0 until rowsPerBank).map(bankRow => miss.io.dataWrite.data(bankIdx * rowsPerBank + bankRow)))
      dataBanks(bankIdx).write(
        miss.io.dataWrite.setIdx,
        VecInit(Seq.fill(numWays)(bankWords)),
        UIntToOH(miss.io.dataWrite.way)(numWays - 1, 0).asBools
      )
    }
  }

  when(miss.io.tagWrite.valid) {
    tagArray.write(
      miss.io.tagWrite.setIdx,
      VecInit(Seq.fill(numWays)(miss.io.tagWrite.tag)),
      Seq.tabulate(numWays)(w => miss.io.tagWrite.way === w.U)
    )
  }

  // On miss allocation we clear the chosen way's valid bit first.
  // When refill completes we set it back, so the line only becomes visible
  // after tag/data are fully installed.
  val vbAfterAlloc = WireDefault(vbArray)
  when(pipe.io.allocClearValid) {
    vbAfterAlloc := vbArray.bitSet(Cat(pipe.io.allocClearWay, pipe.io.allocClearSet), false.B)
  }
  val vbAfterRefill = WireDefault(vbAfterAlloc)
  when(miss.io.refillSetValid) {
    vbAfterRefill := vbAfterAlloc.bitSet(Cat(miss.io.refillSetWay, miss.io.refillSetSet), true.B)
  }
  vbArray := Mux(io.fencei, 0.U, vbAfterRefill)

  io.perf.acquire := miss.io.mem.a.fire
  io.idle := !pipe.io.req.valid && !pipe.io.resp.valid && !mshrFile.io.mshrs.map(_.valid).reduce(_ || _)
}

class ICacheWrapper(cacheConfig: ICacheConfig = ICacheConfig())(implicit p: Parameters) extends SSModule {
  val io = IO(new Bundle {
    val req = Flipped(Decoupled(new ICacheFetchReq))
    val resp = Decoupled(new ICacheFetchResp(cacheConfig))
    val mem = new TLBundle(SSTileLink.imemBundleParams(cacheConfig.sourceBits))
    val tlb = new ITLBReq
    val redirect = Input(Bool())
    val fencei = Input(Bool())
    val idle = Output(Bool())
  })

  val cache = Module(new ICache(cacheConfig))
  cache.io.req <> io.req
  cache.io.resp <> io.resp
  cache.io.mem <> io.mem
  cache.io.tlb <> io.tlb
  cache.io.redirect := io.redirect
  cache.io.fencei := io.fencei
  io.idle := cache.io.idle
}
