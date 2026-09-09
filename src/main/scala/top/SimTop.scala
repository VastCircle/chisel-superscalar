package top

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import difftest._
import chisel3.stage.ChiselGeneratorAnnotation
import superscalar._
import bus.tilelink._
import org.chipsalliance.diplomacy.lazymodule.LazyModule
import superscalar.system.SimPrintIO
import freechips.rocketchip.tile.{TileKey, TileInterrupts}
import superscalar.tile.SuperscalarTileParams


// import ced for circt.stage in Chisel 7.0.0
// Use chisel3.emitSystemVerilog or chisel3.emitVerilog instead

/**
 * SimTop - Top-level simulation module for Difftest integration
 * 
 * This module wraps the processor core and provides the interface required by Difftest.
 * It implements HasDiffTestInterfaces to work with DifftestModule.top.
 * 
 * Key features:
 * 1. Instantiates the processor core
 * 2. Connects memory interfaces (instruction and data memory)
 * 3. Exposes clock and reset signals
 * 4. Provides initialization interface
 * 5. Optionally connects UART (if implemented)
 * 
 * Usage:
 *   The SimTop module should be generated using DifftestModule.top:
 *   ```
 *   val simTop = DifftestModule.top(new SuperscalarCore)
 *   ```
 */
class SuperscalarSim(implicit p: Parameters) extends SSModule with HasDiffTestInterfaces {
  override def cpuName: Option[String] = Some("SuperscalarCore")
  val simPrint = IO(Output(new SimPrintIO)).suggestName("sim_print")
  
  // ========== Memory Interfaces ==========
  // Instruction memory interface
  // val imem = IO(new MemIO)
  
  // Data memory interface (TODO: connect when LSU is implemented)
  // val dmem = IO(new MemIO)
  

  val initPC_internal = WireDefault("h80000000".U(64.W))  // Default reset vector
  val start_internal = WireDefault(true.B)                 // Start immediately after reset
  
  // ========== Optional UART Interface ==========
  // TODO: Connect UART when implemented

  
  
  // ========== Instantiate Core ==========
  val core = Module(new Core)
  
  // Connect initialization signals (use internal defaults)
  core.io.hartId := 0.U
  core.io.initPC := initPC_internal
  core.io.start := start_internal
  core.io.interrupts := 0.U.asTypeOf(core.io.interrupts)
  core.io.time.valid := false.B
  core.io.time.bits := 0.U

  val fabric = Module(LazyModule(new SuperscalarTLBusFabric).module)
  core.io.imem <> fabric.io.imem
  core.io.dmem <> fabric.io.dmem
  core.io.uncacheMem <> fabric.io.uncacheMem
  core.io.ptwMem <> fabric.io.ptwMem
  simPrint.valid := fabric.io.simPrint.valid
  simPrint.ch := fabric.io.simPrint.ch

  // TODO: Connect UART when implemented
  // uart.tx := true.B  // Default high
  
  // ========== Connect Top-Level IOs for Difftest ==========
  override def connectTopIOs(difftest: DifftestTopIO): Seq[Data] = {
    difftest.uart := DontCare
    difftest.uart.out.valid := simPrint.valid
    difftest.uart.out.ch := simPrint.ch
    difftest.uart.in.valid := false.B
    Seq.empty
  }
  
  // Note: The Difftest SimTop wrapper will connect clock and reset automatically
  // when it instantiates this module using Module(cpuGen)

}

/**
 * Generate SimTop with Difftest integration
 */
object GenerateSimTop extends App {
  private def parseTargetDir(args: Array[String]): String = {
    val flag = "--target-dir"
    args.sliding(2).collectFirst {
      case Array(`flag`, dir) => dir
    }.orElse(args.collectFirst {
      case arg if arg.startsWith(s"$flag=") => arg.substring(flag.length + 1)
    }).getOrElse("build")
  }

  // Parse command-line arguments for Difftest configuration
  val (chiselArgs, firtoolOpts) = DifftestModule.parseArgs(args)
  
  // Use default configuration
  implicit val p: Parameters = Parameters.empty.alterPartial({
    case SSCoreParamsKey => SSCoreParams()
    case TileKey => SuperscalarTileParams()
  })
  
  val ssParams = p(SSCoreParamsKey)

  println("=" * 60)
  println("  SimTop Generation for Difftest")
  println("=" * 60)
  println()
  println("Configuration:")
  println(s"  - XLEN:          ${ssParams.xlen}")
  println(s"  - Fetch Width:   ${ssParams.fetchWidth}")
  println(s"  - Decode Width:  ${ssParams.decodeWidth}")
  println(s"  - Issue Width:   ${ssParams.issueWidth}")
  println(s"  - Commit Width:  ${ssParams.commitWidth}")
  println(s"  - FTQ Size:      ${ssParams.ftqSize}")
  println(s"  - ROB Entries:   ${ssParams.robEntries}")
  println(s"  - Phys Regs:     ${ssParams.numPregs}")
  println()
  
  // Generate SimTop using DifftestModule.top
  // This will automatically collect all Difftest probes and create the proper wrapper
  val startTime = System.currentTimeMillis()
  
  // Note: Using chisel3.emitVerilog for Chisel 7.0.0 compatibility
  // For Chisel 7.3.0+, use circt.stage.ChiselStage.emitSystemVerilog
  val verilog = chisel3.emitVerilog(
    DifftestModule.top(new SuperscalarSim)
  )


  // (new ChiselStage).execute(firrtlOpts, Seq(ChiselGeneratorAnnotation(gen)) ++ firtoolOptions)

  
  val endTime = System.currentTimeMillis()
  val duration = (endTime - startTime) / 1000.0
  
  // Post-process Verilog for Verilator:
  // 1. Remove verification layer includes that are not available in this flow.
  // 2. Drop the trailing blackbox resource manifest block; Verilator treats the bare
  //    file names as invalid SystemVerilog statements.
  val cleanedLines = verilog.split("\n").iterator.takeWhile { line =>
    !line.contains("""FILE "firrtl_black_box_resource_files.f"""")
  }.filterNot { line =>
    val trimmed = line.trim
    trimmed.contains("`include") && trimmed.contains("layers-") && trimmed.contains("Verification")
  }.toSeq
  val cleanedVerilog = cleanedLines.mkString("\n")
  
  // Save to file
  val outputDir = parseTargetDir(args)
  val file = new java.io.File(outputDir)
  if (!file.exists()) {
    file.mkdirs()
  }
  
  val outputFile = s"$outputDir/SimTop.sv"
  val writer = new java.io.PrintWriter(outputFile)
  writer.write(cleanedVerilog)
  writer.close()
  
  println("=" * 60)
  println(s"✓ SimTop generation completed in ${duration}s")
  println(s"✓ Output: $outputFile")
  println(s"✓ Size: ${verilog.length / 1024} KB")
  println("=" * 60)
  println()
  
  println("Next steps:")
  println("  1. Build Verilator simulator with Difftest:")
  println("     cd sim && make -C ../difftest emu EMU_TOP=SimTop")
  println()
  println("  2. Run simulation with test program:")
  println("     ./emu --image=test.bin")
  println()
}

/**
 * Usage examples:
 * 
 * # Basic generation
 * mill superscalar.runMain superscalar.GenerateSimTop
 * 
 * # With Difftest configuration
 * mill superscalar.runMain superscalar.GenerateSimTop --difftest-config config.json
 * 
 * # Exclude specific Difftest modules
 * mill superscalar.runMain superscalar.GenerateSimTop --difftest-exclude "LoadEvent,StoreEvent"
 */
