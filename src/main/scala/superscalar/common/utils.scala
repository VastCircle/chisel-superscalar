package superscalar.common

import chisel3._
import chisel3.util._



// object PipelineUtils {
//   // 工具函数
//   def generatePipeControl(lastFire: Bool, thisFire: Bool, thisFlush: Bool, lastFlush: Bool): Bool = {
//     val valid = RegInit(false.B)
//     when(thisFlush) {
//       valid := false.B
//     }.elsewhen(lastFire && !lastFlush) {
//       valid := true.B
//     }.elsewhen(thisFire) {
//       valid := false.B
//     }
//     valid
//   }

//   // 隐式类放在 object 内部
//   implicit class DecoupledPipeOps[T <: Data](in: DecoupledIO[T]) {
//     def pipe(flush: Bool = false.B, bubble: Bool = false.B): DecoupledIO[T] = {
//       val out = Wire(Decoupled(chiselTypeOf(in.bits)))
//       val fire0 = in.fire
//       val fire1 = out.ready
//       out.valid := generatePipeControl(fire0, fire1, flush, bubble)
//       out.bits := RegEnable(in.bits, fire0)
//       out
//     }
//   }
// }