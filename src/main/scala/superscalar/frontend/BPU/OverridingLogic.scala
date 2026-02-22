// package superscalar.frontend.BPU

// import chisel3._
// import chisel3.util._
// import superscalar._
// import org.chipsalliance.cde.config.Parameters
// import superscalar.common._

// /**
//  * 覆盖预测逻辑
//  * 
//  * 实现覆盖预测器机制：比较不同阶段的预测结果，选择最准确的预测
//  * 
//  * 这是一个辅助类，提供覆盖预测的辅助函数
//  */
// object OverridingLogic {
  
//   /**
//    * 比较两个槽位的预测结果是否不同
//    */
//   def slotPredictionsDiffer(pred1: BranchPrediction, pred2: BranchPrediction): Bool = {
//     pred1.taken =/= pred2.taken || pred1.predicted_pc =/= pred2.predicted_pc
//   }
  
//   /**
//    * 选择最终预测结果（硬件逻辑）- 多槽位版本
//    * 
//    * 策略：为每个槽位独立选择最准确的预测器
//    * 如果某个槽位的后续级与前面级不同，使用后续级的结果
//    * 
//    * @param stagePreds 按阶段编号排序的预测结果序列 (stageNum, valid, response)
//    * @return (最终预测结果, 是否需要重定向)
//    */
//   def selectFinalPrediction(
//     stagePreds: Seq[(Int, Valid[PredictorResponse])]
//   )(implicit p: Parameters): (Valid[PredictorResponse], Bool) = {
//     require(stagePreds.nonEmpty, "至少需要一个预测器阶段")
    
//     val ssParams = p(SSCoreParamsKey)

//     val finalPred = Wire(Valid(new PredictorResponse))
//     val overrideRedirect = Wire(Bool())
    
//     if (stagePreds.length == 1) {
//       // 只有一个预测器，直接返回
//       finalPred := stagePreds.head._2
//       overrideRedirect := false.B
//     } else {
//       // 多个预测器，为每个槽位实现覆盖逻辑
//       val sortedPreds = stagePreds.sortBy(_._1)
      
//       // 为每个槽位选择最终预测
//       val finalPreds = Wire(Vec(ssParams.bankWidth, new BranchPrediction))
//       val slotOverrideRedirects = Wire(Vec(ssParams.bankWidth, Bool()))
      
//       for (slotIdx <- 0 until ssParams.bankWidth) {
//         // 初始化：使用第一个阶段的预测（最快）
//         val stage1Pred = sortedPreds.head._2
//         finalPreds(slotIdx) := Mux(stage1Pred.valid, stage1Pred.bits.preds(slotIdx), 0.U.asTypeOf(new BranchPrediction))
//         slotOverrideRedirects(slotIdx) := false.B
        
//         // 覆盖逻辑：后续级覆盖前面级
//         // Stage 2 覆盖 Stage 1（如果不同）
//         if (sortedPreds.length >= 2) {
//           val stage1SlotPred = sortedPreds(0)._2.bits.preds(slotIdx)
//           val stage2SlotPred = sortedPreds(1)._2.bits.preds(slotIdx)
//           val stage1Valid = sortedPreds(0)._2.valid
//           val stage2Valid = sortedPreds(1)._2.valid
//           val stage2Differs = stage2Valid && stage1Valid && 
//                              slotPredictionsDiffer(stage2SlotPred, stage1SlotPred)
          
//           when(stage2Differs) {
//             finalPreds(slotIdx) := stage2SlotPred
//             slotOverrideRedirects(slotIdx) := true.B
//           }
//         }
        
//         // Stage 3 覆盖 Stage 2（如果不同，优先级最高）
//         if (sortedPreds.length >= 3) {
//           val stage2SlotPred = sortedPreds(1)._2.bits.preds(slotIdx)
//           val stage3SlotPred = sortedPreds(2)._2.bits.preds(slotIdx)
//           val stage2Valid = sortedPreds(1)._2.valid
//           val stage3Valid = sortedPreds(2)._2.valid
//           val stage3Differs = stage3Valid && stage2Valid && 
//                              slotPredictionsDiffer(stage3SlotPred, stage2SlotPred)
          
//           when(stage3Differs) {
//             finalPreds(slotIdx) := stage3SlotPred
//             slotOverrideRedirects(slotIdx) := true.B
//           }
//         }
//       }
      
//       // 构造最终响应
//       finalPred.valid := sortedPreds.head._2.valid
//       finalPred.bits.preds := finalPreds
//       finalPred.bits.ghr := sortedPreds.head._2.bits.ghr
//       finalPred.bits.meta := sortedPreds.head._2.bits.meta
//       // 使用最后一个阶段的stage编号
//       finalPred.bits.stage := sortedPreds.last._2.bits.stage
      
//       // 如果任何槽位需要重定向，则整体需要重定向
//       overrideRedirect := slotOverrideRedirects.reduce(_ || _)
//     }
    
//     (finalPred, overrideRedirect)
//   }
// }
