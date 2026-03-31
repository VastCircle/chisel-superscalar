package superscalar.frontend

import chisel3._
import chisel3.util._
import superscalar._
import org.chipsalliance.cde.config.Parameters
import utility.CircularQueuePtr
// import superscalar.frontend.FTQEntry
import utility.DataHoldBypass

import superscalar.common._


class ftqRespBundle(implicit p: Parameters) extends SSBundle {
  val pcs = Vec(ssParams.fetchWidth, UInt(ssParams.vaddrBitsExtended.W))
  val ftqPtr = new FtqPtr               // 来自FTQ的指针
  val brInfo = Vec(ssParams.fetchWidth, new BranchDecodeSignals())  // 预译码信息

  val cfi_idx = Valid(UInt(log2Ceil(ssParams.fetchWidth).W)) // 控制流的位置

  val target = UInt(ssParams.vaddrBitsExtended.W)
  val jalTarget = UInt(ssParams.vaddrBitsExtended.W)

  val inst_mask = Vec(ssParams.fetchWidth, Bool()) // 指令掩码

}

class toIBufferBundle(implicit p: Parameters) extends SSBundle {
  val ftqPtr = new FtqPtr               // 来自FTQ的指针
  val pc = Vec(ssParams.fetchWidth, UInt(ssParams.xlen.W))
  val insts = Vec(ssParams.fetchWidth, UInt(32.W))
  val validMask = UInt(ssParams.fetchWidth.W)
  val predTaken = Bool()
  val predTarget = UInt(ssParams.xlen.W)
  val exception = Vec(ssParams.fetchWidth, Bool())
  val mmio = Vec(ssParams.fetchWidth, Bool())
  val crossPageIPFFix = Bool()


  val flush = Bool()
}

class IFuDebugBundle(implicit p: Parameters) extends SSBundle {
  val fetchCount = UInt(32.W)
  val cacheHits = UInt(32.W)
  val cacheMisses = UInt(32.W)
  val f0_fire = Bool()
  val f1_fire = Bool()
  val f2_fire = Bool()
  val f3_fire = Bool()
  // val preCheckerRedirects = UInt(32.W)
}


  

/**
 * IFU (Instruction Fetch Unit) - 指令取指单元
 * 
 * 
 * 功能：
 * 1. 三级流水线取指：F0(请求) -> F1(地址计算) -> F2(ICache响应) -> F3(预译码)
 * 2. 从 FTQ 获取取指请求
 * 3. 访问 ICache 获取指令
 * 4. 指令预译码和异常检测
 * 5. 将指令发送到 IBuffer
 * 
 * 特点：
 * 1. 支持跨 cacheline 取指
 * 2. 支持 RVC 压缩指令
 * 3. 流水线化设计提高吞吐量
 * 4. 异常处理和 MMU 集成
 * 需要对fetchByte 进行对齐
 */
class IFU(implicit p: Parameters) extends SSModule()(p) {
  val io = IO(new Bundle {
    // ========== FTQ 接口 ==========
    val fromFtq =Flipped(new FtqToIfuIO())
    val ftqResp = ValidIO(new ftqRespBundle)

    // ========== ICache 接口 ==========
    val fromIcache = Flipped(new toIfuIO)
    val toIcache   = new toIcacheIO


    // ========== 输出到 IBuffer ==========
    val toIBuffer = Decoupled(new toIBufferBundle)


    // ========== PreChecker重定向接口 ==========
    // val preCheckerRedirect = Valid(new Bundle {
    //   val ftqIdx = UInt(log2Ceil(ssParams.ftqSize).W)
    //   val target = UInt(ssParams.vaddrBitsExtended.W)
    //   val mispredType = UInt(3.W)
    // })

    // ========== 调试接口 ==========
    val debug = Output(new IFuDebugBundle)
  })

  
  // ========== 常量定义 ==========
  val blockOffBits = 6  // 64 字节 cacheline
  val instBytes = 2     // 指令字节数
  val instOffsetBits = log2Ceil(instBytes)
  
  // ========== 辅助函数 ==========
  def isCrossLineReq(start: UInt, end: UInt): Bool = start(blockOffBits) ^ end(blockOffBits)

  def addrAlign(addr: UInt, bytes: Int): UInt = {
    Cat(addr(ssParams.vaddrBitsExtended - 1, log2Ceil(bytes)), 0.U(log2Ceil(bytes).W))
  }

  def fetchMask(addr: UInt) = {
    val idx = addr(log2Ceil(ssParams.fetchWidth)+log2Ceil(ssParams.coreInstBytes)-1, log2Ceil(ssParams.coreInstBytes))
      ((1 << ssParams.fetchWidth)-1).U << idx
  }

  // 整个fetchWidth地址的对齐
  def fetchAlign(addr: UInt): UInt = addrAlign(addr, ssParams.fetchBytes)

  
  // ========== 流水线控制信号 ==========
  val f0_ready, f1_ready, f2_ready, f3_ready = WireInit(false.B)
  val f0_fire, f1_fire, f2_fire, f3_fire = WireInit(false.B)
  
  // 冲刷信号
  val f0_flush, f1_flush, f2_flush, f3_flush = WireInit(false.B)

  dontTouch(f0_flush)
  dontTouch(f1_flush)
  dontTouch(f2_flush)
  dontTouch(f3_flush)
  dontTouch(f0_ready)
  dontTouch(f1_ready)
  dontTouch(f2_ready)
  dontTouch(f3_ready)
  dontTouch(f0_fire)
  dontTouch(f1_fire)
  dontTouch(f2_fire)
  dontTouch(f3_fire)

  /**
   * ******************************************************************************
   * IFU Stage 0 (F0): FTQ 请求接收
   * - 接收来自 FTQ 的取指请求
   * 
   * ******************************************************************************
   */
  
  val f0_ftq_req = io.fromFtq.req.bits
  val f0_valid = io.fromFtq.req.valid
  val f0_ptr = io.fromFtq.ftqPtr

  f0_fire := f0_valid && f1_ready && io.fromIcache.icacheReady && !f0_flush


  f0_flush := f1_flush

  // ftq实际上是要和f1阶段进行握手的
  io.fromFtq.req.ready := f1_ready && io.fromIcache.icacheReady // TODO : 理论上这里不加icacheReady 没什么问题,因为在顶层也加入了

  io.toIcache.ifuReady := f1_ready
  
  // 计算取指范围
  // 取指范围定义为startPC到 cacheline 的结尾，不进行跨cache line
  // TODO： 先不做跨cache line 取指吧
  // 处理时，应该是对
  val f0_startAddr = f0_ftq_req.startPC
  val f0_fetch_mask = fetchMask(f0_startAddr)
  
  /**
   * ******************************************************************************
   * IFU Stage 1 (F1): ICache 请求发送
   * - 地址计算和对齐, 计算出每个槽位对应的pc值
   * ******************************************************************************
   */

  val f1_valid = generatePipeControl(f0_fire, f1_fire, f1_flush, f0_flush)
  val f1_ftq_req = RegEnable(f0_ftq_req,0.U.asTypeOf(f0_ftq_req),f0_fire)
  val f1_startAddr = RegEnable(f0_startAddr,0.U.asTypeOf(f0_startAddr),f0_fire)
  val f1_fetch_mask = RegEnable(f0_fetch_mask,0.U.asTypeOf(f0_fetch_mask),f0_fire)
  val f1_ptr = RegEnable(f0_ptr, 0.U.asTypeOf(f0_ptr), f0_fire)

  // 计算出每个槽位对应的pc值
  val f1_pcs = VecInit((0 until ssParams.fetchWidth).map(i => fetchAlign(f1_startAddr) + (i * instBytes).U))

  
  f1_fire := f1_valid && f2_ready && !f1_flush
  f1_ready := f1_fire || !f1_valid

  f1_flush := f2_flush

  
  
  /**
   * ******************************************************************************
   * IFU Stage 2 (F2): ICache 响应等待
   * - 等待 ICache 响应
   * - 处理跨 cacheline 的情况
   * ******************************************************************************
   */

  val f2_valid = generatePipeControl(f1_fire, f2_fire, f2_flush, f1_flush)

  val icache_resp_valid = io.fromIcache.icacheResp.valid
  val icache_resp_data = io.fromIcache.icacheResp.bits.data // icache 返回的数据 ，是fetchWidth*16的数据
  val f2_pcs = RegEnable(f1_pcs,0.U.asTypeOf(f1_pcs), f1_fire)
  val f2_fetch_mask = RegEnable(f1_fetch_mask,0.U.asTypeOf(f1_fetch_mask), f1_fire)
  val f2_ftq_req = RegEnable(f1_ftq_req, 0.U.asTypeOf(f1_ftq_req), f1_fire)

  val f2_ptr = RegEnable(f1_ptr, 0.U.asTypeOf(f1_ptr), f1_fire)

  // 存储 icache 响应
  val f2_icache_resp = io.fromIcache.icacheResp

  // 指令和指令的mask
  val f2_inst_mask = VecInit.tabulate(ssParams.fetchWidth)(i => (f2_fetch_mask(i) && icache_resp_valid && (i % 2 == 0).B))


  val f2_inst = VecInit.tabulate(ssParams.fetchWidth)(i =>( 
  if (i == ssParams.fetchWidth - 1) { 0.U(32.W) } else icache_resp_data((i+2)*16-1, i*16))) // 直接按照32bit进行划分


  dontTouch(f2_inst)
  dontTouch(f2_inst_mask)


  // f2阶段和下一阶段的握手需要icache成功返回数据了
  f2_fire := f2_valid && f3_ready && f2_icache_resp.valid && !f2_flush
  f2_ready := f2_fire || !f2_valid

  f2_flush := f3_flush

  // 在f3没有ready 的时候， 也暂停icache 的流水线
  io.toIcache.icacheStop := !f3_ready
 
  
  /**
   * ******************************************************************************
   * IFU Stage 3 (F3): 指令处理和输出
   * - 指令数据处理
   * - 对指令做预译码
   * - 输出到 IBuffer
   * ******************************************************************************
   */
  
  val f3_ftq_req = RegEnable(f2_ftq_req, 0.U.asTypeOf(f2_ftq_req), f2_fire)
  val f3_valid = generatePipeControl(f2_fire, f3_fire, f3_flush, f2_flush)

  val f3_ptr = RegEnable(f2_ptr, 0.U.asTypeOf(f2_ptr), f2_fire)

  // 分支预测的taken 信号
  // 分支预测为跳转
  // 分支预测器的结果有效并且预测为taken
  // TODO:其实这里的valid 换成1个总的也是没问题的 
  // val f3_ftq_req_predicted = f3_ftq_req.bits.predictions.map(i => i.valid && i.bits.taken)


  // f3 的握手实际上就是和 ibuffer 的握手了
  f3_fire := f3_valid && io.toIBuffer.ready && !f3_flush
  f3_ready := f3_fire || !f3_valid
  val f3_inst = RegEnable(f2_inst, 0.U.asTypeOf(f2_inst), f2_fire)
  val f3_inst_mask = RegEnable(f2_inst_mask, 0.U.asTypeOf(f2_inst_mask), f2_fire)
  val f3_pcs = RegEnable(f2_pcs, 0.U.asTypeOf(f2_pcs), f2_fire)

  // ========== 分支预测解码 ==========
  // 对每条有效指令进行预译码，获取分支预测信息
  val f3_brsigs = VecInit((0 until ssParams.fetchWidth).map { i =>
    val bpd_decoder = Module(new BranchDecode)
    bpd_decoder.io.inst := f3_inst(i)
    bpd_decoder.io.pc := f3_pcs(i)
    bpd_decoder.io.out
  })

  f3_flush := io.fromFtq.redirect.valid

  // ========== PreChecker ==========
  // // 在F3阶段进行预检查，及时发现预测错误
  // val preChecker = Module(new PreChecker)

  // preChecker.io.valid := f3_valid
  // preChecker.io.ftqIdx := f3_ftq_req.ftqIdx
  // preChecker.io.pc := f3_pcs
  // preChecker.io.insts := f3_inst
  // preChecker.io.instMask := f3_inst_mask
  // preChecker.io.brDecSigs := f3_brsigs
  // preChecker.io.predictions := f3_ftq_req.ftqEntry.predictions
  // preChecker.io.predTaken := f3_ftq_req.ftqEntry.taken
  // preChecker.io.predTarget := f3_ftq_req.ftqEntry.target

  // val preChecker_resp = preChecker.io.resp

  // // PreChecker重定向输出
  // io.preCheckerRedirect.valid := preChecker_resp.redirect && f3_valid
  // io.preCheckerRedirect.bits.ftqIdx := preChecker_resp.ftqIdx
  // io.preCheckerRedirect.bits.target := preChecker_resp.redirectTarget
  // io.preCheckerRedirect.bits.mispredType := preChecker_resp.mispredType

  // 当PreChecker发现错误预测时，需要flush当前和之前的流水线级
  // 注意：这里只是简单处理，实际应该有更复杂的flush逻辑
  // when(preChecker_resp.redirect) {
  //   f3_flush := true.B
  //   f2_flush := true.B
  //   f1_flush := true.B
  //   f0_flush := true.B
  // }

  // 按顺序找到第一条预测跳转的分支指令
  // 只有当分支预测跳转时，后续指令才会被冲刷
  // 这里现在就认为分支预测器预测的结果是正确的
  // val branch_taken_mask = VecInit((0 until ssParams.fetchWidth).map { i =>
  //   f3_inst_mask(i) && f3_ftq_req_predicted(i) 
  // })




  // val first_branch_idx = PriorityEncoder(branch_taken_mask)
  // val has_branch_taken = branch_taken_mask.asUInt.orR

  // 计算有效指令掩码：只有第一条预测跳转的分支指令之后的指令无效
  // 如果分支指令预测不跳转，后续指令仍然有效
  // TODO: 目前没有加入分支预测器的纠正，所以直接通过分支预测器的预测来决定指令mask
  // 使用 scanLeft 计算每个位置之前是否遇到过 taken 分支
  // init 是去掉了最后一个元素的结果
// 假设 branch_taken_mask = [false, false, true, false]
// scanLeft(false.B)(_ || _) = [false, false, false, true, true]
// .init = [false, false, false, true]
// 所以 before_taken_flags = [false, false, false, true]
// 最终有效位置是前3个，第4个无效（因为第3个是taken分支）
  val cfi_idx_mask = VecInit((0 until ssParams.fetchWidth).map { i =>
    f3_ftq_req.cfi_idx.valid && f3_ftq_req.cfi_idx.bits === i.U
  })

  val before_taken_flags = cfi_idx_mask.scanLeft(false.B)(_ || _).init
  
  // 最终有效掩码：原有效且之前没有遇到 taken 分支
  // 如果遇到taken 了 ， 明显后面的都不能要了
  val f3_final_valid_mask = VecInit(f3_inst_mask.zip(before_taken_flags).map { 
    case (inst_valid, has_taken_before) => inst_valid && !has_taken_before   
  })

  // 获取第一条预测跳转分支的信息
  val f3_pred_taken = f3_ftq_req.cfi_idx.valid 
  val f3_pred_target = Mux(f3_pred_taken, f3_brsigs(f3_ftq_req.cfi_idx.bits).target, 0.U)





  // ========== 异常和 MMIO 处理 ==========
  // 这里暂时假设没有异常和 MMIO，后续可以从 MMU 或 ICache 获取
  val f3_instException = VecInit((0 until ssParams.fetchWidth).map { i => false.B })
  val f3_instMMIO = VecInit((0 until ssParams.fetchWidth).map { i => false.B })

  // ========== 打包数据用于输出 ==========
  val f3_instPC = f3_pcs
  val f3_instData = f3_inst


  // ========== 输出到 IBuffer ==========
  // 保护关键输出信号不被优化
  dontTouch(f3_instData)
  dontTouch(f3_final_valid_mask)
  dontTouch(f3_instPC)
  
  io.toIBuffer.valid := f3_fire
  io.toIBuffer.bits.ftqPtr := f3_ptr
  io.toIBuffer.bits.pc := f3_instPC
  io.toIBuffer.bits.insts := f3_instData
  io.toIBuffer.bits.validMask := f3_final_valid_mask.asUInt
  io.toIBuffer.bits.predTaken := f3_pred_taken
  io.toIBuffer.bits.predTarget := f3_pred_target
  io.toIBuffer.bits.exception := f3_instException
  io.toIBuffer.bits.mmio := f3_instMMIO
  io.toIBuffer.bits.crossPageIPFFix := false.B

  io.toIBuffer.bits.flush := f3_flush


  // ========== wb写回ftq ==========
  val wb_enable  = RegNext(f2_fire && !f2_flush)  && !f3_flush
  val wb_valid   = RegNext(wb_enable, init = false.B)
  val wb_ftq_req = RegEnable(f3_ftq_req, wb_enable)
  // TODO:目前cfi_idx 还是取自分支预测器，后面应该通过预译码获得更为准确的信息
  val wb_cfi_idx = RegEnable(f3_ftq_req.cfi_idx.bits, wb_enable)
  val wb_cfi_taken = RegEnable(f3_ftq_req.cfi_idx.valid, wb_enable)
  val wb_inst_mask = RegEnable(f3_final_valid_mask.asUInt, wb_enable)

  val wb_pcs = RegEnable(f3_pcs, wb_enable)
  val wb_brInfo = RegEnable(f3_brsigs, wb_enable)

  val wb_ptr = RegEnable(f3_ptr, 0.U.asTypeOf(f3_ptr), wb_enable)

  val ftqResp = Wire(new ftqRespBundle)

  ftqResp.pcs := wb_pcs
  ftqResp.ftqPtr := wb_ptr
  ftqResp.brInfo := wb_brInfo
  ftqResp.cfi_idx.valid := wb_valid && wb_cfi_taken
  ftqResp.cfi_idx.bits := wb_cfi_idx
  ftqResp.inst_mask := wb_inst_mask.asBools

  // 这些目前不知道有什么用
  ftqResp.jalTarget := 0.U
  ftqResp.target := 0.U

  io.ftqResp.valid := wb_valid
  io.ftqResp.bits := ftqResp

  
  // ========== 流水线控制 ==========
  // f0_ready := f0_fire || !f0_valid

  // ========== 统计计数器 ==========
  val fetchCount = RegInit(0.U(32.W))
  val cacheHits = RegInit(0.U(32.W))
  val cacheMisses = RegInit(0.U(32.W))
  
  when(f3_fire) {
    fetchCount := fetchCount + 1.U
    when(!f3_instException.asUInt.orR) {
      cacheHits := cacheHits + 1.U
    }.otherwise {
      cacheMisses := cacheMisses + 1.U
    }
  }
  
  // ========== 调试输出 ==========
  io.debug.fetchCount := fetchCount
  io.debug.cacheHits := cacheHits
  io.debug.cacheMisses := cacheMisses
  io.debug.f0_fire := f0_fire
  io.debug.f1_fire := f1_fire
  io.debug.f2_fire := f2_fire
  io.debug.f3_fire := f3_fire
  // io.debug.preCheckerRedirects := preChecker.io.debug.totalRedirects
}
