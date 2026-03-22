package superscalar.lsu.dcache

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.lsu._
import bus.simplebus._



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
      val param = UInt(3.W)
    }))

    // 对外发出的写回请求（整行）
    //
    val mem_release = Decoupled(new Bundle {
      val paddr = UInt(PAddrBits.W)         // 行基地址
      val data  = UInt(params.wordBits.W)   // 单个 64-bit beat
      val cmd   = UInt(3.W)                 // 0: Release, 1: ProbeAck
      val param = UInt(3.W)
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
  val param = Reg(UInt(3.W))

  val remain = RegInit(VecInit(Seq.fill(wordsPerBlock)(true.B)))

  // block_addr 输出
  io.block_addr.valid := valid
  io.block_addr.bits  := paddr

  // 仅在 invalid 时可以接受新请求
  io.req.ready := (state === s_invalid) && !valid

  when (io.req.fire) {
    valid := true.B
    paddr := io.req.bits.paddr
    data  := io.req.bits.data
    cmd   := io.req.bits.cmd
    param := io.req.bits.param
    state := s_release_req
  }
// 选择当前要发哪一个 beat
  val beat_oh  = PriorityEncoderOH(remain)
  val beat_idx = PriorityEncoder(remain)
  val beat_data = data(beat_idx)

  // 发送 Release / ProbeAck（整行 data）
  io.mem_release.valid := valid && (state === s_release_req)
  io.mem_release.bits.paddr := paddr
  io.mem_release.bits.data  := beat_data
  io.mem_release.bits.cmd   := Mux(PopCount(remain) === 1.U, SimpleBusCmd.writeLast, SimpleBusCmd.writeBurst)

  io.mem_release.bits.is_release := (cmd === 0.U)

  io.mem_release.bits.param := param

  io.mem_release.bits.first := beat_oh(0) 
  io.mem_release.bits.last  := (PopCount(remain) === 1.U)

  dontTouch(io.mem_release)


  when (state === s_release_req && io.mem_release.fire) {
    remain := (remain.zip(beat_oh).map(x => x._1 && !x._2))
    when (PopCount(remain) === 1.U) {   // 当前 beat 是最后一个
      when (cmd === 1.U) {              // ProbeAck：不等 ack，直接结束
        valid := false.B
        state := s_invalid
      }.otherwise {                     // Release：等 ReleaseAck
        state := s_release_resp
      }
    }
  }

  // s_release_resp：等 mem_grant
  io.mem_grant.ready := valid && (state === s_release_resp)

  when (state === s_release_resp && io.mem_grant.fire) {
    valid := false.B
    state := s_invalid
    remain := VecInit(Seq.fill(wordsPerBlock)(true.B))
  }

  // Flush 清空 entry
  when (io.flush) {
    valid := false.B
    state := s_invalid
  }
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
      val param = UInt(3.W)
    }))
    
    val mem_release = Decoupled(new Bundle {
      val paddr = UInt(PAddrBits.W)
      val data =  UInt(params.wordBits.W)
      val cmd = UInt(3.W)
      val param = UInt(3.W)
      val last = Bool()
      val first = Bool()                  // 是否为第一个 beat
      val is_release = Bool()            // 是否为 Release（而非 ProbeAck
    })
    
    val mem_grant = Flipped(Decoupled(new Bundle {
      val dummy = Bool()
    }))
    
    // 地址冲突检查接口
    val block_addr = Output(Vec(params.nWBQEntries, Valid(UInt(PAddrBits.W))))
    
    // Flush 信号
    val flush = Input(Bool())
  })
  
  import params._
  
  // ========== WritebackEntry 模块数组 ==========
  val entries = Seq.fill(nWBQEntries)(Module(new WritebackEntry(params)))
  
  // ========== 辅助函数 ==========
  def getBlockAddr(paddr: UInt): UInt = {
    paddr(PAddrBits-1, params.offsetBits)
  }
  
  // ========== 请求分配逻辑：优先分配给第一个空闲 entry ==========
  val entryReadyVec = VecInit(entries.map(_.io.req.ready))
  val has_free = entryReadyVec.asUInt.orR
  val free_idx = PriorityEncoder(entryReadyVec)

  io.req.ready := has_free

  for (i <- 0 until nWBQEntries) {
    entries(i).io.req.valid := io.req.valid && has_free && (free_idx === i.U)
    entries(i).io.req.bits  := io.req.bits
    entries(i).io.flush     := false.B
  }

  when (io.req.fire) {
    // printf(p"[WritebackQueue] Allocated entry[$free_idx], cmd=${io.req.bits.cmd}\n")
  }

  // ========== Release/ProbeAck 发送仲裁 ==========
  val release_arb = Module(new Arbiter(entries.head.io.mem_release.bits.cloneType, nWBQEntries))
  for (i <- 0 until nWBQEntries) {
    release_arb.io.in(i) <> entries(i).io.mem_release
  }
  io.mem_release <> release_arb.io.out

  // ========== ReleaseAck 接收逻辑 ==========
  // 维护一个队列，记录所有发送过 Release（cmd=0）的 entry 索引，
  // 当 mem_grant.fire 时，从队列中取出一个 entry，并将 ack 分发给对应 entry。
  val ackQ = Module(new Queue(UInt(log2Ceil(nWBQEntries).W), nWBQEntries))

  // 只有 Release（cmd=0）需要等待 Ack
  ackQ.io.enq.valid := entries.map(_.io.mem_release.bits.first).reduce(_|_) && (io.mem_release.bits.is_release) 
  ackQ.io.enq.bits  := release_arb.io.chosen


  // mem_grant 与 ackQ 对应
  ackQ.io.deq.ready := io.mem_grant.fire
  io.mem_grant.ready := ackQ.io.deq.valid

  // 为每个 entry 生成一拍 ack 脉冲
  val ackVec = Wire(Vec(nWBQEntries, Bool()))
  ackVec.foreach(_ := false.B)

  when (io.mem_grant.fire && ackQ.io.deq.valid) {
    val idx = ackQ.io.deq.bits
    ackVec(idx) := true.B
    // printf(p"[WritebackQueue] Entry[$idx] received ReleaseAck\n")
  }

  for (i <- 0 until nWBQEntries) {
    entries(i).io.mem_grant.valid := ackVec(i)
    entries(i).io.mem_grant.bits.dummy := true.B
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
