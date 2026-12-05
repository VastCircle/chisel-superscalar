package superscalar.backend.datapath

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.backend.BackendParams
import superscalar.backend.issue.IssueParams
import superscalar.backend.regfile.{RegisterReadResp, RegFile}
import utility.DataHoldBypass
import superscalar.RedirectBundle

/**
 * DataPath Configuration
 * 
 * 配置参数用于定制 DataPath 模块的行为和资源分配
 * 
 * @param issueWidth 发射宽度（读取端口数）
 * @param writebackWidth 写回宽度（写入端口数）
 * @param numPhysRegs 物理寄存器数量
 * @param xlen 数据位宽
 * @param enableExuBypass 是否启用执行阶段 Bypass
 * @param enableDebug 是否启用调试功能
 * @param enablePipeline 是否在读取后插入流水线寄存器
 * @param regFileImpl 寄存器文件实现方式："reg" 或 "sram"
 */
case class DataPathConfig(
  issueWidth: Int = 2,           // 发射宽度（读取端口数）
  writebackWidth: Int = 2,       // 写回宽度（写入端口数）
  numPhysRegs: Int = 96,         // 物理寄存器数量
  xlen: Int = 64,                // 数据位宽
  enableExuBypass: Boolean = false,  // 是否启用执行阶段 Bypass
  enableDebug: Boolean = false,  // 是否启用调试功能
  enablePipeline: Boolean = false,   // 是否在读取后插入流水线寄存器
  regFileImpl: String = "reg"    // 寄存器文件实现方式："reg" 或 "sram"
)


/**
 * WriteBack Request
 * 
 * 从执行单元发送到 DataPath 的写回请求
 * 包含目的寄存器号和要写入的数据
 * 
 */
class WriteBackReqBundle(implicit p: Parameters) extends SSBundle {
  val pdest = UInt(log2Ceil(ssParams.numPregs).W)
  val data = UInt(ssParams.xlen.W)
  val rob_ptr = new superscalar.backend.rob.RobPtr() // 用于重定向判断
  val debug_pc = UInt(ssParams.vaddrBitsExtended.W)
}

/**
 * Bypass Data
 * 
 * Bypass 网络中传递的数据
 * 包含目的寄存器号和数据值
 * 
 */
class BypassData(implicit p: Parameters) extends SSBundle {
  val pdest = UInt(log2Ceil(ssParams.numPregs).W)
  val data = UInt(ssParams.xlen.W)
  val producerId = UInt(log2Ceil(BackendParams().numExu max 2).W)
  val rob_ptr = new superscalar.backend.rob.RobPtr()
}

/**
 * DataPath Debug IO
 * 
 * 调试接口，提供寄存器文件快照和性能统计信息
 * 

 */
class DataPathDebugIO(config: DataPathConfig)(implicit p: Parameters) extends SSBundle {
  // 寄存器文件快照
  val regFileSnapshot = Output(Vec(config.numPhysRegs, UInt(config.xlen.W)))
  
  // Bypass 命中统计
  val bypassHitCount = Output(UInt(32.W))
  val bypassMissCount = Output(UInt(32.W))
  
  // 读写操作计数
  val readCount = Output(UInt(32.W))
  val writeCount = Output(UInt(32.W))
}

class toExeUnitsIO(implicit p: Parameters) extends SSBundle {
  val uop = new MicroOp()
  val prs1_data = UInt(ssParams.xlen.W)
  val prs2_data = UInt(ssParams.xlen.W)
  val prs3_data = UInt(ssParams.xlen.W) // 只有浮点数需要
}

/**
 * DataPath Module (with MixedVec support for multiple issue queues)
 * 
 * 数据通路模块是处理器后端的核心数据流控制组件
 * 负责管理物理寄存器文件的读写操作、实现数据前递（Bypass）网络
 * 以及协调执行单元与寄存器之间的数据传递
 * 
 * 主要功能：
 * 1. 统一接口：为寄存器读写提供单一入口点
 * 2. 高性能：通过 Bypass 网络减少数据冒险停顿
 * 3. 可配置性：支持不同的发射宽度和写回宽度，支持多个发射队列
 * 4. 可维护性：清晰的模块划分和接口定义
 * 
 * 
 */
class DataPath(implicit p: Parameters) extends SSModule {
  // ========== 获取后端配置参数 ==========
  val backendParams = BackendParams()
  
  // ========== 配置参数验证 ==========
//   require(backendParams.issueParams.nonEmpty, "Must have at least one issue queue")
  require(backendParams.numExu > 0, "Must have at least one execution unit")
  require(backendParams.numIntPhysRegs > 0, "numPhysRegs must be positive")
  
  // 计算总读端口数：Σ(每个 IQ 的 totalReadPorts)
  // 不同类型的执行单元需要不同数量的读端口：
  val totalReadPorts = ssParams.issueParams.map(_.totalReadPorts).sum
  
  // 计算总写端口数：numAluExu + numLsuExu + numBruExu
  val totalWritePorts = backendParams.numExu
  
  // Bypass1 is the final RF write stage. Keep one additional cycle so a
  // fast-woken consumer deferred by issue arbitration can still select data.
  val numBypassSources = totalWritePorts * 2
  
  val io = IO(new Bundle {
    // ========== 读取接口（来自所有 Issue Queue）==========
    // 使用 MixedVec 支持多个发射队列，每个队列有不同的发射宽度
    // 外层 Vec: 每个发射队列（ALU IQ, LSU IQ, BRU IQ）
    // 内层 Vec: 每个队列的发射端口
    // 
    // TODO:先使用MicroOp
    val fromIssueQueues = MixedVec(
      ssParams.issueParams.map { iqParam =>
        Vec(iqParam.issueWidth, Flipped(Decoupled(new MicroOp)))  
      }
    )
    
    // ========== 输出接口（到执行单元）==========
    // 包含 MicroOp 和读取到的源操作数数据（rs1_data, rs2_data, rs3_data）
    val toExeUnits = MixedVec(
      ssParams.issueParams.map { iqParam =>
        Vec(iqParam.issueWidth, Decoupled(new RegisterReadResp))
      }
    )

    val redirect = Input(Valid(new RedirectBundle))
    
    // ========== 写回接口（来自所有执行单元）==========
    val writeBack = Vec(totalWritePorts, Flipped(Valid(new WriteBackReqBundle)))
    
    // ========== 刷新信号 ==========
    // val flush = Input(Bool())
    
    // ========== Architectural Register Read Interface (for Difftest) ==========
    val archRegRead = Vec(32, new Bundle {
      val addr = Input(UInt(log2Ceil(ssParams.numPregs).W))
      val data = Output(UInt(ssParams.xlen.W))
    })
    val commitRegRead = if (ssParams.enableDifftest) Some(Vec(ssParams.commitWidth, new Bundle {
      val addr = Input(UInt(log2Ceil(ssParams.numPregs).W))
      val data = Output(UInt(ssParams.xlen.W))
    })) else None
  })

  // Qualify the final RF port before registering it. A result accepted here
  // drains into the speculative physical RF next cycle, even if a new redirect
  // arrives then. Backend delays completion/wakeup to this write stage and
  // cancels those notifications separately; recovered allocation cannot reuse
  // the destination before this one-cycle pending write has drained.
  val rfWriteBack = Wire(Vec(totalWritePorts, Valid(new WriteBackReqBundle)))
  val rfWriteBack2 = Wire(Vec(totalWritePorts, Valid(new WriteBackReqBundle)))
  for (i <- 0 until totalWritePorts) {
    val wb = io.writeBack(i)
    val accepted = wb.valid && !wb.bits.rob_ptr.needFlush(io.redirect)
    rfWriteBack(i).valid := RegNext(accepted, false.B)
    rfWriteBack(i).bits := RegEnable(wb.bits, accepted)

    val bypass1Accepted = rfWriteBack(i).valid &&
      !rfWriteBack(i).bits.rob_ptr.needFlush(io.redirect)
    rfWriteBack2(i).valid := RegNext(bypass1Accepted, false.B)
    rfWriteBack2(i).bits := RegEnable(rfWriteBack(i).bits, bypass1Accepted)
  }

  // ========== Bypass 网络核心逻辑 ==========
  
  /** Return bypass sources eligible for one renamed operand. */
  def getBypassHits(
    prs: UInt,
    bypassLevel: UInt,
    producerId: UInt,
    producerRobPtr: superscalar.backend.rob.RobPtr,
    bypassSources: Seq[Valid[BypassData]]
  ): Seq[Bool] = {
    bypassSources.zipWithIndex.map { case (bp, idx) =>
      val identityMatch = if (idx < totalWritePorts) {
        bypassLevel === 0.U ||
          (bypassLevel === 1.U && bp.bits.producerId === producerId &&
            bp.bits.rob_ptr === producerRobPtr)
      } else {
        (bypassLevel === 1.U || bypassLevel === 2.U) &&
          bp.bits.producerId === producerId &&
          bp.bits.rob_ptr === producerRobPtr
      }
      bp.valid && bp.bits.pdest === prs && prs =/= 0.U && identityMatch
    }
  }

  def getBypassData(
    hits: Seq[Bool],
    bypassSources: Seq[Valid[BypassData]]
  ): UInt = {
    // Preserve the RegFile's last-write-port-wins behavior for an illegal
    // same-pdest collision, while keeping Bypass1 ahead of the older Bypass2.
    val bypass1Hits = hits.take(totalWritePorts).reverse
    val bypass2Hits = hits.drop(totalWritePorts).reverse
    val bypass1Data = bypassSources.take(totalWritePorts).reverse.map(_.bits.data)
    val bypass2Data = bypassSources.drop(totalWritePorts).reverse.map(_.bits.data)
    PriorityMux(bypass1Hits ++ bypass2Hits, bypass1Data ++ bypass2Data)
  }

  // 理论上现在不需要bypass ， 因为没有做推测唤醒  
  /**
   * 聚合所有 Bypass 源
   * 
   * 将 WriteBack 阶段的 Bypass 数据聚合到一个列表中
   * 优先级顺序：WriteBack Bypass（索引 0 到 numExu-1）
   * 
   */
  val bypassSources = Wire(Vec(numBypassSources, Valid(new BypassData)))

  dontTouch(bypassSources)
  
  // Bypass1: newest result in the final RF write stage. It has priority over
  // the retained Bypass2 value if both levels match the same physical source.
  for (i <- 0 until totalWritePorts) {
    val wb = rfWriteBack(i)
    val flush = wb.bits.rob_ptr.needFlush(io.redirect)
    bypassSources(i).valid := wb.valid && !flush
    bypassSources(i).bits.pdest := wb.bits.pdest
    bypassSources(i).bits.data := wb.bits.data
    bypassSources(i).bits.producerId := i.U
    bypassSources(i).bits.rob_ptr := wb.bits.rob_ptr

    val wb2 = rfWriteBack2(i)
    val flush2 = wb2.bits.rob_ptr.needFlush(io.redirect)
    val idx = totalWritePorts + i
    bypassSources(idx).valid := wb2.valid && !flush2
    bypassSources(idx).bits.pdest := wb2.bits.pdest
    bypassSources(idx).bits.data := wb2.bits.data
    bypassSources(idx).bits.producerId := i.U
    bypassSources(idx).bits.rob_ptr := wb2.bits.rob_ptr
  }
  
  // ========== 实例化 RegFile 子模块 ==========
  
  // 标准寄存器阵列实现
  // 读端口数 = Σ(每个 IQ 的 issueWidth × 3) + 32 (for architectural register export)
  // 写端口数 = numAluExu + numLsuExu + numBruExu
  val numArchRegPorts = 32  // For Difftest architectural register export
  val numCommitRegPorts = if (ssParams.enableDifftest) ssParams.commitWidth else 0
  val regFile = Module(new RegFile(
    numReadPorts = totalReadPorts + numArchRegPorts + numCommitRegPorts,
    numWritePorts = totalWritePorts
  ))
  
  // ========== 扁平化 MixedVec 接口 ==========
  
  // ========== 计算每个发射队列在扁平化数组中的起始索引 ==========
  // 用于将 MixedVec 映射到一维数组
  val iqPortOffsets = ssParams.issueParams.scanLeft(0)((acc, iq) => acc + iq.issueWidth).dropRight(1)
  
  // ========== 计算每个发射队列在 RegFile 读端口数组中的起始索引 ==========
  // 根据每个队列的 totalReadPorts 累加
  val iqRegFilePortOffsets = ssParams.issueParams.scanLeft(0)((acc, iq) => acc + iq.totalReadPorts).dropRight(1)
  
  // ========== 计算总发射宽度 ==========
  val totalIssueWidth = ssParams.issueParams.map(_.issueWidth).sum
  
  // ========== 连接读取路径（Issue Queue → DataPath → RegFile → Bypass → Response） ==========
  
  // 遍历每个发射队列
  for ((iqParam, iqIdx) <- ssParams.issueParams.zipWithIndex) {
    val flatPortOffset = iqPortOffsets(iqIdx)        // 在扁平化数组中的起始索引
    val regFilePortOffset = iqRegFilePortOffsets(iqIdx)  // 在 RegFile 读端口数组中的起始索引
    val numReadPorts = iqParam.numReadPortsPerExu    // 该队列每个执行单元需要的读端口数
    
    // 遍历该队列的每个发射端口（执行单元）
    for (portIdx <- 0 until iqParam.issueWidth) {

      val t0_valid,t1_valid = WireInit(false.B)
      val t0_fire,t1_fire = WireInit(false.B)
      val t0_ready,t1_ready,t2_ready = WireInit(false.B)
      val t0_req = io.fromIssueQueues(iqIdx)(portIdx)
      val t1_req = RegEnable(t0_req.bits, t0_fire)

      val flush0 = t0_req.bits.rob_ptr.needFlush(io.redirect)
      val flush1 = t1_req.rob_ptr.needFlush(io.redirect)

      t0_ready := t1_ready 
      t2_ready := io.toExeUnits(iqIdx)(portIdx).ready
      t1_ready := !t1_valid || t1_fire 
      t0_valid := io.fromIssueQueues(iqIdx)(portIdx).valid

      t0_fire := t0_valid && t1_ready && !flush0
      t1_fire := t1_valid && t2_ready && !flush1

      dontTouch(t0_fire)
      dontTouch(t1_fire)

      t1_valid := generatePipeControl(t0_fire,t1_fire,flush1)


      val flatIdx = flatPortOffset + portIdx
      val baseRegFilePortIdx = regFilePortOffset + portIdx * numReadPorts
      
      // ========== 生成读地址 ==========
      
      // 所有执行单元都需要 rs1 和 rs2
      regFile.io.readPorts(baseRegFilePortIdx + 0).t0_addr := t0_req.bits.prs1
      regFile.io.readPorts(baseRegFilePortIdx + 1).t0_addr := t0_req.bits.prs2
      
      // 只有 FPU (numReadPorts=3) 需要 rs3
      if (numReadPorts >= 3) {
        regFile.io.readPorts(baseRegFilePortIdx + 2).t0_addr := t0_req.bits.prs3
      }


      
      // ========== 从 RegFile 读取原始数据 ==========
      val t1_rf_rs1_data = DataHoldBypass(regFile.io.readPorts(baseRegFilePortIdx + 0).t1_data,RegNext(t0_fire))
      val t1_rf_rs2_data = DataHoldBypass(regFile.io.readPorts(baseRegFilePortIdx + 1).t1_data,RegNext(t0_fire))
      val t1_rf_rs3_data = if (numReadPorts >= 3) {
        DataHoldBypass(regFile.io.readPorts(baseRegFilePortIdx + 2).t1_data,RegNext(t0_fire))
      } else {
        0.U  // 不需要 rs3 的执行单元，默认为 0
      }

      dontTouch(t1_rf_rs1_data)
      dontTouch(t1_rf_rs2_data)


      val t1_prs1 = RegEnable(t0_req.bits.prs1, t0_fire)
      val t1_prs2 = RegEnable(t0_req.bits.prs2, t0_fire)
      val t1_prs3 = if (numReadPorts >= 3) {
        RegEnable(t0_req.bits.prs3, t0_fire)
      } else {
        0.U  // 不需要 rs3 的执行单元，默认为 0
      }
      val t1_uop = RegEnable(t0_req.bits, t0_fire)
      
      // ========== 应用 Bypass 网络 ==========
      // A registered WB bypass can expire while this t1 request is blocked.
      // Capture the selected value once it appears so valid/bits stay stable.
      val t1_rs1_hits = getBypassHits(t1_prs1, t1_uop.prs1_bypass_level,
        t1_uop.prs1_producer_id, t1_uop.prs1_producer_rob_ptr, bypassSources)
      val t1_rs2_hits = getBypassHits(t1_prs2, t1_uop.prs2_bypass_level,
        t1_uop.prs2_producer_id, t1_uop.prs2_producer_rob_ptr, bypassSources)
      val t1_rs1_hit = t1_rs1_hits.reduce(_ || _)
      val t1_rs2_hit = t1_rs2_hits.reduce(_ || _)
      val t1_rs1_bypass = getBypassData(t1_rs1_hits, bypassSources)
      val t1_rs2_bypass = getBypassData(t1_rs2_hits, bypassSources)
      val t1_rs1_bypass_hold = Reg(UInt(ssParams.xlen.W))
      val t1_rs2_bypass_hold = Reg(UInt(ssParams.xlen.W))
      val t1_rs1_bypass_hold_valid = RegInit(false.B)
      val t1_rs2_bypass_hold_valid = RegInit(false.B)

      when (t1_fire || flush1 || t0_fire) {
        t1_rs1_bypass_hold_valid := false.B
        t1_rs2_bypass_hold_valid := false.B
      }.elsewhen (t1_valid && t1_rs1_hit) {
        t1_rs1_bypass_hold := t1_rs1_bypass
        t1_rs1_bypass_hold_valid := true.B
      }
      when (t1_fire || flush1 || t0_fire) {
        t1_rs2_bypass_hold_valid := false.B
      }.elsewhen (t1_valid && t1_rs2_hit) {
        t1_rs2_bypass_hold := t1_rs2_bypass
        t1_rs2_bypass_hold_valid := true.B
      }

      val t1_rs1_data = Mux(t1_rs1_bypass_hold_valid, t1_rs1_bypass_hold,
        Mux(t1_rs1_hit, t1_rs1_bypass, t1_rf_rs1_data))
      val t1_rs2_data = Mux(t1_rs2_bypass_hold_valid, t1_rs2_bypass_hold,
        Mux(t1_rs2_hit, t1_rs2_bypass, t1_rf_rs2_data))
      val t1_rs3_data = if (numReadPorts >= 3) {
        val t1_rs3_hits = getBypassHits(t1_prs3, t1_uop.prs3_bypass_level,
          t1_uop.prs3_producer_id, t1_uop.prs3_producer_rob_ptr, bypassSources)
        val t1_rs3_hit = t1_rs3_hits.reduce(_ || _)
        val t1_rs3_bypass = getBypassData(t1_rs3_hits, bypassSources)
        val t1_rs3_bypass_hold = Reg(UInt(ssParams.xlen.W))
        val t1_rs3_bypass_hold_valid = RegInit(false.B)
        when (t1_fire || flush1 || t0_fire) {
          t1_rs3_bypass_hold_valid := false.B
        }.elsewhen (t1_valid && t1_rs3_hit) {
          t1_rs3_bypass_hold := t1_rs3_bypass
          t1_rs3_bypass_hold_valid := true.B
        }
        Mux(t1_rs3_bypass_hold_valid, t1_rs3_bypass_hold,
          Mux(t1_rs3_hit, t1_rs3_bypass, t1_rf_rs3_data))
      } else {
        0.U  // 不需要 rs3 的执行单元，默认为 0
      }
      
      // ========== 生成读取响应 ==========
      // Requirement 2.3: WHEN 寄存器读取完成 THEN DataPath 模块 SHALL 输出包含 MicroOp 和源操作数数据的响应
      io.toExeUnits(iqIdx)(portIdx).valid := t1_valid
      io.toExeUnits(iqIdx)(portIdx).bits.uop := t1_uop
      io.toExeUnits(iqIdx)(portIdx).bits.prs1_data := t1_rs1_data
      io.toExeUnits(iqIdx)(portIdx).bits.prs2_data := t1_rs2_data
      io.toExeUnits(iqIdx)(portIdx).bits.prs3_data := t1_rs3_data

      
      // ========== 握手信号逻辑 ==========
      io.fromIssueQueues(iqIdx)(portIdx).ready := t0_ready


    }
  }

  dontTouch(io.toExeUnits)



  
  for (i <- 0 until totalWritePorts) {
    regFile.io.writePorts(i).valid := rfWriteBack(i).valid
    regFile.io.writePorts(i).addr := rfWriteBack(i).bits.pdest
    regFile.io.writePorts(i).data := rfWriteBack(i).bits.data
  }
  
  

  

  
  // ========== 配置一致性检查 ==========
  
  // 验证读端口数量配置一致性
  assert(regFile.io.readPorts.length == totalReadPorts + numArchRegPorts + numCommitRegPorts,
    s"RegFile read ports must include issue ($totalReadPorts), arch ($numArchRegPorts), and commit ($numCommitRegPorts) ports")
  
  // 验证写端口数量配置一致性
  assert(regFile.io.writePorts.length == totalWritePorts,
    s"RegFile write ports (${regFile.io.writePorts.length}) must match total write ports ($totalWritePorts)")
  
  // Each EXU writeback contributes one source to each registered bypass level.
  assert(numBypassSources == totalWritePorts * 2,
    s"Bypass sources ($numBypassSources) must cover two levels for $totalWritePorts write ports")
  
  // 验证 MixedVec 配置一致性
  assert(io.fromIssueQueues.length == ssParams.issueParams.length,
    s"Number of issue queues (${io.fromIssueQueues.length}) must match config (${ssParams.issueParams.length})")
  
  // ========== Architectural Register State Export (for Difftest) ==========

  for (i <- 0 until 32) {
    val portIdx = totalReadPorts + i  // Use ports after the issue queue ports
    // Connect the address from the ROB (which gets it from the rename map table)
    regFile.io.readPorts(portIdx).t0_addr := io.archRegRead(i).addr
    // Connect the data output, with special handling for x0
    io.archRegRead(i).data := Mux(
      io.archRegRead(i).addr === 0.U,
      0.U,  // x0 is always 0
      regFile.io.readPorts(portIdx).t1_data
    )
  }

  // Verification-only synchronous reads preserve each commit lane's result,
  // including older writes hidden by a same-group architectural overwrite.
  io.commitRegRead.foreach { ports =>
    for (i <- 0 until ssParams.commitWidth) {
      val port = regFile.io.readPorts(totalReadPorts + numArchRegPorts + i)
      port.t0_addr := ports(i).addr
      ports(i).data := port.t1_data
    }
  }



  
}
