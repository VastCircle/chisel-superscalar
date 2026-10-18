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
  // Keep the historical register-oriented path available for comparison.
  // The SRAM configuration uses one physical read/write operation per array.
  private val singlePortedArrays = ssParams.storageType.isSram
  val refillDataValid = WireDefault(false.B)
  val refillDataSet = WireDefault(0.U(indexBits.W))
  val refillDataBanks = WireDefault(0.U.asTypeOf(
    Vec(numBanks, Vec(numWays, Vec(rowsPerBank, UInt(wordBits.W))))))
  val refillTagValid = WireDefault(false.B)
  val refillTagSet = WireDefault(0.U(indexBits.W))
  val refillTagWay = WireDefault(0.U(log2Ceil(numWays).W))
  val refillTagData = WireDefault(0.U.asTypeOf(Vec(numWays, UInt(tagBits.W))))
  val refillDataWay = WireDefault(0.U(log2Ceil(numWays).W))
  val refillWrite = refillDataValid || refillTagValid

  // Arrays stay simple:
  // - tag/data are the backing SRAMs
  // - vbArray is the valid-bit array written on allocate/refill
  val tagArray = SyncReadMem(numSets, Vec(numWays, UInt(tagBits.W)))
  // Data array is banked by cache line chunks.
  // One refill collects the whole line in registers first, then all banks are
  // updated together on the final refill beat (one cycle later for SRAM).
  val dataBanks = Seq.fill(numBanks)(SyncReadMem(numSets, Vec(numWays, Vec(rowsPerBank, UInt(wordBits.W)))))
  val vbArray = RegInit(0.U((numSets * numWays).W))

  // Main pipe owns the single active demand request.
  // It does TLB lookup, hit/miss classification, and decides whether to
  // respond directly or allocate/wait for a miss backend entry.
  val pipe = Module(new ICachePipe(cacheConfig, nMSHR))
  pipe.io.req <> io.req
  pipe.io.resp <> io.resp
  pipe.io.redirect := io.redirect
  pipe.io.fencei := io.fencei
  pipe.io.vbArray := vbArray
  pipe.io.readReady := !singlePortedArrays.B || !refillWrite
  io.tlb.req <> pipe.io.tlb.req
  pipe.io.tlb.resp := io.tlb.resp

  val tagReadEnable = pipe.io.readReq.valid && (!singlePortedArrays.B || !refillTagValid)
  val pipeTagRead = if (singlePortedArrays) {
    val tagRwAddr = Mux(refillTagValid, refillTagSet, pipe.io.readReq.setIdx)
    val tagRwData = Mux(refillTagValid, refillTagData,
      0.U.asTypeOf(Vec(numWays, UInt(tagBits.W))))
    tagArray.readWrite(
      tagRwAddr,
      tagRwData,
      UIntToOH(refillTagWay)(numWays - 1, 0).asBools,
      refillTagValid || tagReadEnable,
      refillTagValid
    )
  } else {
    tagArray.read(pipe.io.readReq.setIdx, pipe.io.readReq.valid)
  }
  val readBankIdx = ICacheUtils.bankIndex(cacheConfig, pipe.io.readReq.rowIdx)
  val readBankRowIdx = ICacheUtils.bankRowIndex(cacheConfig, pipe.io.readReq.rowIdx)
  val readBankIdxReg = RegEnable(readBankIdx, 0.U(bankIdxBits.W), pipe.io.readReq.valid)
  val readBankRowIdxReg = RegEnable(readBankRowIdx, 0.U(bankRowBits.W), pipe.io.readReq.valid)
  val bankReadData = dataBanks.zipWithIndex.map { case (bankMem, bankIdx) =>
    val bankReadEnable = pipe.io.readReq.valid && readBankIdx === bankIdx.U(bankIdxBits.W) &&
      (!singlePortedArrays.B || !refillDataValid)
    if (singlePortedArrays) {
      val bankRwAddr = Mux(refillDataValid, refillDataSet, pipe.io.readReq.setIdx)
      val bankRwData = Mux(refillDataValid, refillDataBanks(bankIdx),
        0.U.asTypeOf(Vec(numWays, Vec(rowsPerBank, UInt(wordBits.W)))))
      bankMem.readWrite(
        bankRwAddr,
        bankRwData,
        UIntToOH(refillDataWay)(numWays - 1, 0).asBools,
        refillDataValid || bankReadEnable,
        refillDataValid
      )
    } else {
      bankMem.read(pipe.io.readReq.setIdx, pipe.io.readReq.valid && readBankIdx === bankIdx.U(bankIdxBits.W))
    }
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
  miss.io.fencei := io.fencei
  miss.io.probePblock := pipe.io.missProbePblock
  miss.io.probeValid := pipe.io.missProbeValid
  pipe.io.missProbeHit := miss.io.probeHit
  miss.io.allocReq <> pipe.io.missAlloc
  io.mem <> miss.io.mem

  val arrayFetchResp = WireDefault(0.U.asTypeOf(Valid(new ICacheMissResp(cacheConfig))))
  val arrayTagWrite = WireDefault(0.U.asTypeOf(new ICacheTagWrite(cacheConfig)))
  val arrayDataWrite = WireDefault(0.U.asTypeOf(new ICacheDataWrite(cacheConfig)))
  if (singlePortedArrays) {
    // Stage refill control and payload so they are stable before the SRAM edge.
    arrayFetchResp.valid := RegNext(miss.io.fetchResp.valid, false.B)
    arrayFetchResp.bits := RegEnable(miss.io.fetchResp.bits, miss.io.fetchResp.valid)

    arrayTagWrite.valid := RegNext(miss.io.tagWrite.valid, false.B)
    arrayTagWrite.setIdx := RegEnable(miss.io.tagWrite.setIdx, miss.io.tagWrite.valid)
    arrayTagWrite.tag := RegEnable(miss.io.tagWrite.tag, miss.io.tagWrite.valid)
    arrayTagWrite.way := RegEnable(miss.io.tagWrite.way, miss.io.tagWrite.valid)

    arrayDataWrite.valid := RegNext(miss.io.dataWrite.valid, false.B)
    arrayDataWrite.setIdx := RegEnable(miss.io.dataWrite.setIdx, miss.io.dataWrite.valid)
    arrayDataWrite.data := RegEnable(miss.io.dataWrite.data, miss.io.dataWrite.valid)
    arrayDataWrite.way := RegEnable(miss.io.dataWrite.way, miss.io.dataWrite.valid)
  } else {
    arrayFetchResp := miss.io.fetchResp
    arrayTagWrite := miss.io.tagWrite
    arrayDataWrite := miss.io.dataWrite
  }

  pipe.io.missResp := arrayFetchResp
  pipe.io.refillTagWrite := arrayTagWrite
  pipe.io.refillDataWrite := arrayDataWrite

  refillDataValid := arrayDataWrite.valid
  refillDataSet := arrayDataWrite.setIdx
  refillTagValid := arrayTagWrite.valid
  refillTagSet := arrayTagWrite.setIdx
  refillTagWay := arrayTagWrite.way
  refillTagData := VecInit(Seq.fill(numWays)(arrayTagWrite.tag))
  refillDataWay := arrayDataWrite.way
  for (bankIdx <- 0 until numBanks) {
    val bankWords = VecInit((0 until rowsPerBank).map { bankRow =>
      arrayDataWrite.data(bankIdx * rowsPerBank + bankRow)
    })
    refillDataBanks(bankIdx) := VecInit(Seq.fill(numWays)(bankWords))
  }

  if (!singlePortedArrays) {
    when(arrayDataWrite.valid) {
      for (bankIdx <- 0 until numBanks) {
        dataBanks(bankIdx).write(
          arrayDataWrite.setIdx,
          refillDataBanks(bankIdx),
          UIntToOH(arrayDataWrite.way)(numWays - 1, 0).asBools
        )
      }
    }

    when(arrayTagWrite.valid) {
      tagArray.write(
        arrayTagWrite.setIdx,
        refillTagData,
        Seq.tabulate(numWays)(w => arrayTagWrite.way === w.U)
      )
    }
  }

  // On miss allocation we clear the chosen way's valid bit first.
  // When refill completes we set it back, so the line only becomes visible
  // after tag/data are fully installed.
  val vbAfterAlloc = WireDefault(vbArray)
  when(pipe.io.allocClearValid) {
    vbAfterAlloc := vbArray.bitSet(Cat(pipe.io.allocClearWay, pipe.io.allocClearSet), false.B)
  }
  val vbAfterRefill = WireDefault(vbAfterAlloc)
  when(arrayTagWrite.valid) {
    vbAfterRefill := vbAfterAlloc.bitSet(Cat(arrayTagWrite.way, arrayTagWrite.setIdx), true.B)
  }
  vbArray := Mux(io.fencei, 0.U, vbAfterRefill)

  io.perf.acquire := miss.io.mem.a.fire
  io.idle := !pipe.io.req.valid && !pipe.io.resp.valid && !miss.io.busy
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
