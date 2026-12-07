package top

import chisel3._
import circt.stage.ChiselStage
import freechips.rocketchip.tilelink._
import org.chipsalliance.cde.config.Parameters
import superscalar._
import superscalar.common._
import superscalar.frontend.icache._
import bus.tilelink._
import freechips.rocketchip.tile.TileKey
import superscalar.tile.SuperscalarTileParams

/**
 * DCCoreTop is a Difftest-free synthesis wrapper around the processor core.
 *
 * It keeps the TileLink memory interfaces as top-level ports and ties off
 * bring-up-only inputs to fixed constants so the design can be synthesized
 * without the simulation-only SimTop/Difftest wrapper.
 */
class DCCoreTop(implicit p: Parameters) extends SSModule {
  private val icacheConfig = ICacheConfig.fromCore(ssParams)

  val io = IO(new Bundle {
    val imem = new TLBundle(SSTileLink.imemBundleParams(icacheConfig.sourceBits))
    val dmem = new TLBundle(SSTileLink.dmemBundleParams(ssParams.idBits))
    val uncacheMem = new TLBundle(SSTileLink.uncacheBundleParams(1))
    val ptwMem = new TLBundle(SSTileLink.ptwBundleParams(1))
  })

  private val core = Module(new Core)

  core.io.imem <> io.imem
  core.io.dmem <> io.dmem
  core.io.uncache_mem <> io.uncacheMem
  core.io.ptw_mem <> io.ptwMem

  core.io.hart_id := 0.U
  core.io.init_pc := "h80000000".U(ssParams.vaddrBitsExtended.W)
  core.io.start := true.B
  core.io.interrupts := 0.U.asTypeOf(core.io.interrupts)
  core.io.time.valid := false.B
  core.io.time.bits := 0.U
}

object GenerateDCCoreTop extends App {
  private def parseStorage(args: Array[String]): (StorageType, Array[String]) = {
    val kept = scala.collection.mutable.ArrayBuffer.empty[String]
    var storage: StorageType = StorageType.Reg
    var i = 0
    while (i < args.length) {
      args(i) match {
        case "--sram" =>
          storage = StorageType.Sram
          i += 1
        case "--storage" if i + 1 < args.length =>
          storage = StorageType.parse(args(i + 1))
          i += 2
        case value if value.startsWith("--storage=") =>
          storage = StorageType.parse(value.substring("--storage=".length))
          i += 1
        case value =>
          kept += value
          i += 1
      }
    }
    (storage, kept.toArray)
  }

  private def parseTargetDir(args: Array[String]): String = {
    val flag = "--target-dir"
    args.sliding(2).collectFirst {
      case Array(`flag`, dir) => dir
    }.orElse(args.collectFirst {
      case arg if arg.startsWith(s"$flag=") => arg.substring(flag.length + 1)
    }).getOrElse("build/dc_core")
  }

  val (coreConfig, configArgs) = SSCoreConfigs.parseArgs(args)
  val (storageType, _) = parseStorage(configArgs)
  val coreParams = SSCoreConfigs(coreConfig, SSCoreParams(storageType = storageType))
  implicit val p: Parameters = Parameters.empty.alterPartial {
    case SSCoreParamsKey => coreParams
    case TileKey => SuperscalarTileParams()
  }

  val outputDir = parseTargetDir(args)
  val startTime = System.currentTimeMillis()

  val verilog = ChiselStage.emitSystemVerilog(
    new DCCoreTop,
    firtoolOpts = Array(
      "-disable-all-randomization",
      "-strip-debug-info",
      "--lowering-options=disallowLocalVariables,noAlwaysComb",
    )
  )

  val cleanedVerilog = verilog
    .split("\n")
    .iterator
    .takeWhile(line => !line.contains("firrtl_black_box_resource_files.f"))
    .filterNot { line =>
      val trimmed = line.trim
      trimmed.contains("`include") && trimmed.contains("layers-") && trimmed.contains("Verification")
    }
    .mkString("\n")

  val dir = new java.io.File(outputDir)
  if (!dir.exists()) {
    dir.mkdirs()
  }

  val outputFile = s"$outputDir/DCCoreTop.sv"
  val writer = new java.io.PrintWriter(outputFile)
  writer.write(cleanedVerilog)
  writer.close()

  val endTime = System.currentTimeMillis()
  val duration = (endTime - startTime) / 1000.0
  val ssParams = p(SSCoreParamsKey)

  println("=" * 60)
  println("  DCCoreTop Generation")
  println("=" * 60)
  println(s"Output:       $outputFile")
  println(s"Elapsed:      ${duration}s")
  println(s"Fetch Width:  ${ssParams.fetchWidth}")
  println(s"Decode Width: ${ssParams.decodeWidth}")
  println(s"Issue Width:  ${ssParams.issueWidth}")
  println(s"Commit Width: ${ssParams.commitWidth}")
  println(s"Core Config:  $coreConfig")
  println(s"Storage:     ${storageType match {
    case StorageType.Reg => "reg"
    case StorageType.Sram => "sram"
  }}")
  println("=" * 60)
}
