package superscalar.frontend

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.{FtqToBackendIO}
import utility._


class IbufPtr(entries: Int) extends CircularQueuePtr[IbufPtr](
      entries
    ) {
  def this()(implicit p: Parameters) = this(p(SSCoreParamsKey).ibufferSize)
}

object IbufPtr {
  def apply(f: Bool, v: UInt)(implicit p: Parameters): IbufPtr = {
    val ptr = Wire(new IbufPtr)
    ptr.flag  := f
    ptr.value := v
    ptr
  }
  def inverse(ptr: IbufPtr)(implicit p: Parameters): IbufPtr =
    apply(!ptr.flag, ptr.value)
}



/**
 * IBuffer Entry - 指令缓冲区条目
 * 存储单条指令及其相关信息
 */
class IBufEntry(implicit p: Parameters) extends SSBundle {
  val valid = Bool()
  val inst = UInt(32.W)                           // 指令码
  val is_rvc = Bool()                              // Original instruction occupied one parcel
  val pc = UInt(ssParams.vaddrBitsExtended.W)             // 指令PC
  val ftq_ptr = new FtqPtr                  // 来自FTQ的指针
  val ftq_offset = UInt(log2Ceil(ssParams.fetchWidth).W)
  val exception = Bool()                          // 是否有异常
  val exception_cause = UInt(16.W)
  val exception_vaddr = UInt(ssParams.vaddrBitsExtended.W)
  val mmio = Bool()                               // 是否MMIO访问
  val pred_taken = Bool()                          // 预测跳转
  val pred_target = UInt(ssParams.vaddrBitsExtended.W)     // 预测目标
}

/**
 * IBuffer IO
 */
class IBufferIO(implicit p: Parameters) extends SSBundle {
  // 来自IFU的输入
  val in = Flipped(Decoupled(new IfuToIBufferBundle))

  // 输出到后端（解码单元）
  // val out = Decoupled(Vec(ssParams.decodeWidth, new IBufEntry))
  val out = new FtqToBackendIO
  // 控制信号
  // 状态信息
  val full = Output(Bool())
  val empty = Output(Bool())
  val count = Output(UInt(log2Ceil(ssParams.ftqSize * ssParams.fetchWidth + 1).W))
  val flush = Input(Bool())
}

/**
 * IBuffer - 指令缓冲区
 *
 * 1. 在IFU和后端解码单元之间缓冲指令
 * 2. 提供流水线解耦，允许IFU和后端以不同速率工作
 * 3. 处理多条指令的入队和出队
 * 4. 支持flush操作清空缓冲区
 *
 */
class IBuffer(implicit p: Parameters) extends SSModule with HasCircularQueuePtrHelper {
  val io = IO(new IBufferIO)

  // ========== 参数配置 ==========
  // IBuffer总容量：可以存储多个fetch包

  require(isPow2(ssParams.ibufferSize))
  require(ssParams.ibufferSize >= ssParams.fetchWidth)
  require(ssParams.ibufferSize >= ssParams.decodeWidth)

  // ========== 存储结构 ==========
  // 使用寄存器数组存储指令
  val ibuffer = Reg(Vec(ssParams.ibufferSize, new IBufEntry))

  // ========== 指针和计数器 ==========
  // val head_ptr = RegInit(0.U(log2Ceil(ssParams.IbufferSize).W))  // 读指针（出队）
  // val tail_ptr = RegInit(0.U(log2Ceil(ssParams.IbufferSize).W))  // 写指针（入队）

  // tail_ptr 输入
  // head_ptr 输出
  val head_ptr, tail_ptr = RegInit(IbufPtr(false.B,0.U))

  // Hold one decoded-width group between the queue read and Decode.
  val output_entries = Reg(Vec(ssParams.decodeWidth, new IBufEntry))
  val output_valid = RegInit(VecInit(Seq.fill(ssParams.decodeWidth)(false.B)))

  // BPU overrides are resolved before IFU F1. Once admitted here, entries
  // remain in FIFO order until consumed or globally flushed.
  val valid_entries = distanceBetween(tail_ptr, head_ptr)
  val allow_enq = RegInit(true.B)

  // val maybe_full = RegInit(false.B)                     // 满标志

  // val ptr_match = head_ptr === tail_ptr
  // val empty = ptr_match && !maybe_full
  // val full = ptr_match && maybe_full
  val full = valid_entries === ssParams.ibufferSize.U

  // 计算当前缓冲区中的指令数
  // val count = Mux(maybe_full && ptr_match, ssParams.IbufferSize.U,
  //             Mux(tail_ptr >= head_ptr, tail_ptr - head_ptr,
  //               ssParams.IbufferSize.U + tail_ptr - head_ptr))
  val flush = io.flush || io.in.bits.flush
  val input_valid_mask = io.in.bits.valid_mask.asBools

  // ========== 入队逻辑 ==========
  // 计算本次可以入队的指令数量
  val in_valid_count = PopCount(input_valid_mask)
  val available_space = ssParams.ibufferSize.U - valid_entries
  // TODO: 目前希望保证数据能一次性全部塞进来
  val can_enq = io.in.valid && allow_enq && !flush
  val actual_enq_num = Mux(can_enq, in_valid_count, 0.U)

  // A packet is accepted in full, so each lane's rank depends only on the
  // preceding valid bits, not on capacity or a serial conditional increment.
  val enqCountWidth = log2Ceil(ssParams.fetchWidth + 1)
  val enq_offsets = Wire(Vec(ssParams.fetchWidth, UInt(enqCountWidth.W)))
  for (i <- 0 until ssParams.fetchWidth) {
    enq_offsets(i) := (if (i == 0) 0.U(enqCountWidth.W)
      else PopCount(input_valid_mask.take(i)))
  }
  val enq_indices = (0 until ssParams.fetchWidth).map(i => (tail_ptr + enq_offsets(i)).value)
  val enq_data = Wire(Vec(ssParams.fetchWidth, new IBufEntry))
  for (i <- 0 until ssParams.fetchWidth) {
    enq_data(i).valid := true.B
    enq_data(i).inst := io.in.bits.insts(i)
    enq_data(i).is_rvc := io.in.bits.is_rvc(i)
    enq_data(i).pc := io.in.bits.pc(i)
    enq_data(i).ftq_ptr := io.in.bits.ftq_ptr(i)
    enq_data(i).ftq_offset := io.in.bits.ftq_offset(i)
    enq_data(i).exception := io.in.bits.exception(i)
    enq_data(i).exception_cause := io.in.bits.exception_cause(i)
    enq_data(i).exception_vaddr := io.in.bits.exception_vaddr(i)
    enq_data(i).mmio := io.in.bits.mmio(i)
    enq_data(i).pred_taken := io.in.bits.pred_taken(i)
    enq_data(i).pred_target := io.in.bits.pred_target(i)
  }

  // Accepted lanes have distinct compacted addresses. Make the one-hot
  // choice explicit at each fixed physical slot instead of dynamic writes.
  for (slot <- 0 until ssParams.ibufferSize) {
    val write_oh = VecInit((0 until ssParams.fetchWidth).map { i =>
      input_valid_mask(i) && enq_indices(i) === slot.U
    })
    when(can_enq && write_oh.asUInt.orR) {
      ibuffer(slot) := Mux1H(write_oh, enq_data)
    }
  }

  // 入队握手
  // Reserve a whole maximum fetch packet ahead of time. Input masks and
  // occupancy arithmetic do not feed the upstream ready path this cycle.
  io.in.ready := allow_enq && !flush

  // ========== 出队逻辑 ==========
  // 准备输出的指令
  val out_valid_count = Mux(valid_entries >= ssParams.decodeWidth.U,
                           ssParams.decodeWidth.U,
                           valid_entries)

  val output_visible_valid = VecInit((0 until ssParams.decodeWidth).map { i =>
    output_valid(i) && !flush
  })
  val output_blocked = io.out.ibuf.zipWithIndex.map { case (port, i) =>
    output_visible_valid(i) && !port.ready
  }.reduce(_ || _)
  val output_can_replace = !output_visible_valid.asUInt.orR || !output_blocked
  val load_count = Mux(output_can_replace && !flush, out_valid_count, 0.U)

  // The output register owns entries after they leave the circular queue.
  for (i <- 0 until ssParams.decodeWidth) {
    io.out.ibuf(i).bits := output_entries(i)
    io.out.ibuf(i).valid := output_visible_valid(i)

    when(output_can_replace && !flush && i.U < out_valid_count) {
      output_entries(i) := ibuffer((head_ptr + i.U).value)
    }
  }

  when(flush) {
    output_valid.foreach(_ := false.B)
  }.elsewhen(output_can_replace) {
    output_valid.zipWithIndex.foreach { case (valid, i) =>
      valid := i.U < load_count
    }
  }

  io.out.frontend_idle := false.B

  // 出队握手

  // ========== 指针更新 ==========
  val do_enq = can_enq && actual_enq_num > 0.U
  val next_valid_entries = (valid_entries +& actual_enq_num) - load_count

  when(flush) {
    // Flush：重置所有指针
    head_ptr := tail_ptr
    allow_enq := true.B
  }.otherwise {
    head_ptr := head_ptr + load_count
    when(do_enq) {
      tail_ptr := tail_ptr + actual_enq_num
    }
    allow_enq := next_valid_entries <= (ssParams.ibufferSize - ssParams.fetchWidth).U
  }

  // ========== 状态输出 ==========
  io.full := full
  io.empty := valid_entries === 0.U && !output_visible_valid.asUInt.orR
  io.count := valid_entries +& PopCount(output_visible_valid)

  // Passive frontend-boundary counters. These distinguish an empty output
  // register from backend backpressure and expose the refill bubble when a
  // packet arrives while the output group is empty.
  superscalar.perf.PerformanceAnalysis.observe("ibuffer", Seq(
    "cycles" -> 1.U(1.W),
    "input_valid" -> io.in.valid.asUInt,
    "input_ready" -> io.in.ready.asUInt,
    "input_fire" -> io.in.fire.asUInt,
    "input_instructions" -> actual_enq_num,
    "input_blocked" -> (io.in.valid && !io.in.ready && !flush).asUInt,
    "output_valid" -> output_visible_valid.asUInt.orR,
    "output_fire" -> PopCount(io.out.ibuf.map(_.fire)),
    "output_blocked" -> output_blocked.asUInt,
    "output_empty" -> (!output_visible_valid.asUInt.orR).asUInt,
    "output_refill_bubble" -> (io.in.fire && !output_visible_valid.asUInt.orR).asUInt,
    // Count the queue and output register without io.count's over-wide IO type.
    "queue_occupancy" -> (valid_entries +& PopCount(output_visible_valid)),
    "flush" -> flush.asUInt
  ))

  // ========== 断言检查 ==========
  when(do_enq) {
    assert(actual_enq_num <= available_space, "IBuffer overflow!")
  }

  when(load_count =/= 0.U) {
    assert(load_count <= valid_entries, "IBuffer underflow!")
  }
}

/**
 * IBuffer配置参数
 * 可以根据需要调整IBuffer大小
 */
object IBufferConfig {
  // 推荐配置：至少能容纳4-8个fetch包
  def smallConfig = 32   // 32条指令
  def defaultConfig = 48 // 48条指令
  def largeConfig = 64   // 64条指令
}
