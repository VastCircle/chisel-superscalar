package superscalar.frontend.BPU

import chisel3._
import chisel3.util._
import superscalar._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._

/**
 * Composer - 分支预测器元数据组合器
 *
 * 参照香山的设计，负责：
 * 1. 预测阶段：将各个子预测器的meta打包成一个大的UInt
 * 2. 更新阶段：将打包的meta拆分，分发给各个子预测器
 *
 * Meta组合顺序：按照预测器在stages中的顺序，从低位到高位拼接
 * 例如：uBTB(8bit) + GShare(12bit) + L1BTB(10bit) = 30bit
 *
 * 更新时反向拆分：从高位到低位依次提取各预测器的meta
 */
class Composer(stages: Seq[PredictorStage])(implicit p: Parameters) extends SSModule {
  val io = IO(new Bundle {
    // 预测阶段：收集各预测器的meta，组合输出
    val predictMetas = Input(Vec(stages.length, UInt(ssParams.bpuMaxMetaLength.W)))
    val composedMeta = Output(UInt(ssParams.bpuMaxMetaLength.W))

    // 更新阶段：接收组合的meta，拆分后分发
    val updateMeta = Input(UInt(ssParams.bpuMaxMetaLength.W))
    val splitMetas = Output(Vec(stages.length, UInt(ssParams.bpuMaxMetaLength.W)))
  })

  // ========== 预测阶段：组合meta ==========
  // 按照stages顺序，从低位到高位拼接各预测器的meta
  // 例如：meta = uBTB_meta | (GShare_meta << uBTB_size) | (L1BTB_meta << (uBTB_size + GShare_size))

  var composedMeta = 0.U(1.W)
  var totalMetaSize = 0

  for (i <- stages.indices) {
    val stage = stages(i)
    val metaSize = stage.predictor.metaSize

    if (metaSize > 0) {
      // 提取当前预测器的meta（只取有效位）
      val currentMeta = io.predictMetas(i)(metaSize - 1, 0)

      // 拼接到组合meta中
      composedMeta = composedMeta | (currentMeta << totalMetaSize)
      totalMetaSize += metaSize
    }
  }

  // 检查总meta大小不超过最大长度
  require(totalMetaSize <= ssParams.bpuMaxMetaLength,
    s"Total meta size ($totalMetaSize) exceeds max length (${ssParams.bpuMaxMetaLength})")

  io.composedMeta := composedMeta

  // ========== 更新阶段：拆分meta ==========
  // 反向拆分：从组合的meta中提取各预测器的meta
  // 按照stages的逆序，从高位到低位提取

  var remainingMeta = io.updateMeta
  var currentOffset = 0

  for (i <- stages.indices) {
    val stage = stages(i)
    val metaSize = stage.predictor.metaSize

    if (metaSize > 0) {
      // 提取当前预测器的meta：从remainingMeta的低位提取metaSize位
      io.splitMetas(i) := remainingMeta(metaSize - 1, 0)

      // 右移，准备提取下一个预测器的meta
      remainingMeta = remainingMeta >> metaSize
    } else {
      // 如果预测器不需要meta，输出0
      io.splitMetas(i) := 0.U
    }
  }

  // ========== 调试信息 ==========
  if (totalMetaSize > 0) {
    // printf(p"[Composer] Total meta size: $totalMetaSize bits\n")
    for (i <- stages.indices) {
      val stage = stages(i)
      if (stage.predictor.metaSize > 0) {
        // printf(p"[Composer] ${stage.name}: ${stage.predictor.metaSize} bits\n")
      }
    }
  }
}

object Composer {
  /**
   * 计算所有预测器的总meta大小
   */
  def getTotalMetaSize(stages: Seq[PredictorStage]): Int = {
    stages.map(_.predictor.metaSize).sum
  }

  /**
   * 获取各预测器的meta偏移量（用于调试）
   */
  def getMetaOffsets(stages: Seq[PredictorStage]): Seq[(String, Int, Int)] = {
    var offset = 0
    stages.map { stage =>
      val name = stage.name
      val size = stage.predictor.metaSize
      val startOffset = offset
      offset += size
      (name, startOffset, size)
    }
  }
}
