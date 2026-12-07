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
  val refill_data_valid = WireDefault(false.B)
  val refill_data_set = WireDefault(0.U(indexBits.W))
  val refill_data_banks = WireDefault(0.U.asTypeOf(
    Vec(numBanks, Vec(numWays, Vec(rowsPerBank, UInt(wordBits.W))))))
  val refill_tag_valid = WireDefault(false.B)
  val refill_tag_set = WireDefault(0.U(indexBits.W))
  val refill_tag_way = WireDefault(0.U(log2Ceil(numWays).W))
  val refill_tag_data = WireDefault(0.U.asTypeOf(Vec(numWays, UInt(tagBits.W))))
  val refill_data_way = WireDefault(0.U(log2Ceil(numWays).W))
  val refill_write = refill_data_valid || refill_tag_valid

  // Arrays stay simple:
  // - tag/data are the backing SRAMs
  // - vbArray is the valid-bit array written on allocate/refill
  val tag_array = SyncReadMem(numSets, Vec(numWays, UInt(tagBits.W)))

  // Data array is banked by cache line chunks.
  // One refill collects the whole line in registers first, then all banks are
  // updated together on the final refill beat (one cycle later for SRAM).
  val data_banks = Seq.fill(numBanks)(SyncReadMem(numSets, Vec(numWays, Vec(rowsPerBank, UInt(wordBits.W)))))
  val vb_array = RegInit(0.U((numSets * numWays).W))

  // Main pipe owns the single active demand request.
  // It does TLB lookup, hit/miss classification, and decides whether to
  // respond directly or allocate/wait for a miss backend entry.
  val pipe = Module(new ICachePipe(cacheConfig, nMSHR))

  pipe.io.req <> io.req
  pipe.io.resp <> io.resp
  pipe.io.redirect := io.redirect
  pipe.io.fencei := io.fencei
  pipe.io.vb_array := vb_array
  pipe.io.read_ready := !singlePortedArrays.B || !refill_write
  io.tlb.req <> pipe.io.tlb.req
  pipe.io.tlb.resp := io.tlb.resp

  val tag_read_enable = pipe.io.read_req.valid && (!singlePortedArrays.B || !refill_tag_valid)
  val pipe_tag_read = if (singlePortedArrays) {
    val tag_rw_addr = Mux(refill_tag_valid, refill_tag_set, pipe.io.read_req.set_idx)
    val tag_rw_data = Mux(refill_tag_valid, refill_tag_data,
      0.U.asTypeOf(Vec(numWays, UInt(tagBits.W))))
    tag_array.readWrite(
      tag_rw_addr,
      tag_rw_data,
      UIntToOH(refill_tag_way)(numWays - 1, 0).asBools,
      refill_tag_valid || tag_read_enable,
      refill_tag_valid
    )
  } else {
    tag_array.read(pipe.io.read_req.set_idx, pipe.io.read_req.valid)
  }

  // Latch bank/row selection alongside the synchronous array request.
  val read_bank_idx = ICacheUtils.bankIndex(cacheConfig, pipe.io.read_req.row_idx)
  val read_bank_row_idx = ICacheUtils.bankRowIndex(cacheConfig, pipe.io.read_req.row_idx)
  val read_bank_idx_reg = RegEnable(read_bank_idx, 0.U(bankIdxBits.W), pipe.io.read_req.valid)
  val read_bank_row_idx_reg = RegEnable(read_bank_row_idx, 0.U(bankRowBits.W), pipe.io.read_req.valid)

  val bank_read_data = data_banks.zipWithIndex.map { case (bank_mem, bankIdx) =>
    val bank_read_enable = pipe.io.read_req.valid && read_bank_idx === bankIdx.U(bankIdxBits.W) &&
      (!singlePortedArrays.B || !refill_data_valid)
    if (singlePortedArrays) {
      val bank_rw_addr = Mux(refill_data_valid, refill_data_set, pipe.io.read_req.set_idx)
      val bank_rw_data = Mux(refill_data_valid, refill_data_banks(bankIdx),
        0.U.asTypeOf(Vec(numWays, Vec(rowsPerBank, UInt(wordBits.W)))))
      bank_mem.readWrite(
        bank_rw_addr,
        bank_rw_data,
        UIntToOH(refill_data_way)(numWays - 1, 0).asBools,
        refill_data_valid || bank_read_enable,
        refill_data_valid
      )
    } else {
      bank_mem.read(pipe.io.read_req.set_idx, pipe.io.read_req.valid && read_bank_idx === bankIdx.U(bankIdxBits.W))
    }
  }

  val selected_bank_data = Mux1H(
    (0 until numBanks).map(bankIdx => read_bank_idx_reg === bankIdx.U(bankIdxBits.W)),
    bank_read_data
  )

  val pipe_data_read =
    if (rowsPerBank == 1) {
      VecInit((0 until numWays).map(way => selected_bank_data(way)(0)))
    } else {
      VecInit((0 until numWays).map(way => selected_bank_data(way)(read_bank_row_idx_reg)))
    }
  pipe.io.tag_read_data := pipe_tag_read
  pipe.io.data_read_data := pipe_data_read

  // Miss unit is the backend refill engine.
  // It issues TileLink Get, collects the whole line, updates arrays, then
  // sends a full-line response back to the pipe.
  val miss = Module(new ICacheMissUnit(cacheConfig, nMSHR))

  miss.io.fencei := io.fencei
  miss.io.probe_pblock := pipe.io.miss_probe_pblock
  miss.io.probe_valid := pipe.io.miss_probe_valid
  pipe.io.miss_probe_hit := miss.io.probe_hit
  miss.io.alloc_req <> pipe.io.miss_alloc
  io.mem <> miss.io.mem

  val array_fetch_resp = WireDefault(0.U.asTypeOf(Valid(new ICacheMissResp(cacheConfig))))
  val array_tag_write = WireDefault(0.U.asTypeOf(new ICacheTagWrite(cacheConfig)))
  val array_data_write = WireDefault(0.U.asTypeOf(new ICacheDataWrite(cacheConfig)))
  if (singlePortedArrays) {
    // Stage refill control and payload so they are stable before the SRAM edge.
    array_fetch_resp.valid := RegNext(miss.io.fetch_resp.valid, false.B)
    array_fetch_resp.bits := RegEnable(miss.io.fetch_resp.bits, miss.io.fetch_resp.valid)

    array_tag_write.valid := RegNext(miss.io.tag_write.valid, false.B)
    array_tag_write.set_idx := RegEnable(miss.io.tag_write.set_idx, miss.io.tag_write.valid)
    array_tag_write.tag := RegEnable(miss.io.tag_write.tag, miss.io.tag_write.valid)
    array_tag_write.way := RegEnable(miss.io.tag_write.way, miss.io.tag_write.valid)

    array_data_write.valid := RegNext(miss.io.data_write.valid, false.B)
    array_data_write.set_idx := RegEnable(miss.io.data_write.set_idx, miss.io.data_write.valid)
    array_data_write.data := RegEnable(miss.io.data_write.data, miss.io.data_write.valid)
    array_data_write.way := RegEnable(miss.io.data_write.way, miss.io.data_write.valid)
  } else {
    array_fetch_resp := miss.io.fetch_resp
    array_tag_write := miss.io.tag_write
    array_data_write := miss.io.data_write
  }

  pipe.io.miss_resp := array_fetch_resp
  pipe.io.refill_tag_write := array_tag_write
  pipe.io.refill_data_write := array_data_write

  refill_data_valid := array_data_write.valid
  refill_data_set := array_data_write.set_idx
  refill_tag_valid := array_tag_write.valid
  refill_tag_set := array_tag_write.set_idx
  refill_tag_way := array_tag_write.way
  refill_tag_data := VecInit(Seq.fill(numWays)(array_tag_write.tag))
  refill_data_way := array_data_write.way
  for (bankIdx <- 0 until numBanks) {
    val bank_words = VecInit((0 until rowsPerBank).map { bankRow =>
      array_data_write.data(bankIdx * rowsPerBank + bankRow)
    })
    refill_data_banks(bankIdx) := VecInit(Seq.fill(numWays)(bank_words))
  }

  if (!singlePortedArrays) {
    when(array_data_write.valid) {
      for (bankIdx <- 0 until numBanks) {
        data_banks(bankIdx).write(
          array_data_write.set_idx,
          refill_data_banks(bankIdx),
          UIntToOH(array_data_write.way)(numWays - 1, 0).asBools
        )
      }
    }

    when(array_tag_write.valid) {
      tag_array.write(
        array_tag_write.set_idx,
        refill_tag_data,
        Seq.tabulate(numWays)(w => array_tag_write.way === w.U)
      )
    }
  }

  // On miss allocation we clear the chosen way's valid bit first.
  // When refill completes we set it back, so the line only becomes visible
  // after tag/data are fully installed.
  val vb_after_alloc = WireDefault(vb_array)
  when(pipe.io.alloc_clear_valid) {
    vb_after_alloc := vb_array.bitSet(Cat(pipe.io.alloc_clear_way, pipe.io.alloc_clear_set), false.B)
  }

  val vb_after_refill = WireDefault(vb_after_alloc)
  when(array_tag_write.valid) {
    vb_after_refill := vb_after_alloc.bitSet(Cat(array_tag_write.way, array_tag_write.set_idx), true.B)
  }
  vb_array := Mux(io.fencei, 0.U, vb_after_refill)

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
