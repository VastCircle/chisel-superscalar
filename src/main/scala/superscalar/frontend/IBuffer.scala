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
  val pc = UInt(ssParams.vaddrBitsExtended.W)             // 指令PC
  val ftqPtr = new FtqPtr                  // 来自FTQ的指针
  val exception = Bool()                          // 是否有异常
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
}

/**
 * IBuffer - 指令缓冲区
 *
 * 参考香山设计，简化实现：
 * 1. 在IFU和后端解码单元之间缓冲指令
 * 2. 提供流水线解耦，允许IFU和后端以不同速率工作
 * 3. 处理多条指令的入队和出队
 * 4. 支持flush操作清空缓冲区
 *
 * 简化点：
 * - 去除复杂的跨cacheline处理
 * - 简化的指令对齐逻辑
 * - 不处理RVC压缩指令的展开（假设已在IFU完成）
 * - 简化的异常和MMIO处理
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

  val validEntries = distanceBetween(tail_ptr, head_ptr)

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
  val flush = io.in.bits.flush

  // ========== 入队逻辑 ==========
  // 计算本次可以入队的指令数量
  val in_valid_count = PopCount(io.in.bits.validMask)
  val available_space = ssParams.IbufferSize.U - validEntries
  // TODO: 目前希望保证数据能一次性全部塞进来
  val can_enq = io.in.valid && !full && !flush && in_valid_count <= available_space
  val actual_enq_num = Mux(can_enq,
    Mux(in_valid_count > available_space, available_space, in_valid_count),
    0.U)

  // 将IFU输出的指令写入IBuffer
  // 这个就是写入一连串的inst

  // 理论上var 也是可以用的
  when(can_enq) {
    // var enq_cnt =S 0.U
    val enq_counts = (0 until ssParams.fetchWidth).scanLeft(0.U)((cnt, i) =>
      Mux(io.in.bits.validMask(i) && cnt < actual_enq_num, cnt + 1.U, cnt)
    )

    for (i <- 0 until ssParams.fetchWidth) {
      val should_write = io.in.bits.validMask(i) && (enq_counts(i) < actual_enq_num)

      when(should_write) {
        val write_idx = tail_ptr + enq_counts(i)

        ibuffer(write_idx.value).valid := true.B 
        ibuffer(write_idx.value).inst := io.in.bits.insts(i)
        ibuffer(write_idx.value).pc := io.in.bits.pc(i)
        ibuffer(write_idx.value).ftqPtr := io.in.bits.ftqPtr
        ibuffer(write_idx.value).exception := io.in.bits.exception(i)
        ibuffer(write_idx.value).mmio := io.in.bits.mmio(i)

        // 预测信息：只有最后一条有效指令才可能有跳转预测
        val is_last_valid = (i.U === (in_valid_count - 1.U))
        ibuffer(write_idx.value).predTaken := io.in.bits.predTaken && is_last_valid
        ibuffer(write_idx.value).predTarget := io.in.bits.predTarget
      }
    }
  }

  // 入队握手
  io.in.ready := !full && !flush && in_valid_count <= available_space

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
    val valid = i.U < out_valid_count && !empty  // 有效的时候

    when(valid) {
      io.out.ibuf(i).bits:= ibuffer(read_idx.value)
    }.otherwise {
      io.out.ibuf(i).bits := 0.U.asTypeOf(new IBufEntry)
    }

    io.out.ibuf(i).valid := !empty && !flush && out_valid_count > 0.U

  }

  // 出队握手

  // ========== 指针更新 ==========
  val do_enq = can_enq && actual_enq_num > 0.U
  val do_deq = can_deq && actual_deq_num > 0.U

  when(flush) {
    // Flush：重置所有指针
    head_ptr := 0.U.asTypeOf(head_ptr)
    tail_ptr := 0.U.asTypeOf(tail_ptr)

    // maybe_full := false.B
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

