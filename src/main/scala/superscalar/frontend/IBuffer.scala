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
  val flushFromBpu = Input(new FtqBpuFlushInfo)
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

  val rawValidEntries = distanceBetween(tail_ptr, head_ptr)

  // BPU overrides preserve entries older than the corrected FTQ entry. The
  // FIFO is represented by [head_ptr, tail_ptr), so discard the killed suffix
  // by moving its logical tail to the first killed resident entry.
  val residentKilled = VecInit((0 until ssParams.IbufferSize).map { i =>
    val readPtr = head_ptr + i.U
    val killedByBpu =
      io.flushFromBpu.shouldFlushByStage2(ibuffer(readPtr.value).ftqPtr) ||
        io.flushFromBpu.shouldFlushByStage3(ibuffer(readPtr.value).ftqPtr)
    i.U < rawValidEntries && killedByBpu
  })
  val hasIndexedFlush = residentKilled.asUInt.orR
  val firstKilledOffset = PriorityEncoder(residentKilled.asUInt)
  val effectiveTail = Mux(hasIndexedFlush, head_ptr + firstKilledOffset, tail_ptr)
  val validEntries = distanceBetween(effectiveTail, head_ptr)

  // val maybe_full = RegInit(false.B)                     // 满标志

  // val ptr_match = head_ptr === tail_ptr
  // val empty = ptr_match && !maybe_full
  // val full = ptr_match && maybe_full
  val full = validEntries === ssParams.IbufferSize.U
  val empty = validEntries === 0.U

  // 计算当前缓冲区中的指令数
  // val count = Mux(maybe_full && ptr_match, ssParams.IbufferSize.U,
  //             Mux(tail_ptr >= head_ptr, tail_ptr - head_ptr,
  //               ssParams.IbufferSize.U + tail_ptr - head_ptr))
  val flush = io.flush || io.in.bits.flush
  val inputKilledByBpu = VecInit((0 until ssParams.fetchWidth).map(i =>
    io.flushFromBpu.shouldFlushByStage2(io.in.bits.ftqPtr(i)) ||
      io.flushFromBpu.shouldFlushByStage3(io.in.bits.ftqPtr(i))
  ))
  val inputValidMask = VecInit((0 until ssParams.fetchWidth).map(i =>
    io.in.bits.validMask(i) && !inputKilledByBpu(i)
  ))

  // ========== 入队逻辑 ==========
  // 计算本次可以入队的指令数量
  val in_valid_count = PopCount(inputValidMask)
  val available_space = ssParams.IbufferSize.U - validEntries
  // TODO: 目前希望保证数据能一次性全部塞进来
  val can_enq = io.in.valid && !full && !flush &&
    in_valid_count <= available_space
  val actual_enq_num = Mux(can_enq,
    Mux(in_valid_count > available_space, available_space, in_valid_count),
    0.U)

  // 将IFU输出的指令写入IBuffer
  // 这个就是写入一连串的inst

  // 理论上var 也是可以用的
  when(can_enq) {
    // The prefix count must represent every slot in a fetch packet.  The
    // former untyped 0.U seed inferred a one-bit accumulator, so a packet of
    // four consecutive compressed instructions produced 0, 1, 0, 1 and let
    // later slots overwrite the first two FIFO entries.
    val enqCountWidth = log2Ceil(ssParams.fetchWidth + 1)
    val enq_counts = (0 until ssParams.fetchWidth).scanLeft(0.U(enqCountWidth.W))((cnt, i) =>
      Mux(
        inputValidMask(i) && cnt < actual_enq_num,
        cnt + 1.U(enqCountWidth.W),
        cnt
      )
    )

    for (i <- 0 until ssParams.fetchWidth) {
      val should_write = inputValidMask(i) && (enq_counts(i) < actual_enq_num)

      when(should_write) {
        val write_idx = effectiveTail + enq_counts(i)

        ibuffer(write_idx.value).valid := true.B 
        ibuffer(write_idx.value).inst := io.in.bits.insts(i)
        ibuffer(write_idx.value).isRVC := io.in.bits.isRVC(i)
        ibuffer(write_idx.value).pc := io.in.bits.pc(i)
        ibuffer(write_idx.value).ftqPtr := io.in.bits.ftqPtr(i)
        ibuffer(write_idx.value).ftqOffset := io.in.bits.ftqOffset(i)
        ibuffer(write_idx.value).exception := io.in.bits.exception(i)
        ibuffer(write_idx.value).exceptionCause := io.in.bits.exceptionCause(i)
        ibuffer(write_idx.value).exceptionVaddr := io.in.bits.exceptionVaddr(i)
        ibuffer(write_idx.value).mmio := io.in.bits.mmio(i)

        ibuffer(write_idx.value).predTaken := io.in.bits.predTaken(i)
        ibuffer(write_idx.value).predTarget := io.in.bits.predTarget(i)
      }
    }
  }

  // 入队握手
  io.in.ready := !full && !flush &&
    in_valid_count <= available_space

  // ========== 出队逻辑 ==========
  // 准备输出的指令
  val out_valid_count = Mux(validEntries >= ssParams.decodeWidth.U,
                           ssParams.decodeWidth.U,
                           validEntries)
  
  val harazd = io.out.ibuf.map(i => i.valid && !i.ready).reduce(_ || _)

  // 我希望在这组数据全部都成功握手的时候再deq 换成下一组
  // TODO : 会不会出现一种情况就是前面的本来已经进入下一级流水了，然后ready 为 false 
  // 然后即使后面的都握手成功了，但是还是没有办法deq
  val can_deq = !empty && !harazd && !flush

  val actual_deq_num = Mux(can_deq, out_valid_count, 0.U)


  // 读取指令到输出端口
  // 可能会由于后端太强，前端跟不上
  for (i <- 0 until ssParams.decodeWidth) {
    val read_idx = head_ptr + i.U
    val valid = i.U < out_valid_count 

    // Validity is the consumption qualifier. Keep the resident payload on
    // the output independently of the late valid/flush cone so the indexed
    // flush does not also select every instruction bit before Decode.
    io.out.ibuf(i).bits := ibuffer(read_idx.value)

    io.out.ibuf(i).valid := !empty && !flush && valid

  }

  io.out.frontendIdle := false.B

  // 出队握手

  // ========== 指针更新 ==========
  val do_enq = can_enq && actual_enq_num > 0.U
  val do_deq = can_deq && actual_deq_num > 0.U

  when(flush) {
    // Flush：重置所有指针
    head_ptr := tail_ptr

    // maybe_full := false.B
  }.elsewhen(hasIndexedFlush) {
    // Use the truncated tail even when no enqueue/dequeue happens this cycle.
    // This makes killed entries unreachable on the next cycle.
    head_ptr := head_ptr + actual_deq_num
    tail_ptr := effectiveTail + actual_enq_num
  }.elsewhen(do_enq && do_deq) {
    // 同时入队和出队
    // tail_ptr := (tail_ptr + actual_enq_num) % numEntries.U
    // head_ptr := (head_ptr + actual_deq_num) % numEntries.U
    tail_ptr := tail_ptr + actual_enq_num
    head_ptr := head_ptr + actual_deq_num

    // maybe_full保持不变或根据数量变化更新
    // when(actual_enq_num > actual_deq_num) {
      // maybe_full := ((tail_ptr + actual_enq_num) % numEntries.U) === ((head_ptr + actual_deq_num) % numEntries.U)
    // }.elsewhen(actual_enq_num < actual_deq_num) {
      // maybe_full := false.B
    // }
  }.elsewhen(do_enq) {

    tail_ptr := tail_ptr + actual_enq_num
    // 只入队
    // tail_ptr := (tail_ptr + actual_enq_num) % numEntries.U
    // maybe_full := ((tail_ptr + actual_enq_num) % numEntries.U) === head_ptr
  }.elsewhen(do_deq) {
    head_ptr := head_ptr + actual_deq_num
    // 只出队
    // head_ptr := (head_ptr + actual_deq_num) % numEntries.U
    // maybe_full := false.B
  }

  // ========== 状态输出 ==========
  io.full := full
  io.empty := empty
  io.count := validEntries

  // ========== 断言检查 ==========
  when(do_enq) {
    assert(actual_enq_num <= available_space, "IBuffer overflow!")
  }

  when(do_deq) {
    assert(actual_deq_num <= validEntries, "IBuffer underflow!")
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
