# Mill 构建系统使用指南

本项目已经从 SBT 迁移到 Mill 构建系统，以便更好地集成香山 difftest。

## ✅ 已完成的工作

1. ✅ 创建了 `build.sc` - Mill 构建配置文件
2. ✅ 配置了 `difftest` 模块（使用 Chisel 7.0.0）
3. ✅ 配置了 `superscalar` 模块（使用 Chisel 6.5.0）
4. ✅ 测试编译成功

## 常用 Mill 命令

### 编译相关

```bash
# 编译所有模块
mill compileAll

# 只编译 superscalar 模块
mill superscalar.compile

# 只编译 difftest 模块
mill difftest.compile
```

### 运行和测试

```bash
# 运行主程序
mill superscalar.run

# 运行测试
mill superscalar.test

# 运行特定的主类
mill superscalar.runMain superscalar.GenerateVerilogSim
```

### 清理

```bash
# 清理所有构建产物
mill cleanAll

# 清理单个模块
mill superscalar.clean
```

### 查看和调试

```bash
# 查看所有可用的任务
mill resolve _

# 查看 superscalar 模块的任务
mill resolve superscalar._

# 查看依赖树
mill show superscalar.ivyDeps

# 查看源码路径
mill show superscalar.sources
```

## Mill 交互式 Shell

Mill 支持交互式 shell，可以避免每次命令的启动开销：

```bash
# 启动 Mill shell
mill -i

# 在 shell 中执行命令（不需要 mill 前缀）
> compileAll
> superscalar.compile
> superscalar.run
```

## 项目结构

```
chisel-superscalar/
├── build.sc                    # Mill 构建配置
├── .mill-version              # Mill 版本（0.11.7）
├── difftest/                  # 香山 difftest 子模块
│   └── build.sc              # difftest 自己的构建配置
├── src/                       # 超标量处理器源码
│   ├── main/scala/           # 主源码
│   └── test/scala/           # 测试代码
└── out/                       # Mill 构建输出（自动生成）
    ├── difftest/
    ├── superscalar/
    └── mill-build/
```

## 与 SBT 的对比

| 功能 | SBT | Mill |
|------|-----|------|
| 构建文件 | `build.sbt` | `build.sc` |
| 编译 | `sbt compile` | `mill compile` |
| 运行 | `sbt run` | `mill run` |
| 测试 | `sbt test` | `mill test` |
| 清理 | `sbt clean` | `mill clean` |
| 交互式 | `sbt` | `mill -i` |
| 速度 | 较慢 | 较快 |
| 缓存 | 较差 | 更好 |

## 集成 Difftest

使用 Mill 之后，可以更方便地使用 difftest：

```scala
// 在你的代码中
import difftest._

// 使用 DifftestModule
val commit = DifftestModule(new DiffInstrCommit)
commit.valid := myCommitValid
commit.pc := myPC
commit.instr := myInstr
// ...

// 在顶层模块
val simtop = DifftestModule.top(new MyCore)
```

## 生成 Verilog

```bash
# 使用 Mill 运行 Verilog 生成器
mill superscalar.runMain superscalar.GenerateVerilogSim

# 生成的文件位于
generated/SuperscalarCoreWithSimPeripherals.sv
```

## 使用 Difftest 构建仿真器

```bash
cd difftest
make emu WITH_CHISELDB=0 WITH_CONSTANTIN=0 \
  EMU_TOP=SimTop \
  RTL_SUFFIX=sv \
  EMU_VFILES=../generated/SimTop.sv
```

## 常见问题

**Q: Mill 比 SBT 快多少？**

A: Mill 使用更细粒度的增量编译和更好的缓存策略，通常快 2-5 倍。

**Q: 可以同时使用 Mill 和 SBT 吗？**

A: 理论上可以，但不推荐。建议选择一个构建系统。我们现在主要使用 Mill。

**Q: Difftest 使用 Chisel 7.0，而我的项目使用 6.5.0，会有问题吗？**

A: 目前配置下两者可以共存。difftest 模块使用 7.0，superscalar 模块使用 6.5.0。它们通过 Scala 接口交互，因此兼容。

**Q: 如何更新 Mill 版本？**

A: 修改 `.mill-version` 文件中的版本号即可。

## 下一步

1. 查看 [DIFFTEST_INTEGRATION_GUIDE.md](DIFFTEST_INTEGRATION_GUIDE.md) 了解如何集成 difftest
2. 在你的处理器核心中添加 difftest 接口
3. 生成 Verilog 并使用 difftest 构建仿真器

## 参考资料

- [Mill 官方文档](https://mill-build.com/)
- [Mill Scala 模块](https://mill-build.com/mill/scalalib/intro.html)
- [香山 Difftest](https://github.com/OpenXiangShan/difftest)

