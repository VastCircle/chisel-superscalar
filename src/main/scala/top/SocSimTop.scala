package top

import chisel3._
import chisel3.util._
import chisel3.util.experimental.BoringUtils
import _root_.circt.stage.ChiselStage
import difftest._
import difftest.common.{DifftestPerf, LogPerfControl}
import org.chipsalliance.cde.config.{Config, Parameters}
import org.chipsalliance.diplomacy.lazymodule.LazyModule

import freechips.rocketchip.devices.debug.DebugModuleKey
import freechips.rocketchip.subsystem._
import freechips.rocketchip.system.SimAXIMem
import freechips.rocketchip.util.AsyncResetReg

import superscalar.system.{ExampleSuperscalarSystem, SuperscalarBringupConfig, WithSuperscalarCoreProfile}
import superscalar.BranchPredictionPerfEvents
import superscalar.perf.{PerformanceAnalysis, PerformanceAnalysisEnabledKey, PerformanceWindowController}
import superscalar.common.{BackendDebugSignals, SSCoreConfigs, SSCoreParams, SSCoreParamsKey, StorageType, U280DebugSignals}

private class SuperscalarSocDifftestConfig(storageType: StorageType, coreConfig: String, performanceAnalysis: Boolean = false) extends Config(
  new Config((site, _, up) => {
    case DebugModuleKey => None
    case PerformanceAnalysisEnabledKey => performanceAnalysis

    // The SoC-level U280 debug Bundle is outside the LazyTile hierarchy, so
    // its widths must follow the same selected profile as the processor tile.
    case SSCoreParamsKey => SSCoreConfigs(coreConfig, SSCoreParams(storageType = storageType))
  }) ++
  new WithSuperscalarCoreProfile(coreConfig) ++
  new superscalar.system.WithSuperscalarStorage(storageType) ++
  new SuperscalarBringupConfig
)

class SuperscalarSocSim(hardwareMemory: Boolean = false, dramSim3: Boolean = false)(implicit p: Parameters)
    extends Module with HasDiffTestInterfaces {
  override def cpuName: Option[String] = Some("SuperscalarSoC")
  val uartOut = IO(Output(Valid(UInt(8.W)))).suggestName("uart_out")
  val u280Debug = IO(Output(new U280DebugSignals))

  val ldut = LazyModule(new ExampleSuperscalarSystem)
  val dut = Module(ldut.module)

  val coreDebug = Wire(new BackendDebugSignals)
  BoringUtils.addSink(coreDebug, "superscalar_u280_debug", disableDedup = true)
  val noCommitCycles = RegInit(0.U(32.W))
  val lastCommitPc = RegInit(0.U(64.W))
  when (coreDebug.commit_valid) {
    noCommitCycles := 0.U
    lastCommitPc := coreDebug.commit_pc
  }.elsewhen (noCommitCycles =/= "hffffffff".U) {
    noCommitCycles := noCommitCycles + 1.U
  }
  u280Debug.backend := coreDebug
  u280Debug.no_commit_cycles := noCommitCycles
  u280Debug.last_commit_pc := lastCommitPc
  u280Debug.stall_trigger := noCommitCycles >= (1 << 20).U

  ldut.io_clocks.get.elements.values.foreach(_.clock := clock)
  val dutReset = (reset.asBool | ldut.debug.map(debug => AsyncResetReg(debug.ndreset)).getOrElse(false.B)).asBool

  ldut.io_clocks.get.elements.values.foreach(_.reset := dutReset)

  dut.dontTouchPorts()
  dut.tieOffInterrupts()
  require(!hardwareMemory || !dramSim3, "hardware memory and DRAMSim3 cannot be enabled together")
  private val hardwareMemPort = if (hardwareMemory) {
    val port = IO(chiselTypeOf(ldut.mem_axi4.head)).suggestName("mem_axi4_0")

    port <> ldut.mem_axi4.head
    Some(port)
  } else if (dramSim3) {
    SimDramSim3AXIMem.connectMem(ldut)
    None
  } else {
    SimDifftestAXIMem.connectMem(ldut)
    None
  }
  SimAXIMem.connectMMIO(ldut)

  ldut.l2_frontend_bus_axi4.foreach { a =>
    a.ar.valid := false.B
    a.ar.bits := DontCare
    a.aw.valid := false.B
    a.aw.bits := DontCare
    a.w.valid := false.B
    a.w.bits := DontCare
    a.r.ready := false.B
    a.b.ready := false.B
  }

  ldut.module.meip.foreach(_.foreach(_ := false.B))
  ldut.module.seip.foreach(_.foreach(_ := false.B))

  uartOut.valid := false.B
  uartOut.bits := 0.U
  private val fastUartValid = WireDefault(false.B)
  private val fastUartBits = WireDefault(0.U(8.W))
  ldut.uart.foreach { uartPort =>
    uartPort.rxd := true.B
    uartPort.cts_n.foreach(_ := false.B)
  }

  require(ldut.uart.size <= 1, s"SoC difftest wrapper expects at most one UART port, got ${ldut.uart.size}")
  ldut.uart.headOption.foreach { uartPort =>
    val fastTxBase = s"superscalar_uart_fast_tx_${uartPort.c.address.toString(16)}"
    BoringUtils.addSink(fastUartValid, s"${fastTxBase}_valid", disableDedup = true)
    BoringUtils.addSink(fastUartBits, s"${fastTxBase}_bits", disableDedup = true)
    uartOut.valid := fastUartValid
    uartOut.bits := fastUartBits
  }

  val branchPredictionPerf = WireDefault(0.U.asTypeOf(new BranchPredictionPerfEvents))
  BoringUtils.addSink(
    branchPredictionPerf,
    "superscalar_branch_prediction_perf",
    disableDedup = true
  )

  DifftestPerf("bpu_prediction_requests", branchPredictionPerf.prediction_requests)
  DifftestPerf("bpu_s1_taken_predictions", branchPredictionPerf.s1_taken_predictions)
  DifftestPerf("bpu_s2_overrides", branchPredictionPerf.s2_overrides)
  DifftestPerf("bpu_cfi_resolved", branchPredictionPerf.cfi_resolved)
  DifftestPerf("bpu_conditional_resolved", branchPredictionPerf.conditional_resolved)
  DifftestPerf("bpu_direction_mispredicts", branchPredictionPerf.direction_mispredicts)
  DifftestPerf("bpu_target_mispredicts", branchPredictionPerf.target_mispredicts)
  DifftestPerf("bpu_total_mispredicts", branchPredictionPerf.total_mispredicts)
  DifftestPerf("bpu_correct_predictions", branchPredictionPerf.correct_predictions)
  DifftestPerf("bpu_conditional_direction_correct", branchPredictionPerf.conditional_direction_correct)

  val perfControl = LogPerfControl()
  if (p(PerformanceAnalysisEnabledKey)) {
    val window = Module(new PerformanceWindowController)

    window.io.uart := uartOut
    window.io.terminal := perfControl.dump
    BoringUtils.addSource(window.io.control, PerformanceAnalysis.controlName, disableDedup = true)
    PerformanceAnalysis.observe("bpu", Seq(
      "prediction_requests" -> branchPredictionPerf.prediction_requests,
      "s1_taken_predictions" -> branchPredictionPerf.s1_taken_predictions,
      "s2_overrides" -> branchPredictionPerf.s2_overrides,
      "cfi_resolved" -> branchPredictionPerf.cfi_resolved,
      "conditional_resolved" -> branchPredictionPerf.conditional_resolved,
      "direction_mispredicts" -> branchPredictionPerf.direction_mispredicts,
      "target_mispredicts" -> branchPredictionPerf.target_mispredicts,
      "total_mispredicts" -> branchPredictionPerf.total_mispredicts,
      "correct_predictions" -> branchPredictionPerf.correct_predictions,
      "conditional_direction_correct" -> branchPredictionPerf.conditional_direction_correct
    ))
  }

  val cfiResolvedCounter = RegInit(0.U(64.W))
  val conditionalResolvedCounter = RegInit(0.U(64.W))
  val correctPredictionCounter = RegInit(0.U(64.W))
  val conditionalDirectionCorrectCounter = RegInit(0.U(64.W))
  val nextCfiResolvedCounter = cfiResolvedCounter + branchPredictionPerf.cfi_resolved
  val nextConditionalResolvedCounter = conditionalResolvedCounter + branchPredictionPerf.conditional_resolved
  val nextCorrectPredictionCounter = correctPredictionCounter + branchPredictionPerf.correct_predictions
  val nextConditionalDirectionCorrectCounter =
    conditionalDirectionCorrectCounter + branchPredictionPerf.conditional_direction_correct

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

  override def connectTopIOs(difftest: DifftestTopIO): Seq[Data] = {
    difftest.uart := DontCare
    difftest.uart.out.valid := uartOut.valid
    difftest.uart.out.ch := uartOut.bits
    difftest.uart.in.valid := false.B
    Seq(u280Debug) ++ hardwareMemPort.toSeq
  }
}

private class SuperscalarSocHardwareConfig(storageType: StorageType, coreConfig: String) extends Config(
  new WithCustomMemPort(
    base_addr = BigInt("80000000", 16),
    base_size = BigInt("200000000", 16),
    data_width = 256,
    id_bits = 4,
    maxXferBytes = 256
  ) ++
  new SuperscalarSocDifftestConfig(storageType, coreConfig)
)

object GenerateSocSimTop extends App {
  import java.nio.file.Paths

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
    }).getOrElse("build/soc")
  }

  private def removeTargetDirArgs(args: Array[String]): Array[String] = {
    val kept = scala.collection.mutable.ArrayBuffer.empty[String]
    var i = 0
    while (i < args.length) {
      args(i) match {
        case "--target-dir" if i + 1 < args.length => i += 2
        case value if value.startsWith("--target-dir=") => i += 1
        case value => kept += value; i += 1
      }
    }
    kept.toArray
  }

  private def emitUartSupportFiles(outputDir: String): Unit = {
    val blackboxList = Paths.get(outputDir, "uart_blackboxes.f")
    val writer = new java.io.PrintWriter(blackboxList.toFile)
    try {
      // Keep a placeholder file so the existing verilator flow can always pass -F safely.
      // plusarg_reader is already emitted inline into SimTop.sv in this flow.
    } finally {
      writer.close()
    }
  }

  private def writeCollateralFileList(collateralDir: String): String = {
    val dir = new java.io.File(collateralDir)
    val verilogFiles = Option(dir.listFiles()).getOrElse(Array.empty[java.io.File])
      .filter(file => file.isFile && (file.getName.endsWith(".sv") || file.getName.endsWith(".v")))
      .sortBy(_.getName)
    val fileList = new java.io.File(dir, "filelist.f")
    val writer = new java.io.PrintWriter(fileList)
    try {
      verilogFiles.foreach(file => writer.println(file.getAbsolutePath))
    } finally {
      writer.close()
    }
    fileList.getAbsolutePath
  }

  val hardwareMemory = args.contains("--hardware-memory")
  val dramSim3 = args.contains("--with-dramsim3")
  val emitCollateral = args.contains("--emit-collateral")
  val performanceAnalysis = args.contains("--perf-counters")
  require(!performanceAnalysis || !hardwareMemory, "--perf-counters currently supports simulation builds only")
  val (coreConfig, coreConfigArgs) = SSCoreConfigs.parseArgs(args)
  val (storageType, storageArgs) = parseStorage(coreConfigArgs)
  val generatorArgs = storageArgs.filter(arg =>
    arg != "--hardware-memory" && arg != "--with-dramsim3" && arg != "--emit-collateral" && arg != "--perf-counters"
  )
  val (chiselArgs, firtoolOpts) = DifftestModule.parseArgs(generatorArgs)
  implicit val p: Parameters = if (hardwareMemory) {
    new SuperscalarSocHardwareConfig(storageType, coreConfig)
  } else {
    new SuperscalarSocDifftestConfig(storageType, coreConfig, performanceAnalysis)
  }

  val outputDir = parseTargetDir(args)
  val dir = new java.io.File(outputDir)
  if (!dir.exists()) {
    dir.mkdirs()
  }

  val startTime = System.currentTimeMillis()
  if (emitCollateral) {
    val collateralDir = Paths.get(outputDir, "collateral").toString
    val metadataDir = Paths.get(collateralDir, "metadata").toString
    val memInventory = Paths.get(metadataDir, "seq_mems.json").toString
    val memConfig = new java.io.File(collateralDir, "seq_mems.conf").getAbsolutePath
    new java.io.File(collateralDir).mkdirs()
    new java.io.File(metadataDir).mkdirs()

    val stageArgs = removeTargetDirArgs(chiselArgs) ++
      Array("--target-dir", collateralDir, "--split-verilog", "--dump-fir")
    val stageFirtoolOpts = firtoolOpts.map(_.option).toArray ++ Array(
      "--repl-seq-mem",
      s"--repl-seq-mem-file=$memConfig",
      "--disable-all-randomization",
      "--strip-debug-info",
      "--lowering-options=disallowLocalVariables,noAlwaysComb"
    )

    ChiselStage.emitSystemVerilogFile(
      DifftestModule.top(new SuperscalarSocSim(hardwareMemory, dramSim3)),
      args = stageArgs,
      firtoolOpts = stageFirtoolOpts
    )
    val fileList = writeCollateralFileList(collateralDir)

    val endTime = System.currentTimeMillis()
    val duration = (endTime - startTime) / 1000.0
    println("=" * 60)
    println("  SoC collateral generation completed")
    println(s"Output:   $collateralDir")
    println(s"Verilog file list: $fileList")
    println(s"Memory inventory: $memInventory")
    println(s"MacroCompiler config: $memConfig")
    println(s"Elapsed:  ${duration}s")
    println(s"Storage:  ${storageType match {
      case StorageType.Reg => "reg"
      case StorageType.Sram => "sram"
    }}")
    println(s"Core Profile: $coreConfig")
    println("=" * 60)
  } else {
    val verilog = chisel3.emitVerilog(
      DifftestModule.top(new SuperscalarSocSim(hardwareMemory, dramSim3)),
      chiselArgs
    )
    val endTime = System.currentTimeMillis()
    val duration = (endTime - startTime) / 1000.0

    val cleanedLines = verilog.split("\n").iterator.takeWhile { line =>
      !line.contains("""FILE "firrtl_black_box_resource_files.f"""")
    }.filterNot { line =>
      val trimmed = line.trim
      trimmed.contains("`include") && trimmed.contains("layers-") && trimmed.contains("Verification")
    }.toSeq
    val cleanedVerilog = cleanedLines.mkString("\n")

    val outputFile = s"$outputDir/SimTop.sv"
    val writer = new java.io.PrintWriter(outputFile)
    writer.write(cleanedVerilog)
    writer.close()
    emitUartSupportFiles(outputDir)

    println("=" * 60)
    println("  SoC SimTop Generation for Difftest")
    println(s"Output:   $outputFile")
    println(s"Elapsed:  ${duration}s")
    println(s"Storage:  ${storageType match {
      case StorageType.Reg => "reg"
      case StorageType.Sram => "sram"
    }}")
    println(s"Core Profile: $coreConfig")
    println("=" * 60)
  }
}
