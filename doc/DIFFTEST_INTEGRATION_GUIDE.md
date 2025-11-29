# 香山 Difftest 集成指南

本文档说明如何将香山的 [difftest](https://github.com/OpenXiangShan/difftest) 框架集成到我们的超标量处理器项目中。

## 什么是 Difftest？

Difftest（差分测试）是一个现代的 RISC-V 处理器协同仿真框架。它将你的设计（DUT, Design Under Test）与参考模型（如 NEMU 或 Spike）进行对比，逐周期检查寄存器状态、内存访问等，以验证处理器实现的正确性。

## 已完成的工作

1. ✅ 将 difftest 添加为 git 子模块

```bash
git submodule add git@github.com:OpenXiangShan/difftest.git
git submodule update --init --recursive
```

## 集成步骤

### 1. 了解 Difftest API

香山 difftest 提供了以下主要接口（在 `difftest/src/main/scala/Bundles.scala` 中定义）：

**必需的接口：**
- `DiffInstrCommit` - 已执行的指令
- `DiffArchEvent` - 异常和中断
- `DiffTrapEvent` - 仿真环境调用（如退出）
- `DiffArchIntRegState` - 通用寄存器状态
- `DiffCSRState` - CSR 寄存器状态

**可选的接口：**
- `DiffArchFpRegState` - 浮点寄存器（如果实现了浮点）
- `DiffStoreEvent` / `DiffLoadEvent` - 访存操作
- `DiffIntWriteback` - 整数写回操作
- 等等...

### 2. 在代码中使用 DifftestModule

根据香山 difftest 的 README，集成方法如下：

```scala
import difftest._

// 在提交阶段，为每条提交的指令创建 difftest 接口
val difftest = DifftestModule(new DiffInstrCommit, delay = 1, dontCare = true)
difftest.valid  := commit.valid
difftest.pc     := commit.pc
difftest.instr  := commit.instr
difftest.skip   := commit.isMMIO    // MMIO 指令跳过检查
difftest.isRVC  := commit.isCompressed
difftest.rfwen  := commit.rfWen && commit.rd =/= 0.U
difftest.wdest  := commit.rd
difftest.wpdest := commit.rd  // 如果没有寄存器重命名，使用逻辑寄存器号
```

### 3. 在顶层模块调用 DifftestModule.finish()

在顶层模块（模块名必须是 `SimTop`）中：

```scala
class SimTop extends Module {
  // ... 你的处理器实例化和连接 ...
  
  // 在模块最后调用 finish
  val difftest = DifftestModule.finish("YourCoreName")
  
  // 可选：连接 UART（如果有）
  // difftest.uart <> mmio.io.uart
}
```

### 4. 构建系统配置

由于香山 difftest 使用 Mill 构建系统，而我们使用 SBT，有两种方案：

#### 方案 A：使用 Mill（推荐）

创建 `build.sc`：

```scala
import mill._
import scalalib._
import $file.difftest.build

object mycore extends ScalaModule {
  def scalaVersion = "2.13.14"
  def moduleDeps = Seq(difftest)
  
  // Chisel 依赖
  def scalacPluginIvyDeps = Agg(ivy"org.chipsalliance:::chisel-plugin:7.1.1")
  def ivyDeps = Agg(ivy"org.chipsalliance::chisel:7.1.1")
}

object difftest extends difftest.build.CommonDiffTest {
  override def millSourcePath = os.pwd / "difftest"
}
```

然后使用 Mill 构建：

```bash
mill mycore.run
```

#### 方案 B：继续使用 SBT

需要手动管理 difftest 的 Scala 源码依赖。在 `build.sbt` 中：

```scala
// 添加 difftest 源码路径
lazy val difftest = (project in file("difftest"))
  .settings(
    name := "difftest",
    scalaVersion := "2.13.14",
    Compile / scalaSource := baseDirectory.value / "src" / "main" / "scala",
    libraryDependencies ++= Seq(
      "org.chipsalliance" %% "chisel" % "7.1.1"
    ),
    addCompilerPlugin("org.chipsalliance" % "chisel-plugin" % "7.1.1" cross CrossVersion.full)
  )

lazy val superscalar = (project in file("src"))
  .dependsOn(difftest)
  .settings(
    // ... 现有设置 ...
  )
```

**注意：** 这可能会有 Chisel 版本兼容性问题，因为我们使用 Chisel 6.5.0 而 difftest 使用 7.1.1。

### 5. 生成 Verilog 并构建仿真器

```bash
# 生成 Verilog
sbt "runMain yourpackage.GenerateVerilog"

# 使用 difftest 的 Makefile 构建仿真器
cd difftest
make emu WITH_CHISELDB=0 WITH_CONSTANTIN=0 \
  EMU_TOP=SimTop \
  RTL_SUFFIX=sv \
  EMU_VFILES=../generated/SimTop.sv
```

### 6. 运行仿真

```bash
./emu -i program.bin
```

## 参考资料

- [Difftest GitHub](https://github.com/OpenXiangShan/difftest)
- [Difftest README](../difftest/README.md)
- [香山处理器集成示例](https://github.com/OpenXiangShan/XiangShan)
- [NutShell 集成示例](https://github.com/OSCPU/NutShell/tree/dev-difftest)

## 下一步

1. 根据你的处理器实现，在提交阶段添加 `DiffInstrCommit` 接口
2. 在 ROB 或提交逻辑中添加寄存器状态导出（`DiffArchIntRegState`）
3. 添加 CSR 状态导出（`DiffCSRState`）
4. 在顶层调用 `DifftestModule.finish()`
5. 生成 Verilog 并使用 difftest 的构建系统编译仿真器

## 常见问题

**Q: Chisel 版本不兼容怎么办？**

A: 有两个选择：
1. 将整个项目升级到 Chisel 7.1.1（推荐，但需要修改代码）
2. 使用较旧版本的 difftest（可能需要回退到某个 commit）

**Q: 我的处理器还没有完全实现，可以部分集成吗？**

A: 可以！Difftest 支持渐进式集成。你可以：
1. 先只实现必需的接口（`DiffInstrCommit`, `DiffArchIntRegState`）
2. 使用 `skip` 信号跳过还未正确实现的指令
3. 逐步添加更多接口

**Q: 如何调试 difftest 失败？**

A: Difftest 会在发现不匹配时停止并打印：
- 当前寄存器状态
- 最近提交的指令
- REF 模型的状态

使用 `--enable-fork` 和 `--dump-wave` 可以自动生成波形。

