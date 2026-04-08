package superscalar.generator.system

import org.chipsalliance.cde.config.Parameters
import org.chipsalliance.diplomacy.lazymodule.LazyModule

class ExampleSuperscalarSystem(implicit p: Parameters)
    extends superscalar.system.ExampleSuperscalarSystem

class ExampleSuperscalarSystemTestHarness(implicit p: Parameters)
    extends superscalar.system.ExampleSuperscalarSystemTestHarness

object GenerateExampleSuperscalarSystem extends App {
  private def parseTargetDir(args: Array[String]): String = {
    val flag = "--target-dir"
    args.sliding(2).collectFirst {
      case Array(`flag`, dir) => dir
    }.orElse(args.collectFirst {
      case arg if arg.startsWith(s"$flag=") => arg.substring(flag.length + 1)
    }).getOrElse("build/generator-example-superscalar-system")
  }

  implicit val p: Parameters = new SuperscalarBringupConfig
  val outputDir = parseTargetDir(args)
  val startTime = System.currentTimeMillis()
  chisel3.emitVerilog(
    LazyModule(new ExampleSuperscalarSystem).module,
    Array("--target-dir", outputDir)
  )
  val endTime = System.currentTimeMillis()

  val duration = (endTime - startTime) / 1000.0
  println("=" * 60)
  println("  Generator ExampleSuperscalarSystem Generation")
  println("=" * 60)
  println(s"Config:   ${p.getClass.getSimpleName}")
  println(s"Output:   $outputDir/ExampleSuperscalarSystem.sv")
  println(s"Elapsed:  ${duration}s")
  println("=" * 60)
}

object GenerateExampleSuperscalarSystemTestHarness extends App {
  private def parseTargetDir(args: Array[String]): String = {
    val flag = "--target-dir"
    args.sliding(2).collectFirst {
      case Array(`flag`, dir) => dir
    }.orElse(args.collectFirst {
      case arg if arg.startsWith(s"$flag=") => arg.substring(flag.length + 1)
    }).getOrElse("build/generator-example-superscalar-harness")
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
  println("  Generator ExampleSuperscalarSystemTestHarness Generation")
  println("=" * 60)
  println(s"Config:   ${p.getClass.getSimpleName}")
  println(s"Output:   $outputDir/ExampleSuperscalarSystemTestHarness.sv")
  println(s"Elapsed:  ${duration}s")
  println("=" * 60)
}
