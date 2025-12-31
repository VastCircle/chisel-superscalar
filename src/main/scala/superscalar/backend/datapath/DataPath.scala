package superscalar.backend.datapath

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.backend.BackendParams
import superscalar.backend.issue.IssueParams
import superscalar.backend.regfile.{RegisterReadResp, RegFile}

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
class WriteBackReq(implicit p: Parameters) extends SSBundle {
  val pdest = UInt(log2Ceil(ssParams.numPregs).W)
  val data = UInt(ssParams.xlen.W)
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
  
  // 计算 Bypass 源数量
  val numBypassSources = totalWritePorts  // 目前只支持 WriteBack Bypass
  
  val io = IO(new Bundle {
    // ========== 读取接口（来自所有 Issue Queue）==========
    // 使用 MixedVec 支持多个发射队列，每个队列有不同的发射宽度
    // 外层 Vec: 每个发射队列（ALU IQ, LSU IQ, BRU IQ）
    // 内层 Vec: 每个队列的发射端口
    // 
    // Requirements: 5.1, 5.4, 5.5
    // 从发射队列发射过来的指令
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
    
    // ========== 写回接口（来自所有执行单元）==========
    // Requirement 5.2: WHEN 配置执行单元数量 THEN DataPath 模块 SHALL 提供相应数量的写回端口和 Bypass 源
    val writeBack = Vec(totalWritePorts, Flipped(Valid(new WriteBackReq)))
    

    // ========== 调试接口 ==========
    // 在任务 7 中实现完整的调试功能
    // val debug = new DataPathDebugIO
    
    // ========== 刷新信号 ==========
    val flush = Input(Bool())
    
    // ========== Architectural Register Read Interface (for Difftest) ==========
    val archRegRead = Vec(32, new Bundle {
      val addr = Input(UInt(log2Ceil(ssParams.numPregs).W))
      val data = Output(UInt(ssParams.xlen.W))
    })
  })

  // ========== Bypass 网络核心逻辑 ==========
  
  /**
   * getBypassedData - Bypass 网络核心函数
   * 
   * 实现数据前递逻辑，检测 RAW 数据冒险并选择最新的数据源
   * 
   * 功能：
   * 1. 比较源寄存器号与所有 Bypass 源的目的寄存器号
   * 2. 检测 Bypass 命中（地址匹配 + valid 检查）
   * 3. 使用优先级多路选择器选择最高优先级的 Bypass 数据
   * 4. 如果没有 Bypass 命中，返回寄存器文件数据
   * 5. 特殊处理：0 号寄存器永远返回 0，忽略所有 Bypass
   * 
   * 优先级：WriteBack Bypass > RegFile
   * 
   * @param prs 源寄存器号
   * @param regFileData 从寄存器文件读取的数据
   * @param bypassSources Bypass 源列表（按优先级排序）
   * @return 最终选择的数据（Bypass 数据或寄存器文件数据）
   * 
   * Requirements: 3.1, 3.2, 3.3, 3.6
   */
  def getBypassedData(
    prs: UInt,
    regFileData: UInt,
    bypassSources: Seq[Valid[BypassData]]
  ): UInt = {
    // 特殊处理：0 号寄存器永远返回 0，忽略所有 Bypass

      // 检查每个 Bypass 源是否命中
    val bypass_hits = bypassSources.map { bp =>
        bp.valid && bp.bits.pdest === prs && prs =/= 0.U
    }

      // 检查是否有任何 Bypass 命中
    val bypass_valid = bypass_hits.reduce(_ || _)
      
      // 使用优先级多路选择器选择最高优先级的 Bypass 数据
    val bypass_data = PriorityMux(bypass_hits, bypassSources.map(_.bits.data))
      
      // 返回最终数据：如果有 Bypass 命中则使用 Bypass 数据，否则使用寄存器文件数据
    val result = Mux(bypass_valid, bypass_data, regFileData)
    
    result
  }

  // 理论上现在不需要bypass ， 因为没有做推测唤醒  
  /**
   * 聚合所有 Bypass 源
   * 
   * 将 WriteBack 阶段的 Bypass 数据聚合到一个列表中
   * 优先级顺序：WriteBack Bypass（索引 0 到 numExu-1）
   * 
   * Requirements: 3.4
   */
  val bypassSources = Wire(Vec(numBypassSources, Valid(new BypassData)))
  
  // WriteBack Bypass（优先级高）
  for (i <- 0 until totalWritePorts) {
    bypassSources(i).valid := io.writeBack(i).valid
    bypassSources(i).bits.pdest := io.writeBack(i).bits.pdest
    bypassSources(i).bits.data := io.writeBack(i).bits.data
  }
  
  // ========== 实例化 RegFile 子模块 ==========
  
  // 标准寄存器阵列实现
  // 读端口数 = Σ(每个 IQ 的 issueWidth × 3) + 32 (for architectural register export)
  // 写端口数 = numAluExu + numLsuExu + numBruExu
  val numArchRegPorts = 32  // For Difftest architectural register export
  val regFile = Module(new RegFile(
    numReadPorts = totalReadPorts + numArchRegPorts,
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
      val flatIdx = flatPortOffset + portIdx
      val baseRegFilePortIdx = regFilePortOffset + portIdx * numReadPorts
      
      // ========== 生成读地址 ==========
      
      // 所有执行单元都需要 rs1 和 rs2
      regFile.io.readPorts(baseRegFilePortIdx + 0).t0_addr := io.fromIssueQueues(iqIdx)(portIdx).bits.prs1
      regFile.io.readPorts(baseRegFilePortIdx + 1).t0_addr := io.fromIssueQueues(iqIdx)(portIdx).bits.prs2
      
      // 只有 FPU (numReadPorts=3) 需要 rs3
      if (numReadPorts >= 3) {
        regFile.io.readPorts(baseRegFilePortIdx + 2).t0_addr := io.fromIssueQueues(iqIdx)(portIdx).bits.prs3
      }


      
      // ========== 从 RegFile 读取原始数据 ==========
      val t1_rf_rs1_data = regFile.io.readPorts(baseRegFilePortIdx + 0).t1_data
      val t1_rf_rs2_data = regFile.io.readPorts(baseRegFilePortIdx + 1).t1_data
      val t1_rf_rs3_data = if (numReadPorts >= 3) {
        regFile.io.readPorts(baseRegFilePortIdx + 2).t1_data
      } else {
        0.U  // 不需要 rs3 的执行单元，默认为 0
      }

      dontTouch(t1_rf_rs1_data)
      dontTouch(t1_rf_rs2_data)


      val t1_prs1 = RegNext(io.fromIssueQueues(iqIdx)(portIdx).bits.prs1)
      val t1_prs2 = RegNext(io.fromIssueQueues(iqIdx)(portIdx).bits.prs2)
      val t1_prs3 = if (numReadPorts >= 3) {
        RegNext(io.fromIssueQueues(iqIdx)(portIdx).bits.prs3)
      } else {
        0.U  // 不需要 rs3 的执行单元，默认为 0
      }

      val t1_valid = RegNext(io.fromIssueQueues(iqIdx)(portIdx).valid)
      val t1_uop = RegNext(io.fromIssueQueues(iqIdx)(portIdx).bits)

      
      // ========== 应用 Bypass 网络 ==========
      // 使用 getBypassedData 函数检测 RAW 冒险并选择最新数据
      val t1_rs1_data = getBypassedData(t1_prs1, t1_rf_rs1_data, bypassSources)
      val t1_rs2_data = getBypassedData(t1_prs2, t1_rf_rs2_data, bypassSources)
      val t1_rs3_data = if (numReadPorts >= 3) {
        getBypassedData(t1_prs3, t1_rf_rs3_data, bypassSources)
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
      io.fromIssueQueues(iqIdx)(portIdx).ready := io.toExeUnits(iqIdx)(portIdx).ready

    }
  }

  dontTouch(io.toExeUnits)


  
  for (i <- 0 until totalWritePorts) {
    regFile.io.writePorts(i).valid := io.writeBack(i).valid
    regFile.io.writePorts(i).addr := io.writeBack(i).bits.pdest
    regFile.io.writePorts(i).data := io.writeBack(i).bits.data
  }
  
  

  
  // ========== 实现 flush 信号处理 ==========
  
  when (io.flush) {
    // 清空所有读取响应的 valid 信号
    for (iqIdx <- 0 until ssParams.issueParams.length) {
      for (portIdx <- 0 until ssParams.issueParams(iqIdx).issueWidth) {
        io.toExeUnits(iqIdx)(portIdx).valid := false.B
      }
    }
  }
  
  // ========== 配置一致性检查 ==========
  
  // 验证读端口数量配置一致性
  assert(regFile.io.readPorts.length == totalReadPorts + numArchRegPorts,
    s"RegFile read ports (${regFile.io.readPorts.length}) must match total read ports ($totalReadPorts) + arch reg ports ($numArchRegPorts)")
  
  // 验证写端口数量配置一致性
  assert(regFile.io.writePorts.length == totalWritePorts,
    s"RegFile write ports (${regFile.io.writePorts.length}) must match total write ports ($totalWritePorts)")
  
  // 验证 Bypass 源数量配置一致性
  assert(numBypassSources == totalWritePorts,
    s"Bypass sources ($numBypassSources) must match total write ports ($totalWritePorts)")
  
  // 验证 MixedVec 配置一致性
  assert(io.fromIssueQueues.length == ssParams.issueParams.length,
    s"Number of issue queues (${io.fromIssueQueues.length}) must match config (${ssParams.issueParams.length})")
  
  // ========== Architectural Register State Export (for Difftest) ==========
  // Read all 32 architectural registers using dedicated read ports
  // These ports are allocated at the end of the regFile read port array
  // This is done combinationally for Difftest export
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



  
}
