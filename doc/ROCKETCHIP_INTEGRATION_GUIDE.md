# RocketChip 集成指南

## 概述

本指南介绍如何在超标量处理器项目中使用 UC Berkeley 的 RocketChip 库，包括 ALU、乘除法器、分支预测器、TileLink 等组件。

## 架构说明

RocketChip 已经通过 Mill 构建系统集成到项目中，类似于 difftest 的集成方式。你可以在你的核心代码中直接导入和使用 RocketChip 的任何组件。

### build.sc 配置

```scala
// RocketChip 及其依赖被定义为独立的 ScalaModule
object macros extends ScalaModule { ... }
object cde extends ScalaModule { ... }
object hardfloat extends ScalaModule { ... }
object diplomacy extends ScalaModule { ... }
object rocketchip extends ScalaModule { 
  def moduleDeps = Seq(macros, cde, hardfloat, diplomacy)
  ...
}

// superscalar 模块依赖 rocketchip
object superscalar extends ScalaModule {
  def moduleDeps = Seq(difftest, rocketchip)  // 像 difftest 一样简单！
  ...
}
```

## 使用方法

### 1. 编译所有模块

```bash
# 编译 RocketChip 及其依赖、difftest 和 superscalar
mill compileAll
```

这会自动编译：
- macros (RocketChip 宏支持)
- cde (Configuration Description Engine)
- hardfloat (Berkeley Hardfloat 浮点库)
- diplomacy (Diplomacy 互连框架)
- rocketchip (RocketChip 主模块)
- difftest (XiangShan difftest 框架)
- superscalar (你的超标量核心)

### 2. 在代码中使用 RocketChip

#### 导入需要的组件

```scala
package superscalar.mymodule

import chisel3._
import freechips.rocketchip.rocket._      // Rocket 核心组件
import freechips.rocketchip.util._        // 实用工具
import freechips.rocketchip.tilelink._    // TileLink 互连
import org.chipsalliance.cde.config._     // 配置系统
```

#### 示例：使用 Rocket 的 ALU

```scala
class MyALUWrapper(implicit p: Parameters) extends Module {
  val io = IO(new Bundle {
    val op1 = Input(UInt(64.W))
    val op2 = Input(UInt(64.W))
    val fn = Input(UInt(4.W))
    val result = Output(UInt(64.W))
  })
  
  val alu = Module(new ALU)
  alu.io.in1 := io.op1
  alu.io.in2 := io.op2
  alu.io.fn := io.fn
  alu.io.dw := 1.U  // 64 位模式
  
  io.result := alu.io.out
}
```

**注意**: 大多数 RocketChip 模块需要隐式的 `Parameters` 参数，请确保在类定义中包含 `implicit p: Parameters`。

## 可用的 RocketChip 组件

### 核心组件 (freechips.rocketchip.rocket.*)

- **ALU**: 算术逻辑单元
- **MulDiv**: 乘除法器
- **BTB**: 分支目标缓冲器
- **BHT**: 分支历史表
- **RAS**: 返回地址栈
- **ICache**: 指令缓存
- **DCache**: 数据缓存
- **PTW**: 页表遍历器
- **TLB**: 地址转换查找缓冲
- **CSRFile**: CSR 寄存器文件

### Hardfloat 浮点库

RocketChip 包含了 Berkeley 的 Hardfloat 库，提供高质量的浮点运算单元。

### TileLink 互连 (freechips.rocketchip.tilelink.*)

- **TLXbar**: TileLink 交叉开关
- **TLBuffer**: TileLink 缓冲器
- **TLWidthWidget**: 位宽转换
- **TLFragmenter**: 分片器

### 工具库 (freechips.rocketchip.util.*)

- **Queue**: 高效的队列实现
- **Arbiter**: 仲裁器
- **UIntToOH**: 独热编码转换
- 其他实用工具

### Diplomacy 框架 (org.chipsalliance.diplomacy.*)

用于构建灵活的互连和模块化设计的框架。

### 配置系统 (org.chipsalliance.cde.config.*)

- **Parameters**: 配置参数系统
- **Config**: 配置类
- **Field**: 配置字段

## 示例代码

项目中提供了完整的使用示例：

```
src/main/scala/superscalar/examples/UseRocketChipExample.scala
```

这个文件包含了多个示例，展示如何使用 RocketChip 的各种组件。

## 构建命令

```bash
# 编译所有模块
mill compileAll

# 只编译 rocketchip
mill rocketchip.compile

# 编译 superscalar（自动依赖 rocketchip）
mill superscalar.compile

# 清理所有构建
mill cleanAll

# 运行测试
mill superscalar.test
```

## 版本信息

- **Scala**: 2.13.14
- **Chisel**: 6.7.0 (与 RocketChip 兼容的版本)
- **Mill**: 0.11.7
- **RocketChip**: master 分支

## 常见问题

### Q: 为什么需要 implicit p: Parameters？

A: RocketChip 使用 CDE (Configuration Description Engine) 来管理配置。大多数 RocketChip 模块需要一个隐式的 `Parameters` 对象来传递配置信息。

如果你不需要特定配置，可以创建一个空的 Parameters：

```scala
import org.chipsalliance.cde.config._

implicit val p: Parameters = Parameters.empty
```

### Q: 如何更新 RocketChip？

A: RocketChip 是一个 git 子模块，更新方法：

```bash
cd generators/rocket-chip
git pull origin master
cd ../..
mill cleanAll
mill compileAll
```

### Q: 编译时间很长怎么办？

A: RocketChip 是一个大型项目，首次编译需要一些时间。后续的增量编译会快得多。你可以只编译你需要的部分：

```bash
# 只编译你的核心
mill superscalar.compile
```

### Q: 如何查看 RocketChip 有哪些可用的组件？

A: 可以查看 RocketChip 源代码：

```bash
ls generators/rocket-chip/src/main/scala/
```

或查看 RocketChip 官方文档：https://github.com/chipsalliance/rocket-chip

## 下一步

1. 探索 `UseRocketChipExample.scala` 中的示例
2. 查看 RocketChip 源代码了解更多可用组件
3. 在你的核心中集成需要的 RocketChip 组件
4. 参考 RocketChip 的测试代码了解使用方法

## 相关文档

- [Mill 构建指南](MILL_BUILD_GUIDE.md)
- [Difftest 集成指南](DIFFTEST_INTEGRATION_GUIDE.md)
- [RocketChip 官方文档](https://github.com/chipsalliance/rocket-chip)
