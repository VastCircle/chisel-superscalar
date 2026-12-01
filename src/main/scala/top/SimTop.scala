package top

import chisel3._
import chisel3.util._
import chisel3.util.experimental.BoringUtils
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import difftest._
import difftest.common.{DifftestPerf, LogPerfControl}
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
  val u280Debug = IO(Output(new U280DebugSignals))
  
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

  val coreDebug = Wire(new BackendDebugSignals)
  BoringUtils.addSink(coreDebug, "superscalar_u280_debug", disableDedup = true)
  val noCommitCycles = RegInit(0.U(32.W))
  val lastCommitPc = RegInit(0.U(64.W))
  when (coreDebug.commitValid) {
    noCommitCycles := 0.U
    lastCommitPc := coreDebug.commitPc
  }.elsewhen (noCommitCycles =/= "hffffffff".U) {
    noCommitCycles := noCommitCycles + 1.U
  }
  u280Debug.backend := coreDebug
  u280Debug.noCommitCycles := noCommitCycles
  u280Debug.lastCommitPc := lastCommitPc
  u280Debug.stallTrigger := noCommitCycles >= (1 << 20).U

  val fabric = Module(LazyModule(new SuperscalarTLBusFabric).module)
  core.io.imem <> fabric.io.imem
  core.io.dmem <> fabric.io.dmem
  core.io.uncacheMem <> fabric.io.uncacheMem
  core.io.ptwMem <> fabric.io.ptwMem
  simPrint.valid := fabric.io.simPrint.valid
  simPrint.ch := fabric.io.simPrint.ch

  val branchPredictionPerf = core.io.branchPredictionPerf
  DifftestPerf("bpu_prediction_requests", branchPredictionPerf.predictionRequests)
  DifftestPerf("bpu_s1_taken_predictions", branchPredictionPerf.s1TakenPredictions)
  DifftestPerf("bpu_s2_overrides", branchPredictionPerf.s2Overrides)
  DifftestPerf("bpu_cfi_resolved", branchPredictionPerf.cfiResolved)
  DifftestPerf("bpu_conditional_resolved", branchPredictionPerf.conditionalResolved)
  DifftestPerf("bpu_direction_mispredicts", branchPredictionPerf.directionMispredicts)
  DifftestPerf("bpu_target_mispredicts", branchPredictionPerf.targetMispredicts)
  DifftestPerf("bpu_total_mispredicts", branchPredictionPerf.totalMispredicts)
  DifftestPerf("bpu_correct_predictions", branchPredictionPerf.correctPredictions)
  DifftestPerf("bpu_conditional_direction_correct", branchPredictionPerf.conditionalDirectionCorrect)

  val perfControl = LogPerfControl()
  val cfiResolvedCounter = RegInit(0.U(64.W))
  val conditionalResolvedCounter = RegInit(0.U(64.W))
  val correctPredictionCounter = RegInit(0.U(64.W))
  val conditionalDirectionCorrectCounter = RegInit(0.U(64.W))
  val nextCfiResolvedCounter = cfiResolvedCounter + branchPredictionPerf.cfiResolved
  val nextConditionalResolvedCounter = conditionalResolvedCounter + branchPredictionPerf.conditionalResolved
  val nextCorrectPredictionCounter = correctPredictionCounter + branchPredictionPerf.correctPredictions
  val nextConditionalDirectionCorrectCounter =
    conditionalDirectionCorrectCounter + branchPredictionPerf.conditionalDirectionCorrect

  cfiResolvedCounter := Mux(perfControl.clean, 0.U, nextCfiResolvedCounter)
  conditionalResolvedCounter := Mux(perfControl.clean, 0.U, nextConditionalResolvedCounter)
  correctPredictionCounter := Mux(perfControl.clean, 0.U, nextCorrectPredictionCounter)
  conditionalDirectionCorrectCounter :=
    Mux(perfControl.clean, 0.U, nextConditionalDirectionCorrectCounter)

  when (perfControl.dump) {
    val overallAccuracy = Mux(
      nextCfiResolvedCounter === 0.U,
      0.U,
      nextCorrectPredictionCounter * 10000.U / nextCfiResolvedCounter
    )
    val conditionalDirectionAccuracy = Mux(
      nextConditionalResolvedCounter === 0.U,
      0.U,
      nextConditionalDirectionCorrectCounter * 10000.U / nextConditionalResolvedCounter
    )
    def decimalChar(value: UInt): UInt = "h30".U(8.W) + value
    def percentageChars(value: UInt): (UInt, UInt, UInt, UInt, UInt) = {
      val space = "h20".U(8.W)
      val hundreds = Mux(value >= 10000.U, decimalChar((value / 10000.U) % 10.U), space)
      val tens = Mux(value >= 1000.U, decimalChar((value / 1000.U) % 10.U), space)
      val ones = decimalChar((value / 100.U) % 10.U)
      val tenths = decimalChar((value / 10.U) % 10.U)
      val hundredths = decimalChar(value % 10.U)
      (hundreds, tens, ones, tenths, hundredths)
    }
    val (overallHundreds, overallTens, overallOnes, overallTenths, overallHundredths) =
      percentageChars(overallAccuracy)
    val (conditionalHundreds, conditionalTens, conditionalOnes, conditionalTenths, conditionalHundredths) =
      percentageChars(conditionalDirectionAccuracy)
    printf(Printable.pack(
      "[BPU_PERF][time=%d] cfi_accuracy=%c%c%c.%c%c%% " +
        "conditional_direction_accuracy=%c%c%c.%c%c%% " +
        "cfi_accuracy_x100=%d conditional_direction_accuracy_x100=%d\n",
      perfControl.timer,
      overallHundreds,
      overallTens,
      overallOnes,
      overallTenths,
      overallHundredths,
      conditionalHundreds,
      conditionalTens,
      conditionalOnes,
      conditionalTenths,
      conditionalHundredths,
      overallAccuracy,
      conditionalDirectionAccuracy
    ))
  }

  // TODO: Connect UART when implemented
  // uart.tx := true.B  // Default high
  
  // ========== Connect Top-Level IOs for Difftest ==========
  override def connectTopIOs(difftest: DifftestTopIO): Seq[Data] = {
    difftest.uart := DontCare
    difftest.uart.out.valid := simPrint.valid
    difftest.uart.out.ch := simPrint.ch
    difftest.uart.in.valid := false.B
    Seq(u280Debug)
  }
  
  // Note: The Difftest SimTop wrapper will connect clock and reset automatically
  // when it instantiates this module using Module(cpuGen)

}

/**
 * Generate SimTop with Difftest integration
 */
object GenerateSimTop extends App {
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
    }).getOrElse("build")
  }

  // Parse command-line arguments for Difftest configuration
  val (coreConfig, coreConfigArgs) = SSCoreConfigs.parseArgs(args)
  val (storageType, filteredArgs) = parseStorage(coreConfigArgs)
  val (chiselArgs, firtoolOpts) = DifftestModule.parseArgs(filteredArgs)
  val coreParams = SSCoreConfigs(coreConfig, SSCoreParams(storageType = storageType))
  
  // Use default configuration
  implicit val p: Parameters = Parameters.empty.alterPartial({
    case SSCoreParamsKey => coreParams
    case TileKey => SuperscalarTileParams()
  })
  
  val ssParams = p(SSCoreParamsKey)

  println("=" * 60)
  println("  SimTop Generation for Difftest")
  println("=" * 60)
  println()
  println("Configuration:")
  println(s"  - Core Profile:  $coreConfig")
  println(s"  - XLEN:          ${ssParams.xlen}")
  println(s"  - Fetch Width:   ${ssParams.fetchWidth}")
  println(s"  - Decode Width:  ${ssParams.decodeWidth}")
  println(s"  - Issue Width:   ${ssParams.issueWidth}")
  println(s"  - Commit Width:  ${ssParams.commitWidth}")
  println(s"  - FTQ Size:      ${ssParams.ftqSize}")
  println(s"  - ROB Entries:   ${ssParams.robEntries}")
  println(s"  - Phys Regs:     ${ssParams.numPregs}")
  println(s"  - Storage:       ${storageType match {
    case StorageType.Reg => "reg"
    case StorageType.Sram => "sram"
  }}")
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
