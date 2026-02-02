package top

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import difftest._
import chisel3.stage.ChiselGeneratorAnnotation
import superscalar._
import bus.simplebus._
import device._
import bus.axi4.AXI4Parameters.idBits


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
  core.io.initPC := initPC_internal
  core.io.start := start_internal


  val mem = Module(new AXI4RAM(memByte = 2L * 1024 * 1024 * 1024, useBlackBox = true))


  val xbar = Module(new SimpleBusCrossbarNto1(2,idBits = ssParams.idBits))

  val simplebus_i = WireInit(0.U.asTypeOf(new SimpleBusUC(idBits = ssParams.idBits)))
  val simplebus_d = WireInit(0.U.asTypeOf(new SimpleBusUC(idBits = ssParams.idBits)))

  simplebus_i.req.valid := core.io.imem.req.valid
  core.io.imem.req.ready := simplebus_i.req.ready
  simplebus_i.req.bits.addr := core.io.imem.req.bits.addr
  simplebus_i.req.bits.cmd  := core.io.imem.req.bits.cmd
  simplebus_i.req.bits.size  := core.io.imem.req.bits.size
  simplebus_i.req.bits.id.get  := core.io.imem.req.bits.id

  core.io.imem.resp.valid := simplebus_i.resp.valid
  core.io.imem.resp.bits.data := simplebus_i.resp.bits.rdata
  core.io.imem.resp.bits.last := simplebus_i.resp.bits.isReadLast
  core.io.imem.resp.bits.id := simplebus_i.resp.bits.id.get
  simplebus_i.resp.ready := core.io.imem.resp.ready


  simplebus_d.req.valid := core.io.dmem.req.valid
  core.io.dmem.req.ready := simplebus_d.req.ready
  simplebus_d.req.bits.addr := core.io.dmem.req.bits.addr
  simplebus_d.req.bits.cmd  := core.io.dmem.req.bits.cmd
  simplebus_d.req.bits.size  := core.io.dmem.req.bits.size
  simplebus_d.req.bits.id.get  := core.io.dmem.req.bits.id

  core.io.dmem.resp.valid := simplebus_d.resp.valid
  core.io.dmem.resp.bits.data := simplebus_d.resp.bits.rdata
  core.io.dmem.resp.bits.last := simplebus_d.resp.bits.isReadLast
  core.io.dmem.resp.bits.id := simplebus_d.resp.bits.id.get
  simplebus_d.resp.ready := core.io.dmem.resp.ready

  simplebus_i <> xbar.io.in(0)
  simplebus_d <> xbar.io.in(1)

  dontTouch(xbar.io.in)

  mem.io.in <> xbar.io.out.toAXI4(true)

  // dontTouch(simplebus)
  dontTouch(mem.io.in)

  // dmem <> core.io.dmem  // TODO: Connect when LSU is implemented
  
  
  // TODO: Connect UART when implemented
  // uart.tx := true.B  // Default high
  
  // ========== Connect Top-Level IOs for Difftest ==========
  // override def connectTopIOs(difftest: DifftestTopIO): Seq[Data] = {
  //   // Connect UART if needed
  //   // difftest.uart <> uart
    
  //   // Return any additional IOs that should be exposed at top level
  //   // Note: clock and reset are automatically connected by the Difftest SimTop wrapper
  //   // Note: We don't expose initPC and start here because they need to be initialized
  //   // by the testbench, and difftest doesn't know about them. Instead, we handle them
  //   // internally with default values.
  //   Seq(imem)

  // }
  
  // Note: The Difftest SimTop wrapper will connect clock and reset automatically
  // when it instantiates this module using Module(cpuGen)

}

/**
 * Generate SimTop with Difftest integration
 */
object GenerateSimTop extends App {
  // Parse command-line arguments for Difftest configuration
  val (chiselArgs, firtoolOpts) = DifftestModule.parseArgs(args)
  
  // Use default configuration
  implicit val p: Parameters = Parameters.empty.alterPartial({
    case SSCoreParamsKey => SSCoreParams()
  })
  
  val ssParams = p(SSCoreParamsKey)

  val argSet = args.filter(_.startsWith("--")).map(_.drop(2)).toSet
  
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
  
  // Post-process: Remove verification layer includes that Verilator can't find
  val cleanedVerilog = verilog.split("\n").filterNot { line =>
    val trimmed = line.trim
    // Remove Verilator-incompatible verification layer includes
    trimmed.contains("`include") && trimmed.contains("layers-") && trimmed.contains("Verification")
  }.mkString("\n")
  
  // Save to file
  val outputDir = "build"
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
