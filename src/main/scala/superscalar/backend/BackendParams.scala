package superscalar.backend

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._

/**
 * Backend Parameters
 * 参照香山的设计，定义后端的配置参数
 */
case class BackendParams(
  // 发射队列参数
  numIssueQueues: Int = 3,        // 发射队列数量（ALU、LSU、BRU）
  issueQueueDepth: Int = 16,      // 发射队列深度

  // 执行单元参数
  numAluExu: Int = 1,             // ALU 执行单元数量
  numLsuExu: Int = 1,             // LSU 执行单元数量
  numLoadPipe: Int = 1,             // LSU 执行单元数量
  numStorePipe: Int = 1,             // LSU 执行单元数量
  numBruExu: Int = 1,             // BRU 执行单元数量
  numCsrExu: Int = 1,             // CSR 执行单元数量
  numMguExu: Int = 1,             // MGU 执行单元数量

  // 寄存器文件参数
  numIntPhysRegs: Int = 64,       // 整数物理寄存器数量
  numIntArchRegs: Int = 32,       // 整数架构寄存器数量
  numIntReadPorts: Int = 6,       // 整数寄存器读端口数量 (3 src * 2 way)
  numIntWritePorts: Int = 4,      // 整数寄存器写端口数量

  // ROB 参数
  robSize: Int = 32,              // ROB 大小

  // 流水线宽度
  decodeWidth: Int = 2,           // 译码宽度
  renameWidth: Int = 2,           // 重命名宽度
  dispatchWidth: Int = 2,         // 分发宽度
  issueWidth: Int = 2,            // 发射宽度
  commitWidth: Int = 2,           // 提交宽度

  // LSU 参数
  loadQueueSize: Int = 8,         // Load Queue 大小
  storeQueueSize: Int = 8,        // Store Queue 大小
  sbufferSize: Int = 4,           // Store Buffer 大小
)(implicit p: Parameters) {

  def numExu = numAluExu + numBruExu + numLoadPipe + numCsrExu + numMguExu

  def numWakeupPorts = numExu  // 唤醒端口数量等于执行单元数量

  // ROB 索引位宽
  def robIdxWidth = log2Ceil(robSize)

  // 物理寄存器索引位宽
  def pregIdxWidth = log2Ceil(numIntPhysRegs)

  // 架构寄存器索引位宽
  def lregIdxWidth = log2Ceil(numIntArchRegs)
}

object BackendParams {
  def apply()(implicit p: Parameters): BackendParams = {
    val ssParams = p(SSCoreParamsKey)
    BackendParams(
      numIssueQueues = 3,
      issueQueueDepth = ssParams.iqDepth,
      numAluExu = ssParams.numALUs,
      numLsuExu = ssParams.numLSUs,
      numBruExu = 1,
      numMguExu = 1,
      numIntPhysRegs = ssParams.numPregs,
      numIntArchRegs = ssParams.numLregs,
      numIntReadPorts = 6,
      numIntWritePorts = 4,
      robSize = ssParams.robEntries,
      decodeWidth = ssParams.decodeWidth,
      renameWidth = ssParams.decodeWidth,
      dispatchWidth = ssParams.decodeWidth,
      issueWidth = ssParams.issueWidth,
      commitWidth = ssParams.commitWidth,
      loadQueueSize = ssParams.loadQueueSize,
      storeQueueSize = ssParams.storeQueueSize,
      sbufferSize = 4  // 默认 4 个 SBuffer 条目
    )
  }
}
