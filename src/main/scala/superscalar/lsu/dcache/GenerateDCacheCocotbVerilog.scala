package superscalar.lsu.dcache

import circt.stage.ChiselStage
import org.chipsalliance.cde.config.{Config, Parameters}
import freechips.rocketchip.subsystem.CacheBlockBytes
import superscalar.common._

/**
 * Generate standalone SystemVerilog for cocotb-based DCache verification.
 */
object GenerateDCacheCocotbVerilog extends App {

  val config = new Config((site, here, up) => {
    case SSCoreParamsKey => SSCoreParams()
    case CacheBlockBytes => 64
  })

  implicit val p: Parameters = config.toInstance

  println("Generating Verilog for NonBlockingDCache cocotb target...")

  val verilog = ChiselStage.emitSystemVerilog(
    new NonBlockingDCache(),
    firtoolOpts = Array(
      "-disable-all-randomization",
      "-strip-debug-info",
      "--lowering-options=disallowLocalVariables,noAlwaysComb",
    )
  )

  val cleanedVerilog = verilog.split("\n").filterNot { line =>
    line.trim.contains("`include") && line.contains("layers-") && line.contains("Verification")
  }.mkString("\n")

  val outputDir = "generated/dcache"
  val file = new java.io.File(outputDir)
  if (!file.exists()) {
    file.mkdirs()
  }

  val writer = new java.io.PrintWriter(s"$outputDir/NonBlockingDCache.sv")
  writer.write(cleanedVerilog)
  writer.close()

  println("Verilog generation complete!")
  println("Output file: generated/dcache/NonBlockingDCache.sv")
}
