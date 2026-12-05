package superscalar.frontend

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.{FTQtoBackendIO}
import utility._


class IbufPtr(entries: Int) extends CircularQueuePtr[IbufPtr](
      entries
    ) {
  def this()(implicit p: Parameters) = this(p(SSCoreParamsKey).IbufferSize)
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
  val isRVC = Bool()                              // Original instruction occupied one parcel
  val pc = UInt(ssParams.vaddrBitsExtended.W)             // 指令PC
  val ftqPtr = new FtqPtr                  // 来自FTQ的指针
  val ftqOffset = UInt(log2Ceil(ssParams.fetchWidth).W)
  val exception = Bool()                          // 是否有异常
  val exceptionCause = UInt(16.W)
  val exceptionVaddr = UInt(ssParams.vaddrBitsExtended.W)
  val mmio = Bool()                               // 是否MMIO访问
  val predTaken = Bool()                          // 预测跳转
  val predTarget = UInt(ssParams.vaddrBitsExtended.W)     // 预测目标
}

/**
 * IBuffer IO
 */
class IBufferIO(implicit p: Parameters) extends SSBundle {
  // 来自IFU的输入
  val in = Flipped(Decoupled(new toIBufferBundle))

  // 输出到后端（解码单元）
  // val out = Decoupled(Vec(ssParams.decodeWidth, new IBufEntry))
  val out = new FTQtoBackendIO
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

  require(isPow2(ssParams.IbufferSize))
  require(ssParams.IbufferSize >= ssParams.fetchWidth)
  require(ssParams.IbufferSize >= ssParams.decodeWidth)

  // ========== 存储结构 ==========
  // 使用寄存器数组存储指令
  val ibuffer = Reg(Vec(ssParams.IbufferSize, new IBufEntry))

  // ========== 指针和计数器 ==========
  // val head_ptr = RegInit(0.U(log2Ceil(ssParams.IbufferSize).W))  // 读指针（出队）
  // val tail_ptr = RegInit(0.U(log2Ceil(ssParams.IbufferSize).W))  // 写指针（入队）

  // tail_ptr 输入 
  // head_ptr 输出
  val head_ptr, tail_ptr = RegInit(IbufPtr(false.B,0.U))

  // Hold one decoded-width group between the queue read and Decode.
  val outputEntries = Reg(Vec(ssParams.decodeWidth, new IBufEntry))
  val outputValid = RegInit(VecInit(Seq.fill(ssParams.decodeWidth)(false.B)))

  // BPU overrides are resolved before IFU F1. Once admitted here, entries
  // remain in FIFO order until consumed or globally flushed.
  val validEntries = distanceBetween(tail_ptr, head_ptr)
  val allowEnq = RegInit(true.B)

  // val maybe_full = RegInit(false.B)                     // 满标志

  // val ptr_match = head_ptr === tail_ptr
  // val empty = ptr_match && !maybe_full
  // val full = ptr_match && maybe_full
  val full = validEntries === ssParams.IbufferSize.U

  // 计算当前缓冲区中的指令数
  // val count = Mux(maybe_full && ptr_match, ssParams.IbufferSize.U,
  //             Mux(tail_ptr >= head_ptr, tail_ptr - head_ptr,
  //               ssParams.IbufferSize.U + tail_ptr - head_ptr))
  val flush = io.flush || io.in.bits.flush
  val inputValidMask = io.in.bits.validMask.asBools

  // ========== 入队逻辑 ==========
  // 计算本次可以入队的指令数量
  val in_valid_count = PopCount(inputValidMask)
  val available_space = ssParams.IbufferSize.U - validEntries
  // TODO: 目前希望保证数据能一次性全部塞进来
  val can_enq = io.in.valid && allowEnq && !flush
  val actual_enq_num = Mux(can_enq, in_valid_count, 0.U)

  // A packet is accepted in full, so each lane's rank depends only on the
  // preceding valid bits, not on capacity or a serial conditional increment.
  val enqCountWidth = log2Ceil(ssParams.fetchWidth + 1)
  val enqOffsets = Wire(Vec(ssParams.fetchWidth, UInt(enqCountWidth.W)))
  for (i <- 0 until ssParams.fetchWidth) {
    enqOffsets(i) := (if (i == 0) 0.U(enqCountWidth.W)
      else PopCount(inputValidMask.take(i)))
  }
  val enqIndices = (0 until ssParams.fetchWidth).map(i => (tail_ptr + enqOffsets(i)).value)
  val enqData = Wire(Vec(ssParams.fetchWidth, new IBufEntry))
  for (i <- 0 until ssParams.fetchWidth) {
    enqData(i).valid := true.B
    enqData(i).inst := io.in.bits.insts(i)
    enqData(i).isRVC := io.in.bits.isRVC(i)
    enqData(i).pc := io.in.bits.pc(i)
    enqData(i).ftqPtr := io.in.bits.ftqPtr(i)
    enqData(i).ftqOffset := io.in.bits.ftqOffset(i)
    enqData(i).exception := io.in.bits.exception(i)
    enqData(i).exceptionCause := io.in.bits.exceptionCause(i)
    enqData(i).exceptionVaddr := io.in.bits.exceptionVaddr(i)
    enqData(i).mmio := io.in.bits.mmio(i)
    enqData(i).predTaken := io.in.bits.predTaken(i)
    enqData(i).predTarget := io.in.bits.predTarget(i)
  }

  // Accepted lanes have distinct compacted addresses. Make the one-hot
  // choice explicit at each fixed physical slot instead of dynamic writes.
  for (slot <- 0 until ssParams.IbufferSize) {
    val writeOH = VecInit((0 until ssParams.fetchWidth).map { i =>
      inputValidMask(i) && enqIndices(i) === slot.U
    })
    when(can_enq && writeOH.asUInt.orR) {
      ibuffer(slot) := Mux1H(writeOH, enqData)
    }
  }

  // 入队握手
  // Reserve a whole maximum fetch packet ahead of time. Input masks and
  // occupancy arithmetic do not feed the upstream ready path this cycle.
  io.in.ready := allowEnq && !flush

  // ========== 出队逻辑 ==========
  // 准备输出的指令
  val out_valid_count = Mux(validEntries >= ssParams.decodeWidth.U,
                           ssParams.decodeWidth.U,
                           validEntries)

  val outputVisibleValid = VecInit((0 until ssParams.decodeWidth).map { i =>
    outputValid(i) && !flush
  })
  val outputBlocked = io.out.ibuf.zipWithIndex.map { case (port, i) =>
    outputVisibleValid(i) && !port.ready
  }.reduce(_ || _)
  val outputCanReplace = !outputVisibleValid.asUInt.orR || !outputBlocked
  val loadCount = Mux(outputCanReplace && !flush, out_valid_count, 0.U)

  // The output register owns entries after they leave the circular queue.
  for (i <- 0 until ssParams.decodeWidth) {
    io.out.ibuf(i).bits := outputEntries(i)
    io.out.ibuf(i).valid := outputVisibleValid(i)

    when(outputCanReplace && !flush && i.U < out_valid_count) {
      outputEntries(i) := ibuffer((head_ptr + i.U).value)
    }
  }

  when(flush) {
    outputValid.foreach(_ := false.B)
  }.elsewhen(outputCanReplace) {
    outputValid.zipWithIndex.foreach { case (valid, i) =>
      valid := i.U < loadCount
    }
  }

  io.out.frontendIdle := false.B

  // 出队握手

  // ========== 指针更新 ==========
  val do_enq = can_enq && actual_enq_num > 0.U
  val nextValidEntries = (validEntries +& actual_enq_num) - loadCount

  when(flush) {
    // Flush：重置所有指针
    head_ptr := tail_ptr
    allowEnq := true.B
  }.otherwise {
    head_ptr := head_ptr + loadCount
    when(do_enq) {
      tail_ptr := tail_ptr + actual_enq_num
    }
    allowEnq := nextValidEntries <= (ssParams.IbufferSize - ssParams.fetchWidth).U
  }

  // ========== 状态输出 ==========
  io.full := full
  io.empty := validEntries === 0.U && !outputVisibleValid.asUInt.orR
  io.count := validEntries +& PopCount(outputVisibleValid)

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
    "output_valid" -> outputVisibleValid.asUInt.orR,
    "output_fire" -> PopCount(io.out.ibuf.map(_.fire)),
    "output_blocked" -> outputBlocked.asUInt,
    "output_empty" -> (!outputVisibleValid.asUInt.orR).asUInt,
    "output_refill_bubble" -> (io.in.fire && !outputVisibleValid.asUInt.orR).asUInt,
    // Count the queue and output register without io.count's over-wide IO type.
    "queue_occupancy" -> (validEntries +& PopCount(outputVisibleValid)),
    "flush" -> flush.asUInt
  ))

  // ========== 断言检查 ==========
  when(do_enq) {
    assert(actual_enq_num <= available_space, "IBuffer overflow!")
  }

  when(loadCount =/= 0.U) {
    assert(loadCount <= validEntries, "IBuffer underflow!")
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
