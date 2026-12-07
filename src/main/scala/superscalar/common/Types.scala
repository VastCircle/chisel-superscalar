package superscalar.common

import chisel3._

import org.chipsalliance.cde.config.Parameters



// class SSBundle(implicit val p: Parameters) extends freechips.rocketchip.util.ParameterizedBundle
//   with HasSSCoreParams


// trait HasSSCoreParams extends freechips.rocketchip.tile.HasCoreParameters
// {
//   val ssParams: SSCoreParams = tileParams.core.asInstanceOf[SSCoreParams]

// }
// abstract class SSModule(implicit p: Parameters) extends freechips.rocketchip.tile.CoreModule
//   with HasSSCoreParams

trait HasSSCoreParams extends HasSuperScalarCoreParameter
{
  implicit val p: Parameters
  lazy val ssParams: SSCoreParams = p(SSCoreParamsKey)
}


class SSBundle(implicit val p: Parameters) extends Bundle
    with HasSSCoreParams

class CoreInterruptCause(implicit p: Parameters) extends SSBundle {
  val cause = UInt(ssParams.xlen.W)
}



abstract class SSModule(implicit val p: Parameters) extends Module
    with HasSSCoreParams // with RequireAsyncReset  // Temporarily disabled for Difftest compatibility
    with utility.HasCircularQueuePtrHelper
  {

  def generatePipeControl(last_fire: Bool, this_fire: Bool, this_flush: Bool, last_flush: Bool): Bool = {
    val valid = RegInit(false.B)
    when(this_flush)(valid := false.B)
      .elsewhen(last_fire && !last_flush)(valid := true.B)
      .elsewhen(this_fire)(valid := false.B)
    valid
  }

  def generatePipeControl(last_fire: Bool, this_fire: Bool, this_flush: Bool): Bool = {
    val valid = RegInit(false.B)
    when(last_fire)(valid := true.B)
      .elsewhen(this_flush)(valid := false.B)
      .elsewhen(this_fire)(valid := false.B)
    valid
  }

  }
