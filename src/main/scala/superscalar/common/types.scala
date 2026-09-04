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

  def generatePipeControl(lastFire: Bool, thisFire: Bool, thisFlush: Bool, lastFlush: Bool): Bool = {
    val valid = RegInit(false.B)
    when(thisFlush)(valid := false.B)
      .elsewhen(lastFire && !lastFlush)(valid := true.B)
      .elsewhen(thisFire)(valid := false.B)
    valid
  }

  def generatePipeControl(lastFire: Bool, thisFire: Bool, thisFlush: Bool): Bool = {
    val valid = RegInit(false.B)
    when(lastFire)(valid := true.B)
      .elsewhen(thisFlush)(valid := false.B)
      .elsewhen(thisFire)(valid := false.B)
    valid
  }

  }
