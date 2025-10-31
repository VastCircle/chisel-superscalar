package superscalar

import chisel3._
import circt.stage.ChiselStage

object GenerateVerilog extends App {
  implicit val config: SuperscalarConfig = SuperscalarConfig(
    numWays = 2,
    fetchWidth = 2,
    decodeWidth = 2,
    issueWidth = 2,
    commitWidth = 2
  )
  
  println("生成超标量处理器 Verilog 代码（AXI 接口版本）...")
  println(s"配置: ${config.numWays}-way superscalar")
  
  // 创建输出目录
  val targetDir = new java.io.File("generated")
  if (!targetDir.exists()) targetDir.mkdirs()
  
  // 方式一：生成带内部内存的版本（用于仿真）
  val verilog1 = ChiselStage.emitSystemVerilog(
    gen = new SuperscalarCoreTopWithAXI,
    firtoolOpts = Array("--disable-all-randomization", "--strip-debug-info")
  )
  
  val writer1 = new java.io.PrintWriter(new java.io.File("generated/SuperscalarCoreTopWithAXI.sv"))
  writer1.write(verilog1)
  writer1.close()
  
  println("✓ 已生成 SuperscalarCoreTopWithAXI.sv（带内部内存）")
  
  // 方式二：生成仅有 AXI 接口的版本（用于集成）
  // val verilog2 = ChiselStage.emitSystemVerilog(
  //   gen = new SuperscalarCoreTopAXIOnly,
  //   firtoolOpts = Array("--disable-all-randomization", "--strip-debug-info")
  // )
  
  // val writer2 = new java.io.PrintWriter(new java.io.File("generated/SuperscalarCoreTopAXIOnly.sv"))
  // writer2.write(verilog2)
  // writer2.close()
  
  // println("✓ 已生成 SuperscalarCoreTopAXIOnly.sv（仅 AXI 接口）")
  // println("")
  // println("Verilog 代码已生成到 generated/ 目录")
  // println("")
  // println("文件说明：")
  // println("  - SuperscalarCoreTopWithAXI.sv: 包含内部 AXI 内存，可直接仿真")
  // println("  - SuperscalarCoreTopAXIOnly.sv: 仅引出 AXI 接口，用于连接外部内存")
}

