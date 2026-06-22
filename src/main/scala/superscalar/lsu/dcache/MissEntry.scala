package superscalar.lsu.dcache

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import bus.tilelink.SSTileLink
import superscalar.common._
import superscalar.backend._
import superscalar.backend.BackendParams

/**
 * MissEntry State Machine
 * 
 * 状态转移：
 * s_invalid -> s_send_acquire -> s_wait_grant -> s_send_grantack ->
 * s_wait_l2hint -> s_send_refill_req -> s_wait_refill_resp -> s_invalid
 */
object MissEntryState extends ChiselEnum {
  val s_invalid, s_send_acquire, s_wait_grant, s_send_grantack,
      s_wait_l2hint, s_send_refill_req, s_wait_refill_resp = Value
}

class DcacheMissReq(params: NonBlockingDCacheParams)(implicit p: Parameters) extends SSBundle {
      val paddr = UInt(PAddrBits.W)
      val vaddr = UInt(ssParams.vaddrBitsExtended.W)
      val cmd = UInt(3.W)  // 0: load, 1: store, 2: amo
      val is_load = Bool()
      val is_store = Bool()
      val pipe_id = UInt(log2Ceil(params.nLoadPipes).W)  // Load pipe ID
      val store_data = UInt((params.blockBytes * 8).W)
      val store_mask = UInt(params.blockBytes.W)
      val store_id = UInt(log2Ceil(BackendParams().sbufferSize).W)
}

/**
 * MissEntry - 独立的 MSHR 条目模块
 * 
 * 1. 管理自己的状态转移
 * 2. 处理 Primary/Secondary Miss
 * 3. 与 L2 交互（Acquire/Grant/GrantAck）
 * 4. 向 MainPipe 发送 Refill 请求
 * 5. 支持数据前递
 */
class MissEntry(params: NonBlockingDCacheParams)(implicit p: Parameters) extends SSModule {
  val io = IO(new Bundle {
    // 分配接口
    val primary_valid = Input(Bool())  // Primary Miss 分配请求
    val primary_ready = Output(Bool()) // 是否可以接受新的 Primary Miss
    val primary_bits = Input(new DcacheMissReq(params))
    
    // Secondary Miss 合并接口
    val secondary_valid = Input(Bool())
    val secondary_ready = Output(Bool())
    val secondary_load_ready = Output(Bool())
    val secondary_store_ready = Output(Bool())
    val secondary_bits = Input(new DcacheMissReq(params))
    
    // 地址查询接口（用于外部匹配检查）
    val req_addr = Output(Valid(UInt(PAddrBits.W)))
    val req_vaddr = Output(Valid(UInt(ssParams.vaddrBitsExtended.W)))
    
    // 内存接口
    val mem_acquire = Decoupled(new Bundle {
      val paddr = UInt(PAddrBits.W)
      val cmd = UInt(3.W)
    })
    
    val mem_grant = Flipped(Valid(new Bundle {
      val data = UInt(params.wordBits.W)  // 单个 beat 的数据
      val sink = UInt(SSTileLink.corkSinkBits.W)
      val is_first = Bool()  // Burst 第一个 beat
      val is_last = Bool()   // Burst 最后一个 beat
    }))
    
    val mem_finish = Decoupled(new Bundle {
      val sink = UInt(SSTileLink.corkSinkBits.W)
    })
    
    // L2 Hint
    val l2_hint = Input(Bool())
    
    // Refill 接口
    val refill_req = Decoupled(new Bundle {
      val paddr = UInt(PAddrBits.W)
      val vaddr = UInt(ssParams.vaddrBitsExtended.W)
      val is_store = Bool()
      val store_id = UInt(log2Ceil(BackendParams().sbufferSize).W)
    })
    val refill_data = Output(UInt((params.blockBytes * 8).W))
    
    val refill_resp = Input(Valid(new Bundle{
      val is_store = Bool()
      val store_id = UInt(log2Ceil(BackendParams().sbufferSize).W)
    }))
    // 向外暴露当前 MSHR 是否已经获取到一整行 refill 数据（可用于 replay gating）
    val refill_ready = Output(Bool())
    
    // 数据前递接口
    val forward = Vec(params.nLoadPipes, new Bundle {
      val paddr = Input(UInt(PAddrBits.W))
      val valid = Output(Bool())
      val data = Output(UInt(params.wordBits.W))
    })

    val debug = Output(new Bundle {
      val valid = Bool()
      val state = UInt(3.W)
      val paddr = UInt(PAddrBits.W)
      val isPrimaryStore = Bool()
      val mergedLoad = UInt(params.nLoadPipes.W)
      val mergedStore = Bool()
      val refillValid = Bool()
      val refillReleaseDelay = UInt(2.W)
    })
    
    // Flush
    val flush = Input(Bool())
  })
  
  import params._
  
  // ========== 状态寄存器 ==========
  val valid = RegInit(false.B)
  val state = RegInit(MissEntryState.s_invalid)
  val next_state = WireInit(state)
  val paddr = Reg(UInt(PAddrBits.W))
  val vaddr = Reg(UInt(ssParams.vaddrBitsExtended.W))
  val cmd = Reg(UInt(3.W))
  
  // Grant 子状态
  val grant_first_seen = RegInit(false.B)
  val grant_last_seen = RegInit(false.B)
  val grant_sink = Reg(UInt(SSTileLink.corkSinkBits.W))
  
  // Primary/Secondary Miss 管理
  val primary_load_id = Reg(UInt(log2Ceil(nLoadPipes).W))
  val is_primary_store = RegInit(false.B)
  val is_primary_atomic = RegInit(false.B)
  val merged_load = RegInit(VecInit(Seq.fill(nLoadPipes)(false.B)))
  val merged_store = RegInit(false.B)
  val store_data_reg = Reg(UInt((params.blockBytes * 8).W))
  val store_mask_reg = Reg(UInt(params.blockBytes.W))
  val store_id_reg = Reg(UInt(log2Ceil(BackendParams().sbufferSize).W))
  
  // Refill 数据
  val refill_data = Reg(Vec(wordsPerBlock, UInt(wordBits.W))) // 8 * 64 bit
  val refill_valid = RegInit(false.B)
  val refill_release_delay = RegInit(0.U(2.W))

  dontTouch(refill_data)
  
  // ========== 辅助函数 ==========
  def getBlockAddr(addr: UInt): UInt = {
    addr(PAddrBits-1, offsetBits)
  }
  
  // ========== 分配逻辑 ==========
  // Primary Miss: 只有在 invalid 状态才能接受
  io.primary_ready := !valid && state === MissEntryState.s_invalid
  
  private def mergeStoreData(oldData: UInt, oldMask: UInt, newData: UInt, newMask: UInt): UInt = {
    val mergedBytes = Wire(Vec(params.blockBytes, UInt(8.W)))
    for (i <- 0 until params.blockBytes) {
      val oldByte = oldData(8 * (i + 1) - 1, 8 * i)
      val newByte = newData(8 * (i + 1) - 1, 8 * i)
      val keepOld = oldMask(i) && !newMask(i)
      mergedBytes(i) := Mux(keepOld, oldByte, newByte)
    }
    Cat(mergedBytes.reverse)
  }

  val canMergeBeforeAcquire = valid && state === MissEntryState.s_send_acquire
  val canMergeBeforeGrant = valid && state === MissEntryState.s_wait_grant && !grant_first_seen
  val secondaryLoadReady = !is_primary_atomic && (
    (is_primary_store && (canMergeBeforeAcquire || canMergeBeforeGrant)) ||
    ( !is_primary_store && (merged_load.asUInt.orR) && (canMergeBeforeAcquire || canMergeBeforeGrant))
  )
  val secondaryStoreReady = !is_primary_atomic &&
    !is_primary_store &&
    (merged_load.asUInt.orR) &&
    !merged_store &&
    canMergeBeforeAcquire

  io.secondary_load_ready := secondaryLoadReady
  io.secondary_store_ready := secondaryStoreReady
  io.secondary_ready := Mux(
    io.secondary_bits.is_load,
    secondaryLoadReady,
    Mux(io.secondary_bits.is_store, secondaryStoreReady, false.B)
  )

  when (io.secondary_valid && io.secondary_ready) {
    when (io.secondary_bits.is_load) {
      merged_load(io.secondary_bits.pipe_id) := true.B
      // printf(p"[MissEntry] Secondary Load[${io.secondary_bits.pipe_id}] merged\n")
    } .elsewhen (io.secondary_bits.is_store) {
      merged_store := true.B
      store_data_reg := mergeStoreData(
        store_data_reg,
        store_mask_reg,
        io.secondary_bits.store_data,
        io.secondary_bits.store_mask
      )
      store_mask_reg := store_mask_reg | io.secondary_bits.store_mask
      store_id_reg := io.secondary_bits.store_id
      // printf(p"[MissEntry] Secondary Store merged\n")
    }
  }
  
  // ========== 地址输出 ==========
  // 输出当前 Entry 的地址，供 MissQueue 进行匹配检查
  io.req_addr.valid := valid
  io.req_addr.bits := paddr
  io.req_vaddr.valid := valid
  io.req_vaddr.bits := vaddr
  
  // ========== 状态转移 ==========
  state := next_state

  val beat_cnt = RegInit(0.U(log2Ceil(wordsPerBlock).W))

  switch (state) {

    is (MissEntryState.s_invalid) {
      when (io.primary_valid && io.primary_ready) { // 首次命中
          valid := true.B
          next_state := MissEntryState.s_send_acquire
          paddr := io.primary_bits.paddr
          vaddr := io.primary_bits.vaddr
          cmd := io.primary_bits.cmd
          grant_first_seen := false.B
          grant_last_seen := false.B
          grant_sink := 0.U
          refill_valid := false.B
          refill_release_delay := 0.U
          beat_cnt := 0.U
          
          when (io.primary_bits.is_load) {
              primary_load_id := io.primary_bits.pipe_id
              is_primary_store := false.B
              is_primary_atomic := false.B
              merged_load(io.primary_bits.pipe_id) := true.B
              merged_store := false.B
              store_data_reg := 0.U
              store_mask_reg := 0.U
              store_id_reg := 0.U
          } .elsewhen (io.primary_bits.is_store) {
              primary_load_id := 0.U
              is_primary_store := true.B
              is_primary_atomic := false.B
              merged_load.foreach(_ := false.B)
              merged_store := true.B
              store_data_reg := io.primary_bits.store_data
              store_mask_reg := io.primary_bits.store_mask
              store_id_reg := io.primary_bits.store_id
          } .otherwise {
              primary_load_id := 0.U
              is_primary_store := false.B
              is_primary_atomic := true.B
              merged_load.foreach(_ := false.B)
              merged_store := false.B
              store_data_reg := 0.U
              store_mask_reg := 0.U
              store_id_reg := 0.U
          }
      }
    }
    // s_send_acquire: 发送 Acquire 请求
    is (MissEntryState.s_send_acquire) {
      when (io.mem_acquire.fire) {
        next_state := MissEntryState.s_wait_grant
        grant_first_seen := false.B
        grant_last_seen := false.B
      //   printf(p"[MissEntry] s_send_acquire -> s_wait_grant\n")
      }
    }
    
    // s_wait_grant: 等待并接收 Grant（支持 burst 传输）
    is (MissEntryState.s_wait_grant) {
      when (io.mem_grant.valid) {
        when (io.mem_grant.bits.is_first) {
          grant_first_seen := true.B
          grant_sink := io.mem_grant.bits.sink
        }
        val refillDataNext = WireInit(refill_data)
        refillDataNext(beat_cnt) := io.mem_grant.bits.data
        // 使用 beat 计数器记录当前接收的 word
        when (io.mem_grant.valid) {
          refill_data(beat_cnt) := io.mem_grant.bits.data
          beat_cnt := beat_cnt + 1.U
        }
        
        when (io.mem_grant.bits.is_last) {
          grant_last_seen := true.B
          refill_valid := true.B
          beat_cnt := 0.U
          when (is_primary_store || merged_store) {
            // Include the final grant beat before store-merge, otherwise
            // the tail word of the cache line is merged from stale data.
            refill_data := refillDataNext
            val refill_bytes = Wire(Vec(params.blockBytes, UInt(8.W)))
            for (i <- 0 until params.blockBytes) {
              val wordIdx = i / 8
              val byteIdx = i % 8
              refill_bytes(i) := refillDataNext(wordIdx)(8*(byteIdx+1)-1, 8*byteIdx)
            }
            val merged_bytes = Wire(Vec(params.blockBytes, UInt(8.W)))
            for (i <- 0 until params.blockBytes) {
              merged_bytes(i) := Mux(store_mask_reg(i), store_data_reg(8*(i+1)-1, 8*i), refill_bytes(i))
            }
            for (i <- 0 until wordsPerBlock) {
              val assembled = Cat((0 until 8).reverse.map { b =>
                merged_bytes(i*8 + b)
              })
              refill_data(i) := assembled
            }
          }
          next_state := MissEntryState.s_send_grantack
        }
       
      }
    }
    
    // s_send_grantack: 发送 GrantAck
    is (MissEntryState.s_send_grantack) {
      when (io.mem_finish.fire) {
        next_state := MissEntryState.s_send_refill_req
      //   printf(p"[MissEntry] s_send_grantack -> s_send_refill_req\n")
      }
    }
    
    // s_wait_l2hint: 等待 L2 hint
    is (MissEntryState.s_wait_l2hint) {
      when (io.l2_hint) {
        next_state := MissEntryState.s_send_refill_req
      //   printf(p"[MissEntry] s_wait_l2hint -> s_send_refill_req\n")
      }
    }
    
    // s_send_refill_req: 发送 Refill 请求
    is (MissEntryState.s_send_refill_req) {
      when (io.refill_req.fire) {
        next_state := MissEntryState.s_wait_refill_resp
      //   printf(p"[MissEntry] s_send_refill_req -> s_wait_refill_resp\n")
      }
    }
    
    // s_wait_refill_resp: 等待 Refill 响应
    is (MissEntryState.s_wait_refill_resp) {
      when (io.refill_resp.valid) {
        refill_release_delay := 2.U
      } .elsewhen (refill_release_delay =/= 0.U) {
        refill_release_delay := refill_release_delay - 1.U
        when (refill_release_delay === 1.U) {
          // 释放 MSHR
          valid := false.B
          next_state := MissEntryState.s_invalid
          grant_first_seen := false.B
          grant_last_seen := false.B
          grant_sink := 0.U
          primary_load_id := 0.U
          is_primary_store := false.B
          is_primary_atomic := false.B
          merged_load.foreach(_ := false.B)
          merged_store := false.B
          refill_valid := false.B
          store_data_reg := 0.U
          store_mask_reg := 0.U
          store_id_reg := 0.U
        }
      }
    }
  }

  val refill_valid_reg = RegNext(RegNext(refill_valid && valid))

  io.refill_data := refill_data.asTypeOf(io.refill_data)
  // 当 entry 有效且已完成一整行 refill 时，对外报告 ready
  // io.refill_ready := valid && io.mem_grant.bits.is_last
  io.refill_ready := valid && (
    state === MissEntryState.s_send_grantack ||
    state === MissEntryState.s_send_refill_req ||
    state === MissEntryState.s_wait_refill_resp
  )

  // ========== 内存接口输出 ==========
  io.mem_acquire.valid := valid && state === MissEntryState.s_send_acquire
  io.mem_acquire.bits.paddr := paddr
  io.mem_acquire.bits.cmd := cmd
  
  io.mem_finish.valid := valid && state === MissEntryState.s_send_grantack
  io.mem_finish.bits.sink := grant_sink
  
  io.refill_req.valid := valid && state === MissEntryState.s_send_refill_req
  io.refill_req.bits.paddr := paddr
  io.refill_req.bits.vaddr := vaddr
  io.refill_req.bits.is_store := is_primary_store || merged_store
  io.refill_req.bits.store_id := store_id_reg
  
  // ========== 数据前递 ==========
  for (i <- 0 until nLoadPipes) {
    val fwd_paddr = io.forward(i).paddr
    val fwd_block_addr = getBlockAddr(fwd_paddr)
    val fwd_word_idx = fwd_paddr(offsetBits-1, 3)

    val match_valid =  refill_valid && getBlockAddr(paddr) === fwd_block_addr

// when (match_valid) {
//   printf(
//     p"[MissEntry] fwd_paddr=0x${Hexadecimal(fwd_paddr)}, " +
//       p"fwd_block_addr=0x${Hexadecimal(fwd_block_addr)}, " +
//       p"fwd_word_idx=0x${Hexadecimal(fwd_word_idx)}, " +
//       p"match_valid=$match_valid\n"
//   )
// }

    io.forward(i).valid := match_valid
    io.forward(i).data := Mux(match_valid, refill_data(fwd_word_idx), 0.U)
  }

  io.debug.valid := valid
  io.debug.state := state.asUInt
  io.debug.paddr := paddr
  io.debug.isPrimaryStore := is_primary_store
  io.debug.mergedLoad := merged_load.asUInt
  io.debug.mergedStore := merged_store
  io.debug.refillValid := refill_valid
  io.debug.refillReleaseDelay := refill_release_delay
  
  // ========== Flush 处理 ==========
  // when (io.flush) {
  //   valid := false.B
  //   state := MissEntryState.s_invalid
  //   grant_first_seen := false.B
  //   grant_last_seen := false.B
  //   primary_load_id := 0.U
  //   is_primary_store := false.B
  //   merged_load.foreach(_ := false.B)
  //   merged_store := false.B
  //   refill_valid := false.B
  // }

}

object MissEntry {
  def apply(params: NonBlockingDCacheParams)(implicit p: Parameters): MissEntry = {
    Module(new MissEntry(params))
  }
}
