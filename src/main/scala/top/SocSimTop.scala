package top

import chisel3._
import chisel3.util._
import chisel3.util.experimental.BoringUtils
import difftest._
import org.chipsalliance.cde.config.{Config, Parameters}
import org.chipsalliance.diplomacy.lazymodule.LazyModule

import freechips.rocketchip.devices.debug.DebugModuleKey
import freechips.rocketchip.subsystem._
import freechips.rocketchip.system.SimAXIMem
import freechips.rocketchip.util.AsyncResetReg

import superscalar.system.{ExampleSuperscalarSystem, SuperscalarBringupConfig}

private class SuperscalarSocDifftestConfig extends Config(
  new Config((site, _, up) => {
    case DebugModuleKey => None
  }) ++
  new SuperscalarBringupConfig
)

class SuperscalarSocSim(hardwareMemory: Boolean = false)(implicit p: Parameters)
    extends Module with HasDiffTestInterfaces {
  override def cpuName: Option[String] = Some("SuperscalarSoC")
  val uartOut = IO(Output(Valid(UInt(8.W)))).suggestName("uart_out")

  val ldut = LazyModule(new ExampleSuperscalarSystem)
  val dut = Module(ldut.module)

  ldut.io_clocks.get.elements.values.foreach(_.clock := clock)
  val dutReset = (reset.asBool | ldut.debug.map(debug => AsyncResetReg(debug.ndreset)).getOrElse(false.B)).asBool
  ldut.io_clocks.get.elements.values.foreach(_.reset := dutReset)

  dut.dontTouchPorts()
  dut.tieOffInterrupts()
  private val hardwareMemPort = if (hardwareMemory) {
    val port = IO(chiselTypeOf(ldut.mem_axi4.head)).suggestName("mem_axi4_0")
    port <> ldut.mem_axi4.head
    Some(port)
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

  override def connectTopIOs(difftest: DifftestTopIO): Seq[Data] = {
    difftest.uart := DontCare
    difftest.uart.out.valid := uartOut.valid
    difftest.uart.out.ch := uartOut.bits
    difftest.uart.in.valid := false.B
    hardwareMemPort.toSeq
  }
}

private class SuperscalarSocHardwareConfig extends Config(
  new WithCustomMemPort(
    base_addr = BigInt("80000000", 16),
    base_size = BigInt("400000000", 16),
    data_width = 256,
    id_bits = 4,
    maxXferBytes = 256
  ) ++
  new SuperscalarSocDifftestConfig
)

object GenerateSocSimTop extends App {
  import java.nio.file.Paths

  private def parseTargetDir(args: Array[String]): String = {
    val flag = "--target-dir"
    args.sliding(2).collectFirst {
      case Array(`flag`, dir) => dir
    }.orElse(args.collectFirst {
      case arg if arg.startsWith(s"$flag=") => arg.substring(flag.length + 1)
    }).getOrElse("build/soc")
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

  val hardwareMemory = args.contains("--hardware-memory")
  val generatorArgs = args.filterNot(_ == "--hardware-memory")
  val (chiselArgs, firtoolOpts) = DifftestModule.parseArgs(generatorArgs)
  implicit val p: Parameters = if (hardwareMemory) {
    new SuperscalarSocHardwareConfig
  } else {
    new SuperscalarSocDifftestConfig
  }

  val startTime = System.currentTimeMillis()
  val verilog = chisel3.emitVerilog(
    DifftestModule.top(new SuperscalarSocSim(hardwareMemory)),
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

  val outputDir = parseTargetDir(args)
  val dir = new java.io.File(outputDir)
  if (!dir.exists()) {
    dir.mkdirs()
  }

  val outputFile = s"$outputDir/SimTop.sv"
  val writer = new java.io.PrintWriter(outputFile)
  writer.write(cleanedVerilog)
  writer.close()
  emitUartSupportFiles(outputDir)

  println("=" * 60)
  println("  SoC SimTop Generation for Difftest")
  println("=" * 60)
  println(s"Output:   $outputFile")
  println(s"Elapsed:  ${duration}s")
  println("=" * 60)
}
