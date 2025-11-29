package superscalar.backend

import circt.stage.ChiselStage
import superscalar._

object GenerateBackendTest extends App {
  implicit val config: SuperscalarConfig = SuperscalarConfig()
  
  val verilog = ChiselStage.emitSystemVerilog(
    new BackendTestTop,
    firtoolOpts = Array(
      "-disable-all-randomization",
      "-strip-debug-info"
    )
  )
  
  // 保存到文件
  val outputDir = "generated"
  val file = new java.io.File(outputDir)
  if (!file.exists()) {
    file.mkdirs()
  }
  
  val writer = new java.io.PrintWriter(s"$outputDir/BackendTestTop.sv")
  writer.write(verilog)
  writer.close()
  
  println(s"✓ Verilog generated: $outputDir/BackendTestTop.sv")
}

