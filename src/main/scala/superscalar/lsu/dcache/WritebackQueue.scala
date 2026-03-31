package superscalar.lsu.dcache

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.lsu._



/**
 * WritebackEntry - 写回队列条目
 *
 * 每个 entry 自己维护状态机：
 *   s_invalid -> s_release_req -> s_release_resp -> s_invalid
 *
 * 这里只负责：
 *   - 缓存一条写回请求（整行 data）
 *   - 在 s_release_req 状态下对外发出 mem_release
 *   - 在 s_release_resp 状态下等待 mem_grant（ReleaseAck）
 */
class WritebackEntry(params: NonBlockingDCacheParams)(implicit p: Parameters) extends SSModule {
  val io = IO(new Bundle {
    // 分配接口（来自顶层 WritebackQueue）
    val req = Flipped(Decoupled(new Bundle {
      val paddr = UInt(PAddrBits.W)
      val data = Vec(params.wordsPerBlock, UInt(params.wordBits.W))
      val cmd  = UInt(2.W)  // 0: Release, 1: ProbeAck
      val has_data = Bool()
      val param = UInt(3.W)
    }))

    // 固定绑定给该 entry 的 TileLink source
    val fixed_source = Input(UInt(ssParams.idBits.W))

    // 对外发出的写回请求（整行）
    //
    val mem_release = Decoupled(new Bundle {
      val paddr = UInt(PAddrBits.W)         // 行基地址
      val data  = UInt(params.wordBits.W)   // 单个 64-bit beat
      val source = UInt(ssParams.idBits.W)
      val param = UInt(3.W)
      val has_data = Bool()
      val last  = Bool()                   // 是否为最后一个 beat
      val first = Bool()                  // 是否为第一个 beat
      val is_release = Bool()            // 是否为 Release（而非 ProbeAck
    })


    // 对 Release 的完成应答（ReleaseAck）
    val mem_grant = Flipped(Decoupled(new Bundle {
      val dummy = Bool()
    }))

    // 地址冲突检查
    val block_addr = Output(Valid(UInt(PAddrBits.W)))
    val source_assigned = Output(Valid(UInt(ssParams.idBits.W)))
    val wait_releaseack = Output(Bool())

    // Flush
    val flush = Input(Bool())
  })

  import params._

  // 状态机
  val s_invalid :: s_release_req :: s_release_resp :: Nil = Enum(3)
  val state = RegInit(s_invalid)

  // entry 内部寄存
  val valid = RegInit(false.B)
  val paddr = Reg(UInt(PAddrBits.W))
  val data  = Reg(Vec(wordsPerBlock, UInt(wordBits.W)))
  val cmd   = Reg(UInt(2.W))
  val hasData = RegInit(false.B)
  val param = Reg(UInt(3.W))
  val remain = RegInit(VecInit(Seq.fill(wordsPerBlock)(true.B)))

  // block_addr 输出
  io.block_addr.valid := valid
  io.block_addr.bits  := paddr
  io.source_assigned.valid := valid
  io.source_assigned.bits := io.fixed_source
  io.wait_releaseack := valid && (state === s_release_resp)

  // 仅在 invalid 时可以接受新请求
  io.req.ready := (state === s_invalid) && !valid

  when (io.req.fire) {
    valid := true.B
    paddr := io.req.bits.paddr
    data  := io.req.bits.data
    cmd   := io.req.bits.cmd
    hasData := io.req.bits.has_data
    param := io.req.bits.param
    remain := VecInit(Seq.fill(wordsPerBlock)(io.req.bits.has_data))
    state := s_release_req
  }
// 选择当前要发哪一个 beat
  val beat_oh  = Mux(hasData, PriorityEncoderOH(remain.asUInt), 1.U(wordsPerBlock.W))
  val beat_idx = Mux(hasData, PriorityEncoder(remain), 0.U)
  val beat_data = Mux(hasData, data(beat_idx), 0.U)

  // 发送 Release / ProbeAck（整行 data）
  io.mem_release.valid := valid && (state === s_release_req)
  io.mem_release.bits.paddr := paddr
  io.mem_release.bits.data  := beat_data
  io.mem_release.bits.source := io.fixed_source
  io.mem_release.bits.has_data := hasData
  io.mem_release.bits.is_release := (cmd === 0.U)

  io.mem_release.bits.param := param

  io.mem_release.bits.first := !hasData || beat_oh(0)
  io.mem_release.bits.last  := !hasData || (PopCount(remain) === 1.U)

  dontTouch(io.mem_release)


  when (state === s_release_req && io.mem_release.fire) {
    when (hasData) {
      remain := VecInit(remain.zip(beat_oh.asBools).map { case (r, oh) => r && !oh })
    }
    when (io.mem_release.bits.last) {
      when (cmd === 1.U) {              // ProbeAck：不等 ack，直接结束
        valid := false.B
        hasData := false.B
        state := s_invalid
        remain := VecInit(Seq.fill(wordsPerBlock)(true.B))
      }.otherwise {                     // Release：等 ReleaseAck
        state := s_release_resp
      }
    }
  }

  // s_release_resp：等 mem_grant
  io.mem_grant.ready := valid && (state === s_release_resp)

  when (state === s_release_resp && io.mem_grant.fire) {
    valid := false.B
    hasData := false.B
    state := s_invalid
    remain := VecInit(Seq.fill(wordsPerBlock)(true.B))
  }

  // Flush 清空 entry
  // when (io.flush) {
  //   valid := false.B
  //   hasData := false.B
  //   state := s_invalid
  //   remain := VecInit(Seq.fill(wordsPerBlock)(true.B))
  // }



}

/**
 * WritebackQueue - 写回队列
 * 
 * 功能：
 * 1. 接收来自 MainPipe 的写回请求
 * 2. 向 L2 发送 Release 或 ProbeAck
 * 3. 接收 L2 的 ReleaseAck
 * 4. 提供地址冲突检查接口
 * 
 */
class WritebackQueue(params: NonBlockingDCacheParams)(implicit p: Parameters) extends SSModule {
  val io = IO(new Bundle {
    // 分配接口（来自 MainPipe）
    val req = Flipped(Decoupled(new Bundle {
      val paddr = UInt(PAddrBits.W)
      val data = Vec(params.wordsPerBlock, UInt(params.wordBits.W))
      val cmd = UInt(2.W)  // 0: Release, 1: ProbeAck
      val has_data = Bool()
      val param = UInt(3.W)
    }))
    
    val mem_release = Decoupled(new Bundle {
      val paddr = UInt(PAddrBits.W)
      val data =  UInt(params.wordBits.W)
      val source = UInt(ssParams.idBits.W)
      val param = UInt(3.W)
      val has_data = Bool()
      val last = Bool()
      val first = Bool()                  // 是否为第一个 beat
      val is_release = Bool()            // 是否为 Release（而非 ProbeAck
    })
    
    val mem_grant = Flipped(Decoupled(new Bundle {
      val source = UInt(ssParams.idBits.W)
    }))
    
    // 地址冲突检查接口
    val block_addr = Output(Vec(params.nWBQEntries, Valid(UInt(PAddrBits.W))))
    
    // Flush 信号
    val flush = Input(Bool())
  })
  
  import params._
  private val firstWBSource = nMSHRs
  private val totalSources = 1 << ssParams.idBits
  private val nWBSources = totalSources - firstWBSource
  require(nWBSources > 0, s"WritebackQueue requires free TileLink source IDs beyond ${firstWBSource - 1}")
  require(nWBQEntries <= nWBSources, s"WritebackQueue has $nWBQEntries entries but only $nWBSources TileLink sources are available")
  
  // ========== WritebackEntry 模块数组 ==========
  val entries = Seq.fill(nWBQEntries)(Module(new WritebackEntry(params)))
  val sendLockValid = RegInit(false.B)
  val sendLockIdx = RegInit(0.U(log2Ceil(nWBQEntries).W))
  
  // ========== 请求分配逻辑：优先分配给第一个空闲 entry ==========
  val entryReadyVec = VecInit(entries.map(_.io.req.ready))
  val has_free = entryReadyVec.asUInt.orR
  val free_idx = PriorityEncoder(entryReadyVec.asUInt)

  io.req.ready := has_free

  for (i <- 0 until nWBQEntries) {
    entries(i).io.req.valid := io.req.valid && has_free && (free_idx === i.U)
    entries(i).io.req.bits  := io.req.bits
    entries(i).io.fixed_source := (firstWBSource + i).U
    entries(i).io.mem_release.ready := false.B
    entries(i).io.mem_grant.valid := false.B
    entries(i).io.mem_grant.bits.dummy := true.B
    entries(i).io.flush     := io.flush
  }

  // ========== Release/ProbeAck 发送仲裁 ==========
  val releaseBits = Wire(Vec(nWBQEntries, entries.head.io.mem_release.bits.cloneType))
  val releaseValidVec = VecInit(entries.map(_.io.mem_release.valid))
  for (i <- 0 until nWBQEntries) {
    releaseBits(i) := entries(i).io.mem_release.bits
  }

  val arb_release_idx = PriorityEncoder(releaseValidVec.asUInt)
  val chosen_release_idx = Mux(sendLockValid, sendLockIdx, arb_release_idx)
  val chosen_release_valid = Mux(sendLockValid, releaseValidVec(sendLockIdx), releaseValidVec.asUInt.orR)
  val chosen_release_bits = WireDefault(0.U.asTypeOf(entries.head.io.mem_release.bits.cloneType))
  for (i <- 0 until nWBQEntries) {
    when (chosen_release_idx === i.U) {
      chosen_release_bits := releaseBits(i)
    }
    entries(i).io.mem_release.ready := io.mem_release.ready && chosen_release_valid && (chosen_release_idx === i.U)
  }
  io.mem_release.valid := chosen_release_valid
  io.mem_release.bits := chosen_release_bits

  when (sendLockValid && !releaseValidVec(sendLockIdx)) {
    sendLockValid := false.B
  } .elsewhen (io.mem_release.fire) {
    when (io.mem_release.bits.last) {
      sendLockValid := false.B
    } .otherwise {
      sendLockValid := true.B
      sendLockIdx := chosen_release_idx
    }
  }

  // ========== ReleaseAck 接收逻辑 ==========
  val ackMatchVec = VecInit(entries.map { entry =>
    entry.io.wait_releaseack && entry.io.source_assigned.valid &&
      entry.io.source_assigned.bits === io.mem_grant.bits.source
  })
  val grantInRange = io.mem_grant.bits.source >= firstWBSource.U &&
    io.mem_grant.bits.source < (firstWBSource + nWBQEntries).U
  io.mem_grant.ready := grantInRange && ackMatchVec.asUInt.orR
  assert(PopCount(ackMatchVec) <= 1.U, "ReleaseAck matched multiple WBQ entries")

  for (i <- 0 until nWBQEntries) {
    entries(i).io.mem_grant.valid := io.mem_grant.fire && ackMatchVec(i)
  }
  
  // ========== 地址冲突检查接口 ==========
  for (i <- 0 until nWBQEntries) {
    io.block_addr(i) := entries(i).io.block_addr
  }
}

object WritebackQueue {
  def apply(params: NonBlockingDCacheParams)(implicit p: Parameters): WritebackQueue = {
    Module(new WritebackQueue(params))
  }
}
