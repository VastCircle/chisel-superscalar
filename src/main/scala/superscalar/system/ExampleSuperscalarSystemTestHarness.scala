package superscalar.system

import chisel3._

import org.chipsalliance.cde.config.Parameters
import org.chipsalliance.diplomacy.lazymodule.LazyModule

import freechips.rocketchip.devices.debug.Debug
import freechips.rocketchip.system.SimAXIMem
import freechips.rocketchip.util.AsyncResetReg

/** Minimal simulation harness for the ExampleSuperscalarSystem. */
class ExampleSuperscalarSystemTestHarness(implicit p: Parameters) extends Module {
  val io = IO(new Bundle {
    val success = Output(Bool())
  })

  val ldut = LazyModule(new ExampleSuperscalarSystem)
  val dut = Module(ldut.module)

  ldut.io_clocks.get.elements.values.foreach(_.clock := clock)
  val dut_reset = (reset.asBool | ldut.debug.map(debug => AsyncResetReg(debug.ndreset)).getOrElse(false.B)).asBool
  ldut.io_clocks.get.elements.values.foreach(_.reset := dut_reset)

  dut.dontTouchPorts()
  dut.tieOffInterrupts()
  SimAXIMem.connectMem(ldut)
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

  ldut.uart.foreach { uart_port =>
    uart_port.rxd := true.B
    uart_port.cts_n.foreach(_ := false.B)
  }

  Debug.connectDebug(ldut.debug, ldut.resetctrl, ldut.psd, clock, reset.asBool, io.success)
}

object GenerateExampleSuperscalarSystemTestHarness extends App {
  private def parseTargetDir(args: Array[String]): String = {
    val flag = "--target-dir"
    args.sliding(2).collectFirst {
      case Array(`flag`, dir) => dir
    }.orElse(args.collectFirst {
      case arg if arg.startsWith(s"$flag=") => arg.substring(flag.length + 1)
    }).getOrElse("build/example-superscalar-harness")
  }

  implicit val p: Parameters = new SuperscalarBringupConfig

  val outputDir = parseTargetDir(args)
  val startTime = System.currentTimeMillis()
  chisel3.emitVerilog(
    new ExampleSuperscalarSystemTestHarness,
    Array("--target-dir", outputDir)
  )
  val endTime = System.currentTimeMillis()

  val duration = (endTime - startTime) / 1000.0
  println("=" * 60)
  println("  ExampleSuperscalarSystemTestHarness Generation")
  println("=" * 60)
  println(s"Config:   ${p.getClass.getSimpleName}")
  println(s"Output:   $outputDir/ExampleSuperscalarSystemTestHarness.sv")
  println(s"Elapsed:  ${duration}s")
  println("=" * 60)
}
