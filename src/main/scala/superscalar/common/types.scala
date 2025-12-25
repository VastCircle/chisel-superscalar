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

trait HasSSCoreParams 
{
  implicit val p: Parameters
  lazy val ssParams: SSCoreParams = p(SSCoreParamsKey)
}


class SSBundle(implicit val p: Parameters) extends Bundle
    with HasSSCoreParams
    


abstract class SSModule(implicit val p: Parameters) extends Module
    with HasSSCoreParams // with RequireAsyncReset  // Temporarily disabled for Difftest compatibility