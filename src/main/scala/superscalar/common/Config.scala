package superscalar.common

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import org.chipsalliance.cde.config.Field
import superscalar.backend.issue._
import superscalar.backend.BackendParams

// 按照2byte 划分bank Width
// fetchWidth 是一个cycle最多取多少条指令, 按照2byte 指令进行划分的
case object SSCoreParamsKey extends Field[SSCoreParams]

/** Selects the implementation used by memory-shaped core arrays.
  *
  * `Reg` is the historical flop implementation. `Sram` uses synchronous
  * memory primitives in simulation/synthesis; a later ASIC flow can replace
  * those primitives with a foundry macro without changing the core interface.
  */
sealed trait StorageType {
  def isSram: Boolean
}

object StorageType {
  case object Reg extends StorageType {
    override val isSram: Boolean = false
  }

  case object Sram extends StorageType {
    override val isSram: Boolean = true
  }

  def parse(value: String): StorageType = value.toLowerCase match {
    case "reg" | "regs" | "register" | "registers" => Reg
    case "sram" | "mem" | "memory"                  => Sram
    case other => throw new IllegalArgumentException(
      s"Unsupported storage type '$other'; expected reg or sram"
    )
  }
}

case class SSCoreParams(
  // Core identity, execution resources and memory queues.
  id: Int = 0,
  xlen: Int = 64,  // 数据位宽
  numWays: Int = 2,  // 发射宽度（2-way superscalar）
  // numPhysRegs: Int = 64,       // 物理寄存器数量
  // numArchRegs: Int = 32,       // 架构寄存器数量
  iqDepth: Int = 2,  // Issue Queue 深度
  robEntries: Int = 32,  // ROB 条目数
  loadQueueSize: Int = 8,  // Load Queue 大小
  storeQueueSize: Int = 8,  // Store Queue 大小
  numALUs: Int = 2,  // ALU 数量
  numLSUs: Int = 1,  // Load/Store Unit 数量

  // Frontend, pipeline widths and instruction granularity.
  fetchWidth: Int = 4,  // 取指宽度
  decodeWidth: Int = 2,  // 译码宽度
  dispatchWidth: Int = 2,  // 分发宽度
  issueWidth: Int = 2,  // 发射宽度
  commitWidth: Int = 2,  // 提交宽度
  ftqSize: Int = 16,  // FTQ 大小（解耦式前端）
  bankWidth: Int = 4,  // 每个set 的bank 宽度（默认等于 fetchWidth，一次取指有多少个bank）
  vaddrBitsExtended: Int = 40,  // 虚拟地址39 位 扩展一位数
  coreInstBytes: Int = 2,
  fetchBytes: Int = 8,
  icacheMSHRs: Int = 2,
  ibufferSize: Int = 32,
  renameWidth: Int = 2,
  // lregSz:Int = 32,
  // pregSz:Int = 128,

  // Architectural and physical registers, plus recovery snapshots.
  numLregs: Int = 32,
  numPregs: Int = 128,
  renameSnapshotNum: Int = 4,

  // Issue queues and writeback capacity.
  issueParams: Seq[IssueParams] = Seq(  // 发射队列的配置 ,内存 ，加减，乘除，浮点指令
    IssueParams(
      issueWidth = 1,
      numEntries = 16,
      iqType = IQ_MEM,
      dispatchWidth = 2,
      numReadPortsPerExu = 2
    ),  // MEM: 地址 + 数据
    IssueParams(
      issueWidth = 5,
      numEntries = 16,
      iqType = IQ_INT,
      dispatchWidth = 2,
      numReadPortsPerExu = 2
    )),  // INT: 2 ALU + 1 BRU + 1 CSR (rs1 + rs2)
    // IssueParams(issueWidth=1, numEntries=16, iqType=IQ_FP, dispatchWidth=2, isFp=true, numReadPortsPerExu=3)),  // FPU: rs1 + rs2 + rs3
  robSize: Int = 32,
  writebackWidth: Int = 6,
  idBits: Int = 5,

  // 分支预测器配置参数
  bpuGShareSize: Int = 1024,  // GShare预测器大小（PHT表项数）
  bpuGHRWidth: Int = 64,  // 全局分支历史寄存器宽度
  bpuPHTSize: Int = 2048,  // PHT模式历史表大小
  bpuMaxMetaLength: Int = 64,  // 预测器元数据最大长度
  bpuEnableStage3: Boolean = true,  // 是否启用Stage 3（PHT预测器）

  // 预测器选择配置（可配置性）
  bpuUseUBTB: Boolean = true,  // 是否使用uBTB（Stage 1）
  bpuUseL1BTB: Boolean = true,  // 是否使用 L1 BTB（Stage 2 地址预测）
  bpuUseGShare: Boolean = true,  // 是否使用GShare（Stage 2 方向预测）
  bpuUsePHT: Boolean = true,  // 是否使用PHT（Stage 3）
  enableSnapshot: Boolean = false,  // 是否启用快照机制
  enableDifftest: Boolean = true,  // 是否实例化 Difftest endpoint
  storageType: StorageType = StorageType.Reg,

)

/** Selectable core profiles. Mega follows BOOM v3's integer window sizes;
  * its memory pipeline remains single issue and special integer units retain
  * their dedicated ports.
  */
object SSCoreConfigs {
  def apply(name: String, base: SSCoreParams = SSCoreParams()): SSCoreParams = name match {
    case "baseline" => base
    case "baseline-ftq32" => base.copy(ftqSize = 32)
    case "three-wide" | "large" => base.copy(
      numWays = 3,
      fetchWidth = 4,
      bankWidth = 4,
      fetchBytes = 8,
      decodeWidth = 3,
      renameWidth = 3,
      dispatchWidth = 3,
      commitWidth = 3,
      issueWidth = 3,
      // Keep the execution cluster at the baseline ALU count while widening
      // the frontend and retirement path to three instructions.
      numALUs = 2,
      numLSUs = 1,

      // In-flight instruction and register capacities.
      robEntries = 96,
      robSize = 96,
      numPregs = 128,
      loadQueueSize = 24,
      storeQueueSize = 24,
      ftqSize = 32,
      ibufferSize = 32,
      enableSnapshot = true,
      issueParams = Seq(
        IssueParams(
          issueWidth = 1,
          numEntries = 20,
          iqType = IQ_MEM,
          dispatchWidth = 3,
          numReadPortsPerExu = 2
        ),
        // Two ALUs + BRU + CSR + MGU share the integer issue queue.
        IssueParams(
          issueWidth = 5,
          numEntries = 24,
          iqType = IQ_INT,
          dispatchWidth = 3,
          numReadPortsPerExu = 2
        )
      ),
      writebackWidth = 6
    )
    // Capacity and backend match three-wide; only the fetch block is wider.
    case "three-wide-fetch8" => apply("three-wide", base).copy(
      fetchWidth = 8,
      bankWidth = 8,
      fetchBytes = 16
    )
    case "mega" => base.copy(
      numWays = 4,
      fetchWidth = 8,
      bankWidth = 8,
      fetchBytes = 16,
      decodeWidth = 4,
      renameWidth = 4,
      dispatchWidth = 4,
      commitWidth = 4,
      issueWidth = 4,
      numALUs = 4,
      numLSUs = 1,

      robEntries = 128,
      robSize = 128,
      numPregs = 128,
      loadQueueSize = 32,
      storeQueueSize = 32,
      ftqSize = 40,
      ibufferSize = 32,
      issueParams = Seq(
        IssueParams(
          issueWidth = 1,
          numEntries = 24,
          iqType = IQ_MEM,
          dispatchWidth = 4,
          numReadPortsPerExu = 2
        ),
        IssueParams(
          issueWidth = 7,
          numEntries = 40,
          iqType = IQ_INT,
          dispatchWidth = 4,
          numReadPortsPerExu = 2
        )
      ),
      writebackWidth = 8
    )
    case other => throw new IllegalArgumentException(s"Unknown core config '$other'; expected baseline, baseline-ftq32, three-wide/large, three-wide-fetch8 or mega")
  }

  def parseArgs(args: Array[String]): (String, Array[String]) = {
    val kept = scala.collection.mutable.ArrayBuffer.empty[String]
    var name = "baseline"
    var i = 0
    while (i < args.length) {
      args(i) match {
        case "--core-config" =>
          require(i + 1 < args.length, "--core-config requires baseline, baseline-ftq32, three-wide/large, three-wide-fetch8 or mega")
          name = args(i + 1)
          i += 2
        case value if value.startsWith("--core-config=") =>
          name = value.substring("--core-config=".length)
          i += 1
        case value =>
          kept += value
          i += 1
      }
    }
    apply(name)
    (name, kept.toArray)
  }
}

trait HasSuperScalarCoreParameter {
  // General Parameter for NutShell
  // val XLEN = if (Settings.get("IsRV32")) 32 else 64
  val XLEN =  64
  val hasMExtension = true
  // val HasCExtension = Settings.get("EnableRVC")
  val hasDiv = true
  // val HasIcache = Settings.get("HasIcache")
  // val HasDcache = Settings.get("HasDcache")
  // val HasITLB = Settings.get("HasITLB")
  // val HasDTLB = Settings.get("HasDTLB")
  val coreAddrBits = 64  // AddrBits is used in some cases
  // val VAddrBits = if (Settings.get("IsRV32")) 32 else 39 // VAddrBits is Virtual Memory addr bits
  val vAddrBits = 39  // VAddrBits is Virtual Memory addr bits
  val pAddrBits = 32  // PAddrBits is Phyical Memory addr bits
  val addrBytes = coreAddrBits / 8  // unused
  val coreDataBits = XLEN
  val dataBytes = coreDataBits / 8
  // val EnableVirtualMemory = if (Settings.get("HasDTLB") && Settings.get("HasITLB")) true else false
  val enablePerfCnt = true
  // Parameter for Argo's OoO backend
  // val EnableMultiIssue = Settings.get("EnableMultiIssue")
  // val EnableOutOfOrderExec = Settings.get("EnableOutOfOrderExec")
  val enableMultiCyclePredictor = false  // false unless a customized condition branch predictor is included
  val enableOutOfOrderMemAccess = false  // enable out of order mem access will improve OoO backend's performance
}

// // 配置参数
// case class SuperscalarConfig(
//   xlen: Int = 64,              // 数据位宽
//   numWays: Int = 2,            // 发射宽度（2-way superscalar）
//   numPhysRegs: Int = 64,       // 物理寄存器数量
//   numArchRegs: Int = 32,       // 架构寄存器数量
//   iqDepth: Int = 16,           // Issue Queue 深度
//   robEntries: Int = 32,        // ROB 条目数
//   loadQueueSize: Int = 8,      // Load Queue 大小
//   storeQueueSize: Int = 8,     // Store Queue 大小
//   numALUs: Int = 2,            // ALU 数量
//   numLSUs: Int = 1,            // Load/Store Unit 数量
//   fetchWidth: Int = 2,         // 取指宽度
//   decodeWidth: Int = 2,        // 译码宽度
//   issueWidth: Int = 2,         // 发射宽度
//   commitWidth: Int = 2,        // 提交宽度
//   ftqSize: Int = 32 ,           // FTQ 大小（解耦式前端）
//   bankWidth: Int = 2,           // 每个set 的bank 宽度（默认等于 fetchWidth，一次取指有多少个bank）
//   vaddrBitsExtended:Int = 40,   // 虚拟地址39 位 扩展一位数
//   coreInstBytes: Int = 2,
//   fetchBytes: Int = 8,
// )

// 指令操作码
object OpCode {
  val width = 7

  val LOAD = "b0000011".U(width.W)
  val STORE = "b0100011".U(width.W)
  val BRANCH = "b1100011".U(width.W)
  val JALR = "b1100111".U(width.W)
  val JAL = "b1101111".U(width.W)
  val OP_IMM = "b0010011".U(width.W)
  val OP = "b0110011".U(width.W)
  val AUIPC = "b0010111".U(width.W)
  val LUI = "b0110111".U(width.W)
  val SYSTEM = "b1110011".U(width.W)
}

// ALU 操作
object AluOp extends ChiselEnum {
  val ADD, SUB, AND, OR, XOR, SLT, SLTU, SLL, SRL, SRA = Value
}

// 功能单元类型
object FUType extends ChiselEnum {
  val ALU, LSU, BRU = Value
}
