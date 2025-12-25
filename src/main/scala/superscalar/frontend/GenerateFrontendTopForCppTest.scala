// package superscalar.frontend

// import circt.stage.ChiselStage
// import superscalar.common._
// import org.chipsalliance.cde.config.{Parameters, Config}
// import freechips.rocketchip.tile.{TileKey, TileParams, RocketTileParams}
// import freechips.rocketchip.subsystem.{SystemBusKey, CacheBlockBytes}

// /**
//  * 生成前端测试模块的 Verilog
//  *
//  * 用于 C++ 模拟后端测试
//  */
// object GenerateFrontendTopForCppTest extends App {
//   // 创建默认配置
//   val config = new Config((site, here, up) => {
//     case SSCoreParamsKey => SSCoreParams(
//       fetchWidth = 4,
//       decodeWidth = 4,
//       ftqSize = 16
//     )
//     case CacheBlockBytes => 64
//   })

//   implicit val p: Parameters = config.toInstance

//   println("========================================")
//   println("  生成前端测试 Verilog")
//   println("========================================")
//   println()
//   println(s"配置:")
//   println(s"  - Fetch Width: ${p(SSCoreParamsKey).fetchWidth}")
//   println(s"  - Decode Width: ${p(SSCoreParamsKey).decodeWidth}")
//   println(s"  - FTQ Size: ${p(SSCoreParamsKey).ftqSize}")
//   println()

//   val verilog = ChiselStage.emitSystemVerilog(
//     new FrontendTopForCppTest,
//     firtoolOpts = Array(
//       "-disable-all-randomization",
//       "-strip-debug-info",
//       "--lowering-options=disallowLocalVariables,disallowPackedArrays,noAlwaysComb",
//       "--reset-style=async"  // 使用异步复位，生成 always @(posedge clock or posedge reset)
//     )
//   )

//   // 后处理：删除 verification layers 的 include（Verilator 不需要）
//   val cleanedVerilog = verilog.split("\n").filterNot(line =>
//     line.trim.contains("`include") && line.contains("layers-") && line.contains("Verification")
//   ).mkString("\n")

//   // 保存到文件
//   val outputDir = "generated"
//   val file = new java.io.File(outputDir)
//   if (!file.exists()) {
//     file.mkdirs()
//   }

//   val writer = new java.io.PrintWriter(s"$outputDir/FrontendTopForCppTest.sv")
//   writer.write(cleanedVerilog)
//   writer.close()

//   println(s"✓ Verilog 生成成功: $outputDir/FrontendTopForCppTest.sv")
//   println()
//   println("下一步:")
//   println("  1. cd sim")
//   println("  2. 运行测试脚本: ./test_frontend_cpp.sh")
//   println("  3. 或手动编译:")
//   println("     verilator --cc --exe --build -j 0 \\")
//   println("       --top-module FrontendTopForCppTest \\")
//   println("       -Wno-fatal -Wno-WIDTH -Wno-UNUSED \\")
//   println("       ../generated/FrontendTopForCppTest.sv \\")
//   println("       csrc/frontend_cpp_test.cpp")
//   println()
// }
