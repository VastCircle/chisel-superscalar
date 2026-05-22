package top

import chisel3._
import difftest._
import org.chipsalliance.cde.config.{Config, Parameters}
import org.chipsalliance.diplomacy.lazymodule.LazyModule

import freechips.rocketchip.devices.debug.DebugModuleKey
import freechips.rocketchip.devices.tilelink.BootROMLocated
import freechips.rocketchip.subsystem._
import freechips.rocketchip.system.SimAXIMem
import freechips.rocketchip.util.AsyncResetReg

import superscalar.system.{ExampleSuperscalarSystem, SimPrintIO, SuperscalarBringupConfig}

private class SuperscalarSocDifftestConfig extends Config(
  new Config((site, _, up) => {
    case DebugModuleKey => None
    case HasTilesExternalResetVectorKey => true
    case BootROMLocated(InSubsystem) => up(BootROMLocated(InSubsystem)).map(_.copy(driveResetVector = false))
  }) ++
  new SuperscalarBringupConfig
)

class SuperscalarSocSim(implicit p: Parameters) extends Module with HasDiffTestInterfaces {
  override def cpuName: Option[String] = Some("SuperscalarSoC")
  private val dramResetVector = "h80000000".U(64.W)
  val simPrint = IO(Output(new SimPrintIO)).suggestName("sim_print")

  val ldut = LazyModule(new ExampleSuperscalarSystem)
  val dut = Module(ldut.module)

  ldut.io_clocks.get.elements.values.foreach(_.clock := clock)
  val dutReset = (reset.asBool | ldut.debug.map(debug => AsyncResetReg(debug.ndreset)).getOrElse(false.B)).asBool
  ldut.io_clocks.get.elements.values.foreach(_.reset := dutReset)

  dut.dontTouchPorts()
  dut.tieOffInterrupts()
  SimDifftestAXIMem.connectMem(ldut)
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
  require(dut.reset_vector.nonEmpty, "SoC difftest wrapper expects external tile reset vectors")
  dut.reset_vector.foreach(_ := dramResetVector)

  simPrint.valid := false.B
  simPrint.ch := 0.U
  ldut.simPrintUart.map(_.getWrappedValue).foreach { uart =>
    simPrint.valid := uart.valid
    simPrint.ch := uart.ch
  }

  override def connectTopIOs(difftest: DifftestTopIO): Seq[Data] = {
    difftest.uart := DontCare
    difftest.uart.out.valid := simPrint.valid
    difftest.uart.out.ch := simPrint.ch
    difftest.uart.in.valid := false.B
    Seq.empty
  }
}

object GenerateSocSimTop extends App {
  private def parseTargetDir(args: Array[String]): String = {
    val flag = "--target-dir"
    args.sliding(2).collectFirst {
      case Array(`flag`, dir) => dir
    }.orElse(args.collectFirst {
      case arg if arg.startsWith(s"$flag=") => arg.substring(flag.length + 1)
    }).getOrElse("build/soc")
  }

  val (chiselArgs, firtoolOpts) = DifftestModule.parseArgs(args)
  implicit val p: Parameters = new SuperscalarSocDifftestConfig

  val startTime = System.currentTimeMillis()
  val verilog = chisel3.emitVerilog(
    DifftestModule.top(new SuperscalarSocSim),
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

  println("=" * 60)
  println("  SoC SimTop Generation for Difftest")
  println("=" * 60)
  println(s"Output:   $outputFile")
  println(s"Elapsed:  ${duration}s")
  println("=" * 60)
}
