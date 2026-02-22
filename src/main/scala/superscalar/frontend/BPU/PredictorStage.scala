package superscalar.frontend.BPU

import chisel3._
import chisel3.util._
import superscalar._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._

/**
 * 预测器阶段抽象类
 * 
 * 封装一个预测器及其在流水线中的位置信息
 * 
 * 
 */
class PredictorStage(
  val stageNum: Int,  // 阶段编号（1, 2, 3...）
  val latency: Int,   // 延迟周期数
  val predictor: BasePredictor  // 预测器实例
)(implicit p: Parameters) {
  
  // 获取预测器IO
  def io: BasePredictorIO = predictor.io
  
  // 获取预测器名称（用于调试）
  def name: String = predictor.getClass.getSimpleName
  
  // 获取复位状态（如果预测器支持）
  def doing_reset: Option[Bool] = {
    predictor match {
      case ubtb: uBTBWrapper => Some(ubtb.io.doing_reset)
      case _ => None
    }
  }
}

/**
 * 预测器工厂
 * 
 * 根据配置参数创建预测器实例
 */
object PredictorFactory {
  
  /**
   * 创建Stage 1预测器（uBTB）
   */
  def createStage1Predictor(implicit p: Parameters): Option[BasePredictor] = {
    val params = p(superscalar.common.SSCoreParamsKey)
    if (params.bpuUseUBTB) {
      Some(Module(new uBTBWrapper))
    } else {
      None
    }
  }
  
  /**
   * 创建Stage 2 方向预测器（GShare）
   */
  def createStage2Predictor(implicit p: Parameters): Option[BasePredictor] = {
    val params = p(superscalar.common.SSCoreParamsKey)
    if (params.bpuUseGShare) {
      Some(Module(new GShareWrapper))
    } else {
      None
    }
  }
  
  /**
   * 创建Stage 3预测器（PHT）
   */
  // def createStage3Predictor(implicit p: Parameters): Option[BasePredictor] = {
  //   val params = p(superscalar.common.SSCoreParamsKey)
  //   if (params.bpuUsePHT && params.bpuEnableStage3) {
  //     Some(Module(new PHTWrapper))
  //   } else {
  //     None
  //   }
  // }
  
  /**
   * 创建 Stage 2 地址预测器（L1 BTB）
   */
  def createStage2L1BTB(implicit p: Parameters): Option[BasePredictor] = {
    val params = p(superscalar.common.SSCoreParamsKey)
    if (params.bpuUseL1BTB) {
      Some(Module(new L1BTBWrapper))
    } else {
      None
    }
  }
  
  /**
   * 创建所有启用的预测器阶段
   */
  def createPredictorStages(implicit p: Parameters): Seq[PredictorStage] = {
    var stages = Seq[PredictorStage]()
    
    createStage1Predictor.foreach { pred =>
      stages = stages :+ new PredictorStage(1, 1, pred)
    }
    
    // Stage2：先创建 L1 BTB（地址预测），再创建 GShare（方向预测）
    createStage2L1BTB.foreach { pred =>
      stages = stages :+ new PredictorStage(2, 2, pred)
    }
    
    createStage2Predictor.foreach { pred =>
      stages = stages :+ new PredictorStage(2, 2, pred)
    }
    
    // createStage3Predictor.foreach { pred =>
    //   stages = stages :+ new PredictorStage(3, 3, pred)
    // }
    
    stages
  }
}
