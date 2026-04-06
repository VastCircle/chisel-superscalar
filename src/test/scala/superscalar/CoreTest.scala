package superscalar

import chisel3.stage.ChiselStage
import org.chipsalliance.cde.config.Parameters
import org.scalatest.flatspec.AnyFlatSpec
import superscalar.common.SSCoreConfig

class CoreTest extends AnyFlatSpec {
  implicit val p: Parameters = new SSCoreConfig().toInstance

  behavior of "Core"

  it should "elaborate with the current top-level interfaces" in {
    ChiselStage.emitCHIRRTL(new Core)
    succeed
  }
}
