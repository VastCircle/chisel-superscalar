package superscalar.frontend

import chisel3._
import chisel3.util._
import superscalar._
import org.chipsalliance.cde.config.Parameters
import utility._
import superscalar.common._
import freechips.rocketchip.regmapper.RegField.w




// 后端重定向信号,重定向不一定是分支信号导致的,目前就先不考虑异常了
class RedirectBundle(implicit p: Parameters) extends SSBundle {

  // val ftqIdx = UInt(log2Ceil(ssParams.ftqSize).W)
  val ftqPtr = new FtqPtr

  val mispredict = Bool()
  val taken      = Bool()                     // which direction did the branch go?
  val cfi_type   = UInt(CFI_SZ.W)
  val uop        = new MicroOp()

  val cfi_idx = UInt(log2Ceil(ssParams.fetchWidth).W)

  val target = UInt(ssParams.vaddrBitsExtended.W) // 目标地址

}


//  ftq 的子队列 
//  1. pc     
//  2. predi  bpu预测的数据
//  3. wb  ifu 写回的数据




/**
 * FTQ Entry - 存储 BPU 预测结果和取指信息
 */
class ftq_pc_entry(implicit p: Parameters) extends SSBundle {

  val startPC       = UInt(ssParams.vaddrBitsExtended.W)  // 取指块起始PC
  val fallThroughPC = UInt(ssParams.vaddrBitsExtended.W)  // 顺序执行的下一个PC
  val fetchMask     = UInt(ssParams.fetchWidth.W)         // 有效指令槽掩码
  val cfi_idx       = Valid(UInt(log2Ceil(ssParams.fetchWidth).W))

}



// class ftq_predi_entry(implicit p: Parameters) extends SSBundle {
//   val cfi_idx   = Valid(UInt(log2Ceil(ssParams.fetchWidth).W)) // 
//   val cfi_taken = Bool()  // 是否跳转
//   val cfi_mispredicted = Bool()
//   val cfi_type = UInt(CFI_SZ.W)
//   val br_mask   = UInt(ssParams.fetchWidth.W)  // 分支指令的掩码
//   val cfi_is_call   = Bool()
//   val cfi_is_ret    = Bool()
//   val cfi_npc_plus4 = Bool()
// }


class FTQWbEntry(implicit p: Parameters) extends SSBundle {
  val pcs = Vec(ssParams.fetchWidth, UInt(ssParams.vaddrBitsExtended.W))
  val brMask = Vec(ssParams.fetchWidth, Bool())  // 分支指令掩码
  
  val jmpInfo = Valid(Vec(3, Bool()))  // [isJalr, isCall, isRet]
  val jmpOffset = UInt(log2Ceil(ssParams.fetchWidth).W)  // 跳转指令在 fetchWidth 中的位置
  val jalTarget = UInt(ssParams.vaddrBitsExtended.W)  // JAL 目标地址
  
  val cfi_idx = Valid(UInt(log2Ceil(ssParams.fetchWidth).W))  // 控制流指令位置
  val inst_mask = UInt(ssParams.fetchWidth.W)  // 有效指令掩码
  
  // 辅助方法：判断是否有各类跳转
  def hasJal = jmpInfo.valid && !jmpInfo.bits(0)
  def hasJalr = jmpInfo.valid && jmpInfo.bits(0)
  def hasCall = jmpInfo.valid && jmpInfo.bits(1)
  def hasRet = jmpInfo.valid && jmpInfo.bits(2)
  
  // 从 IFU 写回数据中提取信息
  def fromIfuWriteback(ifuResp: ftqRespBundle): Unit = {
    val brInfo = ifuResp.brInfo
    
    // 保存 PC 值
    this.pcs := ifuResp.pcs
    
    // 提取分支指令掩码：只有条件分支指令才设置为 true
    this.brMask := VecInit(brInfo.map(br => br.cfi_type === CFI_BR))
    
    // 提取跳转指令信息（JAL/JALR）
    val jmp_mask = VecInit(brInfo.zipWithIndex.map { case (br, i) =>
      ifuResp.inst_mask(i) && (br.cfi_type === CFI_JAL || br.cfi_type === CFI_JALR)
    })
    
    this.jmpInfo.valid := jmp_mask.asUInt.orR
    
    // 使用 ParallelPriorityMux 找到第一个跳转指令的信息
    this.jmpInfo.bits := ParallelPriorityMux(
      jmp_mask,
      brInfo.map(br => VecInit(br.cfi_type === CFI_JALR, br.is_call, br.is_ret))
    )
    
    // 找到第一个跳转指令的位置
    this.jmpOffset := ParallelPriorityEncoder(jmp_mask)
    
    // JAL 目标地址
    this.jalTarget := ifuResp.jalTarget
    
    // 控制流指令位置
    this.cfi_idx := ifuResp.cfi_idx
    
    // 有效指令掩码
    this.inst_mask := ifuResp.inst_mask.asTypeOf(this.inst_mask)
  }
  
  // 将写回信息转换为预译码信息（用于重定向时）
  def toPd(offset: UInt) = {
    require(offset.getWidth == log2Ceil(ssParams.fetchWidth))
    val pd = Wire(new BranchDecodeSignals)
    
    val isBr = brMask(offset)
    val isJalr = offset === jmpOffset && jmpInfo.valid && jmpInfo.bits(0)
    val isJal = offset === jmpOffset && jmpInfo.valid && !jmpInfo.bits(0)
    
    pd.cfi_type := Mux(isJalr, CFI_JALR,
                   Mux(isJal, CFI_JAL,
                   Mux(isBr, CFI_BR, CFI_X)))
    
    pd.is_call := offset === jmpOffset && jmpInfo.valid && jmpInfo.bits(1)
    pd.is_ret := offset === jmpOffset && jmpInfo.valid && jmpInfo.bits(2)
    pd.target := Mux(offset === jmpOffset && isJal, jalTarget, 0.U)
    
    pd
  }
}


class FtqPtr(entries: Int) extends CircularQueuePtr[FtqPtr](
      entries
    ) {
  def this()(implicit p: Parameters) = this(p(SSCoreParamsKey).ftqSize)
}

object FtqPtr {
  def apply(f: Bool, v: UInt)(implicit p: Parameters): FtqPtr = {
    val ptr = Wire(new FtqPtr)
    ptr.flag  := f
    ptr.value := v
    ptr
  }
  def inverse(ptr: FtqPtr)(implicit p: Parameters): FtqPtr =
    apply(!ptr.flag, ptr.value)
}


/**
//  * FTQ 分配结果
//  */
// class FTQAllocResp(implicit p:Parameters) extends SSBundle {
//   val valid = Bool()
//   // val ftqIdx = UInt(log2Ceil(ssParams.ftqSize).W)
//   val ftqPtr = new FtqPtr
// }

class FtqToIfuIO(implicit p: Parameters) extends SSBundle {
  // val ftqIdx = UInt(log2Ceil(ssParams.ftqSize).W)
  val ftqPtr = new FtqPtr
  val redirect = Valid(new RedirectBundle)
  val req = Decoupled(new IFURequestBundle)

}


class ftqToIcacheIO(implicit p: Parameters) extends SSBundle {

  val req = Decoupled(new IcacheRequestBundle)
  val redirect = Valid(new RedirectBundle)

}

class UpdateBpuBundle(implicit p: Parameters) extends SSBundle {
  val ftqPtr = new FtqPtr
  val actualTaken = Bool()
  val actualTarget = UInt(ssParams.vaddrBitsExtended.W)
}

class FtqToBpuIO(implicit p: Parameters) extends SSBundle {
  // 有些是直接valid 的 ， 有些是直接传递的
  val ftqPtr = Output(new FtqPtr)
  val redirect = Valid(new RedirectBundle)
  val update = Valid(new UpdateBpuBundle) // 提交的时候更新的
}


class FtqDebugBundle(implicit p: Parameters) extends SSBundle {
  val bpuPtr = new FtqPtr
  val ifuPtr = new FtqPtr
  val commitPtr = new FtqPtr
  val numValid = UInt(log2Ceil(ssParams.ftqSize + 1).W)
  val numFetched = UInt(log2Ceil(ssParams.ftqSize + 1).W)
}


class IFURequestBundle(implicit p: Parameters) extends SSBundle {

  val startPC       = UInt(ssParams.vaddrBitsExtended.W)  // 取指块起始PC
  val fallThroughPC = UInt(ssParams.vaddrBitsExtended.W)  // 顺序执行的下一个PC
  val fetchMask     = UInt(ssParams.fetchWidth.W)         // 有效指令槽掩码
  val cfi_idx       = Valid(UInt(log2Ceil(ssParams.fetchWidth).W)) // 
  
}



class IcacheRequestBundle(implicit p: Parameters) extends SSBundle {

  val startPC       = UInt(ssParams.vaddrBitsExtended.W)  // 取指块起始PC
  val fallThroughPC = UInt(ssParams.vaddrBitsExtended.W)  // 顺序执行的下一个PC
  val fetchMask     = UInt(ssParams.fetchWidth.W)         // 有效指令槽掩码

}


class BPUtoFTQBundle(implicit p: Parameters) extends SSBundle {

  val startPC       = UInt(ssParams.vaddrBitsExtended.W)  // 取指块起始PC
  val fallThroughPC = UInt(ssParams.vaddrBitsExtended.W)  // 顺序执行的下一个PC
  val fetchMask     = UInt(ssParams.fetchWidth.W)         // 有效指令槽掩码

  val cfi_idx   = Valid(UInt(log2Ceil(ssParams.fetchWidth).W)) // 
  

}




/**
 * FTQ - Fetch Target Queue
 * 
 * 解耦 BPU 和 IFU：
 * - BPU 将预测结果写入 FTQ
 * - IFU 从 FTQ 读取目标地址进行取指
 * - 后端执行后更新 FTQ 中的条目
 * 
 * 设计特点：
 * 1. 循环队列，支持乱序提交
 * 2. 每个条目对应一个取指块（fetch block）
 * 3. 支持重定向时清空队列
 */
class FTQ(implicit p: Parameters) extends SSModule()(p) with HasCircularQueuePtrHelper {
  val io = IO(new Bundle {


    val fromBpu = Flipped(Decoupled(new BPUtoFTQBundle))

    val toBpu = new FtqToBpuIO
    
    val toIfu = new FtqToIfuIO
    val toIcache = new ftqToIcacheIO

    val fromIfu = Flipped(Valid(new ftqRespBundle))
    // ========== 后端接口 ==========
    // 后端提交接口
    val fromBackend = Flipped(new BackendtoFrontendIO)

  })

  // ftq表项指针
  val bpuPtr, ifuPtr, ifuWbPtr, commitPtr = RegInit(FtqPtr(false.B, 0.U))

  val valid = RegInit(VecInit(Seq.fill(ssParams.ftqSize)(false.B)))
  val fetched = RegInit(VecInit(Seq.fill(ssParams.ftqSize)(true.B)))
  
  // 计数器
  val validEntries = dontTouch(distanceBetween(bpuPtr, commitPtr))

  dontTouch(commitPtr)
  dontTouch(ifuWbPtr)
  dontTouch(ifuPtr)

  // ftq 和 bpu 的交互
  // ========== BPU 分配 ==========
  // TODO:还有一个条件是有条目可以提交，释放空间后也是有有效空间的
  val canAlloc = validEntries < ssParams.ftqSize.U

  dontTouch(canAlloc)

  // 没有ren 信号，ren 一直使能
  // 理论上ftq 一定要是双端口的 ，因为bpu 写入 ， 和 ftq 读出都是非常频繁的
  val ftq_pc_mem = Module(new SyncDataModuleTemplate(
    new ftq_pc_entry, 
    ssParams.ftqSize, 
    numRead = 2,  // IFU 读取 + BPU 更新读取
    numWrite = 1, // BPU 写入
  ))

  // val ftq_predi_mem = Module(new SyncDataModuleTemplate(
  //   new ftq_predi_entry, 
  //   ssParams.ftqSize, 
  //   numRead = 2,  // IFU 读取 + BPU 更新读取
  //   numWrite = 1, // BPU 写入
  // ))

  val ftq_wb_mem = Module(new SyncDataModuleTemplate(
    new FTQWbEntry, 
    ssParams.ftqSize, 
    numRead = 1,  // 写回读取
    numWrite = 1, // 写回写入
  ))

  // 取指块内部的每一条指令需要有提交状态
  val commitqueue = RegInit(VecInit(Seq.fill(ssParams.ftqSize)(
       VecInit(Seq.fill(ssParams.bankWidth)(false.B)))))


  val redirect = io.fromBackend.redirect

  // val committed = RegInit(VecInit(Seq.fill(ssParams.ftqSize)(false.B)))
  // TODO: 由于sram 内层做了bypass , 所以同一个cycle 的读写能够在下一个cycle 读出有效数据

  // 主要是要更新指针
  io.fromBpu.ready := canAlloc && !redirect.valid  && !RegNext(redirect.valid) 
  io.toBpu.ftqPtr := bpuPtr

  // BUG:后面要处理的重定向信号,和更新信号
  // 目前没有加入预译码导致的flush, 只考虑了后端执行了分支指令导致的flush
  io.toBpu.redirect := io.fromBackend.redirect
  io.toBpu.update := DontCare


  val redirect_bits = RegEnable(redirect.bits, redirect.valid)

  ftq_pc_mem.io.raddr(1) := redirect_bits.ftqPtr.value

  val redirect_entry = ftq_pc_mem.io.rdata(1) // 获取原本的表项

  val new_entry = WireInit(redirect_entry)

  // 当和bpu 成功握手 , 写入相关的表项
  ftq_pc_mem.io.wen(0) := io.fromBpu.fire || RegNext(redirect.valid)
  ftq_pc_mem.io.waddr(0) := Mux(RegNext(redirect.valid), redirect_bits.ftqPtr.value, bpuPtr.value)
  ftq_pc_mem.io.wdata(0) := Mux(RegNext(redirect.valid), redirect_bits.asTypeOf(new ftq_pc_entry), io.fromBpu.bits.asTypeOf(new ftq_pc_entry))

  
  
  // 当和bpu成功握手
  // when(io.fromBpu.fire) {
  //   // 有效值可以统计有多少个
  //   valid(bpuPtr.value) := true.B
  //   fetched(bpuPtr.value) := false.B
  //   // committed(bpuPtr.value) := false.B
  //   bpuPtr := bpuPtr + 1.U
  // }

  // ifu 需要去读取
  // ftq_data_mem.io.raddr(0) := ifuPtr.value
  // val ifuPtr_rdata = ftq_data_mem.io.rdata(0)

  // 读取ftq表项
  // ftq_data_mem.io.raddr(1) := io.bpuUpdate.bits.ftqIdx
  // val bpuUpdateReadData = ftq_data_mem.io.rdata(1)
  val bpu_last_cycle_fire = RegNext(io.fromBpu.fire, init = false.B)
  val bpu_last_cycle_data = RegNext(io.fromBpu.bits, init = 0.U.asTypeOf(new BPUtoFTQBundle))
  val bpu_last_cycle_ptr  = RegNext(bpuPtr)

  val bpu_bypass_fire = bpu_last_cycle_fire && ifuPtr.value === bpu_last_cycle_ptr.value

  // ========== IFU 写回处理 ==========
  val fromIfu = io.fromIfu
  val fromifu_bits = fromIfu.bits
  val fromifu_valid = fromIfu.valid

  // 创建写回数据并填充
  val ifu_wb_data = Wire(new FTQWbEntry)
  ifu_wb_data.fromIfuWriteback(fromifu_bits)
  
  ftq_wb_mem.io.wen(0)   := fromifu_valid
  ftq_wb_mem.io.waddr(0) := fromifu_bits.ftqPtr.value
  ftq_wb_mem.io.wdata(0) := ifu_wb_data

  // BUG:为了通过编译先这么写
  ftq_wb_mem.io.raddr(0) := commitPtr.value

  // 反转一下，先写入
  when (fromifu_valid) {
    commitqueue(fromifu_bits.ftqPtr.value) := ifu_wb_data.inst_mask.asTypeOf(commitqueue(fromifu_bits.ftqPtr.value)).map(~_)
  }


  // 当 IFU 成功取指后，标记该表项为已取指
  when(fromifu_valid) {

  }

  // ========== FTQ 到 IFU 的取指请求 ==========
  // ifuPtr 指向下一个需要取指的表项（已在上面定义）
  
  // 计算下一个 ifuPtr（用于提前读取，支持连续 fire）
  // 如果当前周期 fire，则下一个周期读取 ifuPtr+1；否则读取 ifuPtr
  val next_ifuPtr = Mux(io.toIfu.req.fire, ifuPtr + 1.U, ifuPtr)
  
  // 读取 FTQ 表项数据 - 使用 next_ifuPtr 提前读取下一个条目
  // 注意：SyncDataModuleTemplate 是同步读 SRAM，有 1 周期延迟
  ftq_pc_mem.io.raddr(0) := next_ifuPtr.value
  val ifu_req_entry = ftq_pc_mem.io.rdata(0)


  // 由于 SRAM 读取有 1 周期延迟，需要将判断条件和 ftqPtr 打拍


  // 如果上个周期bpu 刚传输过来当前cycle需要使用的数据 ， 直接bypass 过来

  val toifu_data = Mux(bpu_bypass_fire,bpu_last_cycle_data.asTypeOf(new IFURequestBundle),ifu_req_entry.asTypeOf(new IFURequestBundle))

  val entry_can_send = Wire(Bool())
  
  // TODO:如果是按照读取第二个cycle 就有效来说，这样写就够了
  // 但是如果要让数据在第3个cycle 输出的话 ，现在还差了一点
  when (bpu_bypass_fire) { // bpu输入的数据直接bpyass
    entry_can_send := true.B
  }.otherwise {
    entry_can_send := ifuPtr =/= bpuPtr  // 先试一下， 理论上 ifuPtr 应该落后于 bpuPtr, 在追上 bpu 的时候，就是发送完了
  }

  // 发送请求给 IFU
  // 使用打拍后的信号，确保和 SRAM 读出的数据时序对齐
  io.toIfu.req.valid := entry_can_send && !redirect.valid && !RegNext(redirect.valid)
  io.toIfu.ftqPtr := ifuPtr
  io.toIfu.req.bits := toifu_data


  // BUG: 后面需要处理重定向

  io.toIcache.req.valid := entry_can_send && !redirect.valid && !RegNext(redirect.valid)
  // io.toIcache.bits.ftqPtr := ifuPtr
  io.toIcache.req.bits.fallThroughPC := toifu_data.fallThroughPC
  io.toIcache.req.bits.startPC := toifu_data.startPC
  io.toIcache.req.bits.fetchMask := toifu_data.fetchMask


  dontTouch(io.toIfu)

  // 一个取指块8条指令
  io.fromBackend.commit.map { i => 
    when (i.valid) {
     commitqueue(i.ftqPtr.value)(i.pc(log2Ceil(ssParams.bankWidth),1)) := true.B
    }
  }

  when(commitqueue(commitPtr.value).reduce(_&_)) {
    commitPtr := commitPtr + 1.U
  }

  // 当 IFU 接受请求后，ifuPtr 前进

  // 重定向时需要调整 ifuPtr, 和bpuPtr

  // 当后端触发重定向的时候,更新bpuPtr指针和ifuPtr 指针到重定向指针

  // 重定向 
  // cycle 0 ftq 读取重定向数据 ，更新指针，建立新的表项
  // cycle 1 获取到 原本的entry 
  // cycle 2 写入 新的 entry

  val s0_redirect = redirect.valid 


  when (s0_redirect) {
    ifuPtr := redirect.bits.ftqPtr + 1.U
  }.elsewhen(io.toIfu.req.fire) {
    ifuPtr := ifuPtr + 1.U
  }


  when (s0_redirect) {
    bpuPtr := redirect.bits.ftqPtr + 1.U
  }.elsewhen(io.fromBpu.fire) {
    bpuPtr := bpuPtr + 1.U
  }



  val s1_redirect = RegNext(s0_redirect, false.B)

  new_entry.cfi_idx.valid := redirect.bits.taken
  new_entry.cfi_idx.bits := redirect.bits.cfi_idx


  io.toIfu.redirect.valid := s1_redirect
  io.toIfu.redirect.bits := redirect_bits

  io.toIcache.redirect.valid := s1_redirect
  io.toIcache.redirect.bits := redirect_bits

  val s2_redirect = RegNext(s1_redirect, false.B)

  val s3_redirect = RegNext(s2_redirect, false.B)

  dontTouch(s0_redirect)
  dontTouch(s1_redirect)
  dontTouch(s2_redirect)
  dontTouch(s3_redirect)




}

/**
 * FTQ 配置扩展
 */
object FTQConfig {
  // 推荐的 FTQ 大小
  def defaultSize: Int = 32
  
  // 最小 FTQ 大小（需要能容纳流水线深度）
  def minSize(pipelineDepth: Int): Int = pipelineDepth * 2
}

