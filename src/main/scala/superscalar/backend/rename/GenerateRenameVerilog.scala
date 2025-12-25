package superscalar.backend.rename

// import chisel3._
// import chisel3.stage.{ChiselStage, ChiselGeneratorAnnotation}
// import org.chipsalliance.cde.config.Parameters
// import superscalar._

import circt.stage.ChiselStage
import superscalar.common._
import org.chipsalliance.cde.config.{Parameters, Config}
import freechips.rocketchip.tile.{TileKey, TileParams, RocketTileParams}
import freechips.rocketchip.subsystem.{SystemBusKey, CacheBlockBytes}



/**
 * Generate Verilog for Rename module and its submodules for SystemVerilog testing
 */
object GenerateRenameVerilog extends App {

  val config = new Config((site, here, up) => {
    case SSCoreParamsKey => SSCoreParams(
      fetchWidth = 4,
      decodeWidth = 2,
      ftqSize = 16
    )
    case CacheBlockBytes => 64
  })

  implicit val p: Parameters = config.toInstance

  println("Generating Verilog for Rename module...")

    val verilog = ChiselStage.emitSystemVerilog(
    new Rename,
    firtoolOpts = Array(
      "-disable-all-randomization",
      "-strip-debug-info",
      "--lowering-options=disallowLocalVariables,disallowPackedArrays,noAlwaysComb",
    )
  )

  // 后处理：删除 verification layers 的 include（Verilator 不需要）
  val cleanedVerilog = verilog.split("\n").filterNot(line =>
    line.trim.contains("`include") && line.contains("layers-") && line.contains("Verification")
  ).mkString("\n")

  // 保存到文件
  val outputDir = "generated"
  val file = new java.io.File(outputDir)
  if (!file.exists()) {
    file.mkdirs()
  }

  val writer = new java.io.PrintWriter(s"$outputDir/Rename.sv")
  writer.write(cleanedVerilog)
  writer.close()

  println("Verilog generation complete!")
  println("Output directory: generated/rename/")
  println("Main file: generated/rename/Rename.v")
}

/**
 * Generate Verilog for individual submodules for unit testing
 */
// object GenerateRenameSubmodules extends App {
//   implicit val config: Parameters = SuperscalarConfig()

//   println("Generating Verilog for Rename submodules...")

//   // Generate RenameMapTable
//   (new ChiselStage).execute(
//     Array("-X", "verilog", "-td", "generated/rename/submodules"),
//     Seq(ChiselGeneratorAnnotation(() => new RenameMapTable))
//   )

//   // Generate FreeList
//   (new ChiselStage).execute(
//     Array("-X", "verilog", "-td", "generated/rename/submodules"),
//     Seq(ChiselGeneratorAnnotation(() => new FreeList))
//   )

//   // Generate BusyTable
//   (new ChiselStage).execute(
//     Array("-X", "verilog", "-td", "generated/rename/submodules"),
//     Seq(ChiselGeneratorAnnotation(() => new BusyTable))
//   )

//   println("Submodule Verilog generation complete!")
//   println("Output directory: generated/rename/submodules/")
// }
