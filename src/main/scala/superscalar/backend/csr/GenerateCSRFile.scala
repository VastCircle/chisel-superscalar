package superscalar.backend.csr

import chisel3._
import circt.stage.ChiselStage
import org.chipsalliance.cde.config.Parameters
import superscalar.common._

/**
 * Generator for CSRFile module
 * Used to verify Verilog generation with DiffCSRState probe
 */
object GenerateCSRFile extends App {
  implicit val p: Parameters = Parameters.empty.alterPartial {
    case SSCoreParamsKey => SSCoreParams()
  }
  
  ChiselStage.emitSystemVerilogFile(
    new CSRFile,
    firtoolOpts = Array("-disable-all-randomization", "-strip-debug-info")
  )
  
  println("CSRFile Verilog generated successfully!")
}
