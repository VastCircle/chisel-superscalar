// package top

// import circt.stage.ChiselStage
// import superscalar.common._
// import org.chipsalliance.cde.config.{Parameters, Config}
// import freechips.rocketchip.subsystem.CacheBlockBytes

// /**
//  * 生成 Verilog 的主入口
//  * 参考香山的编译选项和最佳实践
//  */
// object GenerateVerilogWithOptions extends App {

//   // 解析命令行参数
//   val argMap = args.sliding(2, 2).collect {
//     case Array(k, v) if k.startsWith("--") => k.drop(2) -> v
//   }.toMap

//   val argSet = args.filter(_.startsWith("--")).map(_.drop(2)).toSet

//   // 配置参数
//   val config = new Config((site, here, up) => {
//     case SSCoreParamsKey => SSCoreParams(
//       xlen = argMap.getOrElse("xlen", "64").toInt,
//       fetchWidth = argMap.getOrElse("fetch-width", "4").toInt,
//       decodeWidth = argMap.getOrElse("decode-width", "2").toInt,
//       issueWidth = argMap.getOrElse("issue-width", "2").toInt,
//       commitWidth = argMap.getOrElse("commit-width", "2").toInt,
//       ftqSize = argMap.getOrElse("ftq-size", "16").toInt,
//       robEntries = argMap.getOrElse("rob-entries", "32").toInt,
//       numPhysRegs = argMap.getOrElse("num-phys-regs", "64").toInt,
//       numALUs = argMap.getOrElse("num-alus", "2").toInt,
//       numLSUs = argMap.getOrElse("num-lsus", "1").toInt
//     )
//     case CacheBlockBytes => 64
//   })

//   implicit val p: Parameters = config.toInstance
//   val ssParams = p(SSCoreParamsKey)

//   println("=" * 60)
//   println("  Chisel Superscalar Processor - Verilog Generation")
//   println("=" * 60)
//   println()
//   println("Configuration:")
//   println(s"  - XLEN:          ${ssParams.xlen}")
//   println(s"  - Fetch Width:   ${ssParams.fetchWidth}")
//   println(s"  - Decode Width:  ${ssParams.decodeWidth}")
//   println(s"  - Issue Width:   ${ssParams.issueWidth}")
//   println(s"  - Commit Width:  ${ssParams.commitWidth}")
//   println(s"  - FTQ Size:      ${ssParams.ftqSize}")
//   println(s"  - ROB Entries:   ${ssParams.robEntries}")
//   println(s"  - Phys Regs:     ${ssParams.numPhysRegs}")
//   println(s"  - ALUs:          ${ssParams.numALUs}")
//   println(s"  - LSUs:          ${ssParams.numLSUs}")
//   println()

//   // 构建 firtool 选项（参考香山）
//   val baseFirtoolOpts = Array(
//     "-disable-all-randomization",        // 禁用随机化（仿真更确定）
//     "-strip-debug-info",                 // 去除调试信息（减小文件大小）
//   )

//   // 可选的 firtool 选项
//   val optionalFirtoolOpts = scala.collection.mutable.ArrayBuffer[String]()

//   // Lowering 选项
//   if (argSet.contains("disable-local-vars")) {
//     optionalFirtoolOpts += "--lowering-options=disallowLocalVariables"
//   }

//   if (argSet.contains("disable-packed-arrays")) {
//     optionalFirtoolOpts += "--lowering-options=disallowPackedArrays"
//   }

//   if (argSet.contains("no-always-comb")) {
//     optionalFirtoolOpts += "--lowering-options=noAlwaysComb"
//   }

//   // 组合所有 lowering 选项
//   val loweringOpts = Seq(
//     if (argSet.contains("disable-local-vars")) Some("disallowLocalVariables") else None,
//     if (argSet.contains("disable-packed-arrays")) Some("disallowPackedArrays") else None,
//     if (argSet.contains("no-always-comb")) Some("noAlwaysComb") else None
//   ).flatten

//   if (loweringOpts.nonEmpty) {
//     optionalFirtoolOpts += s"--lowering-options=${loweringOpts.mkString(",")}"
//   }

//   // 复位样式 - 注意：新版本 firtool 可能不支持此选项
//   // val resetStyle = argMap.getOrElse("reset-style", "async")
//   // optionalFirtoolOpts += s"--reset-style=$resetStyle"

//   // 分割 Verilog（大型设计推荐）
//   if (argSet.contains("split-verilog")) {
//     optionalFirtoolOpts += "--split-verilog"
//     optionalFirtoolOpts += s"-o=${argMap.getOrElse("output-dir", "generated")}"
//   }

//   // 禁用特定警告
//   if (argSet.contains("disable-warnings")) {
//     optionalFirtoolOpts += "--disable-all-randomization"
//   }

//   val allFirtoolOpts = baseFirtoolOpts ++ optionalFirtoolOpts

//   println("Firtool Options:")
//   allFirtoolOpts.foreach(opt => println(s"  - $opt"))
//   println()

//   // 选择要生成的模块
//   val moduleName = argMap.getOrElse("module", "Top")

//   println(s"Generating module: $moduleName")
//   println()

//   // 生成 Verilog
//   val startTime = System.currentTimeMillis()

//   // 使用 lambda 形式在 Builder context 中创建模块
//   val verilog = moduleName match {
//     case "Top" => 
//       ChiselStage.emitSystemVerilog(
//         new Top(),
//         firtoolOpts = allFirtoolOpts
//       )
//     case "Core" => 
//       ChiselStage.emitSystemVerilog(
//         new Core(),
//         firtoolOpts = allFirtoolOpts
//       )
//     case "Frontend" => 
//       ChiselStage.emitSystemVerilog(
//         new superscalar.frontend.DecoupledFrontend(),
//         firtoolOpts = allFirtoolOpts
//       )
//     case "Backend" => 
//       ChiselStage.emitSystemVerilog(
//         new superscalar.backend.Backend(),
//         firtoolOpts = allFirtoolOpts
//       )
//     case _ =>
//       println(s"Error: Unknown module '$moduleName'")
//       println("Available modules: Top, Core, Frontend, Backend")
//       sys.exit(1)
//   }

//   val endTime = System.currentTimeMillis()
//   val duration = (endTime - startTime) / 1000.0

//   // 后处理：清理不需要的内容
//   val cleanedVerilog = if (argSet.contains("clean-verilog")) {
//     verilog.split("\n").filterNot { line =>
//       val trimmed = line.trim
//       // 移除 Verilator 不需要的 verification layers
//       (trimmed.contains("`include") && trimmed.contains("layers-") && trimmed.contains("Verification")) ||
//       // 移除空的 initial 块
//       (trimmed.startsWith("initial") && trimmed.contains("begin") && trimmed.contains("end"))
//     }.mkString("\n")
//   } else {
//     verilog
//   }

//   // 保存到文件
//   val outputDir = argMap.getOrElse("output-dir", "generated")
//   val file = new java.io.File(outputDir)
//   if (!file.exists()) {
//     file.mkdirs()
//   }

//   val outputFile = s"$outputDir/$moduleName.sv"
//   val writer = new java.io.PrintWriter(outputFile)
//   writer.write(cleanedVerilog)
//   writer.close()

//   println("=" * 60)
//   println(s"✓ Verilog generation completed in ${duration}s")
//   println(s"✓ Output: $outputFile")
//   println(s"✓ Size: ${cleanedVerilog.length / 1024} KB")
//   println("=" * 60)
//   println()

//   // 打印统计信息
//   val lines = cleanedVerilog.split("\n")
//   val moduleCount = lines.count(_.trim.startsWith("module "))
//   val regCount = lines.count(line => line.contains("reg ") || line.contains("logic "))

//   println("Statistics:")
//   println(s"  - Total lines:   ${lines.length}")
//   println(s"  - Modules:       $moduleCount")
//   println(s"  - Registers:     ~$regCount")
//   println()

//   println("Next steps:")
//   println("  1. Verify the generated Verilog:")
//   println(s"     verilator --lint-only $outputFile")
//   println()
//   println("  2. Build simulation:")
//   println("     cd sim && make -f Makefile.new emu")
//   println()
//   println("  3. Run simulation:")
//   println("     ./sim/emu_new")
//   println()
// }

// /**
//  * 使用示例：
//  *
//  * # 基本用法（生成 Top 模块）
//  * mill superscalar.runMain superscalar.GenerateVerilogWithOptions
//  *
//  * # 生成特定模块
//  * mill superscalar.runMain superscalar.GenerateVerilogWithOptions --module Core
//  * mill superscalar.runMain superscalar.GenerateVerilogWithOptions --module Frontend
//  * mill superscalar.runMain superscalar.GenerateVerilogWithOptions --module Backend
//  *
//  * # 自定义配置
//  * mill superscalar.runMain superscalar.GenerateVerilogWithOptions \
//  *   --fetch-width 8 \
//  *   --decode-width 8 \
//  *   --rob-entries 64
//  *
//  * # 使用高级选项
//  * mill superscalar.runMain superscalar.GenerateVerilogWithOptions \
//  *   --module Top \
//  *   --disable-local-vars \
//  *   --no-always-comb \
//  *   --reset-style sync \
//  *   --clean-verilog \
//  *   --output-dir build/verilog
//  *
//  * # 分割 Verilog（大型设计）
//  * mill superscalar.runMain superscalar.GenerateVerilogWithOptions \
//  *   --split-verilog \
//  *   --output-dir build/verilog-split
//  */
