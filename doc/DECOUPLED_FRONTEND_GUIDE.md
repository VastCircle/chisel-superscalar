# 解耦式前端架构指南

## 概述

解耦式前端是一种现代高性能处理器前端设计，将分支预测单元（BPU）和指令取指单元（IFU）解耦，通过取指目标队列（FTQ）连接。

这种设计被广泛应用于现代处理器，如：
- UC Berkeley BOOM (Berkeley Out-of-Order Machine)
- OpenXiangShan (香山处理器)
- Apple M系列处理器

## 架构图

```
┌─────────┐       ┌─────┐       ┌─────┐       ┌────────┐       ┌─────────┐
│   BPU   │──────▶│ FTQ │──────▶│ IFU │──────▶│ IFU    │──────▶│ Backend │
│(预测器) │       │(队列)│       │(取指)│       │ Buffer │       │ (后端)  │
└─────────┘       └─────┘       └─────┘       └────────┘       └─────────┘
     ▲                                   │
     │                                   │
     └───────────────────────────────────┘
              重定向反馈/预测更新
```

## 各模块功能

### 1. BPU (Branch Prediction Unit) - 分支预测单元

**位置**: `src/main/scala/superscalar/frontend/BPU.scala`

**功能**:
- 独立运行，不断产生预测结果
- 包含多个子预测器：
  - **BHT** (Branch History Table): 方向预测（2-bit 饱和计数器）
  - **BTB** (Branch Target Buffer): 目标地址预测
  - **RAS** (Return Address Stack): 函数返回地址预测
- 支持预测更新（训练）

**特点**:
- 与取指解耦，可以提前多个周期预测
- 提高预测覆盖率
- 更容易扩展高级预测器（TAGE, Perceptron 等）

**接口**:
```scala
val bpu = Module(new BPU)

// 预测请求
bpu.io.predReq.valid := true.B
bpu.io.predReq.pc := currentPC

// 预测结果
val prediction = bpu.io.predResp.ftqEntry

// 更新预测器（来自后端）
bpu.io.update.valid := branchResolved
bpu.io.update.bits.pc := branchPC
bpu.io.update.bits.taken := actualTaken
bpu.io.update.bits.target := actualTarget
```

### 2. FTQ (Fetch Target Queue) - 取指目标队列

**位置**: `src/main/scala/superscalar/frontend/FTQ.scala`

**功能**:
- 缓冲 BPU 的预测结果
- 解耦 BPU 和 IFU，允许：
  - BPU 提前预测
  - IFU 按自己节奏取指
  - 处理 ICache miss 时不阻塞 BPU
- 管理预测历史，支持分支预测错误时的恢复
- 记录每个取指块的元信息（PC、预测结果、BPU 元数据等）

**FTQ Entry 内容**:
```scala
class FTQEntry extends Bundle {
  val startPC = UInt(64.W)       // 起始 PC
  val endPC = UInt(64.W)         // 结束 PC
  val taken = Bool()             // 是否预测跳转
  val target = UInt(64.W)        // 跳转目标
  val branchMask = UInt(2.W)     // 哪些指令是分支
  val fallThruPC = UInt(64.W)    // 顺序执行的下一个 PC
  val bpuMeta = ...              // BPU 元数据（用于更新）
}
```

**大小配置**:
- 默认: 32 条目
- 最小: 2 × 流水线深度
- 配置: `config.ftqSize`

**指针管理**:
```
allocPtr  ──▶ BPU 分配新预测结果
ifuPtr    ──▶ IFU 正在取指的位置
commitPtr ──▶ 已提交的位置（释放条目）
```

### 3. IFU (Instruction Fetch Unit) - 指令取指单元

**位置**: `src/main/scala/superscalar/frontend/IFU.scala`

**功能**:
- 从 FTQ 读取目标地址
- 通过 ICache 取指令
- 处理 ICache miss（等待）
- 将取到的指令发送到 Fetch Buffer

**状态机**:
```
sIdle ──▶ sFetchReq ──▶ sWaitResp ──▶ sSendOut ──▶ sIdle
         (读FTQ)      (等ICache)    (送Buffer)
```

**特点**:
- 与 BPU 完全解耦
- 只负责取指，不做预测
- 处理 ICache 多周期访问
- 支持取指异常（TODO）

### 4. BPU Driver - 自动驱动器

**功能**:
- 驱动 BPU 不断产生预测
- 根据预测结果更新 PC
- 将预测结果发送到 FTQ
- 处理重定向

**为什么需要**:
- BPU 本身只是一个组合逻辑预测器
- 需要一个状态机来驱动它不断预测
- 管理预测 PC 的更新

### 5. IFU Buffer - 简化的 Fetch Buffer

**功能**:
- 缓冲 IFU 取到的指令
- 转换为后端需要的格式
- 支持刷新（分支预测错误）

## 优势

### 1. 解耦 BPU 和 IFU

**传统耦合式前端**:
```
BPU + IFU (一体)  ──▶ Fetch Buffer ──▶ Backend
```

问题：
- ICache miss 时 BPU 也被阻塞
- 难以提前多个周期预测
- 预测覆盖率低

**解耦式前端**:
```
BPU ──▶ FTQ ──▶ IFU ──▶ Fetch Buffer ──▶ Backend
```

优势：
- ICache miss 时 BPU 继续预测
- BPU 可以提前 N 个周期（N = FTQ 深度）
- 提高预测覆盖率和准确度

### 2. 更好的流水线设计

- BPU 可以运行在更高频率
- IFU 可以有更长的延迟（ICache miss）
- 更灵活的时序优化

### 3. 易于扩展高级预测器

- TAGE (Tagged Geometric History Length)
- Perceptron
- 神经网络预测器
- 多级预测器

### 4. 更好的功耗管理

- BPU 和 IFU 可以独立功耗管理
- FTQ 满时可以暂停 BPU

## 使用示例

### 基本使用

```scala
implicit val config = SuperscalarConfig()

val frontend = Module(new DecoupledFrontend)

// 初始化
frontend.io.start := true.B
frontend.io.initPC := 0x80000000L.U

// 连接后端
backend.io.fromFrontend <> frontend.io.toBackend

// 后端反馈
frontend.io.fromBackend.flush := backend.io.toFrontend.flush
frontend.io.fromBackend.redirectPC := backend.io.toFrontend.redirectPC
frontend.io.fromBackend.branchUpdate <> backend.io.toFrontend.branchUpdate

// 连接内存
mem.io.req <> frontend.io.imem.req
frontend.io.imem.resp <> mem.io.resp
```

### 配置 FTQ 大小

```scala
implicit val config = SuperscalarConfig(
  ftqSize = 64  // 增大 FTQ，提高预测覆盖
)
```

### 调试

```scala
// BPU 统计
printf("BPU predictions: %d\n", frontend.io.debug.bpuStats.predictions)
printf("BTB hits: %d\n", frontend.io.debug.bpuStats.btbHits)

// FTQ 状态
printf("FTQ valid entries: %d\n", frontend.io.debug.ftqStats.numValid)
printf("FTQ alloc ptr: %d\n", frontend.io.debug.ftqStats.allocPtr)
printf("FTQ ifu ptr: %d\n", frontend.io.debug.ftqStats.ifuPtr)

// IFU 统计
printf("IFU fetch count: %d\n", frontend.io.debug.ifuStats.fetchCount)
printf("ICache hits: %d\n", frontend.io.debug.ifuStats.cacheHits)
```

## 性能调优

### 1. FTQ 大小

- **太小**: BPU 被阻塞，预测覆盖率低
- **太大**: 浪费资源，分支预测错误时清空代价大
- **推荐**: 2-4 × 流水线深度

### 2. BPU 提前预测周期数

理论上可以提前 `ftqSize` 个周期，但实际受限于：
- BTB 容量（预测的块必须在 BTB 中）
- 分支密度（程序中分支指令的比例）
- IFU 取指速度

### 3. ICache 设计

解耦式前端对 ICache miss 的容忍度更高：
- 可以使用容量更大但延迟更长的 ICache
- Miss 时 BPU 继续预测，FTQ 起缓冲作用

## 文件列表

```
src/main/scala/superscalar/frontend/
├── BPU.scala                  # 分支预测单元
├── FTQ.scala                  # 取指目标队列
├── IFU.scala                  # 指令取指单元
└── DecoupledFrontend.scala    # 解耦式前端顶层
```

## 测试

### 编译

```bash
mill superscalar.compile
```

### 单元测试（TODO）

```bash
# 测试 BPU
mill superscalar.test.testOnly superscalar.frontend.BPUTest

# 测试 FTQ
mill superscalar.test.testOnly superscalar.frontend.FTQTest

# 测试 IFU
mill superscalar.test.testOnly superscalar.frontend.IFUTest

# 测试完整前端
mill superscalar.test.testOnly superscalar.frontend.DecoupledFrontendTest
```

## 与传统前端对比

| 特性 | 传统前端 (Frontend.scala) | 解耦式前端 (DecoupledFrontend.scala) |
|------|-------------------------|----------------------------------|
| 架构 | BPU + IFU 一体 | BPU → FTQ → IFU |
| ICache miss 时 BPU | 阻塞 | 继续预测 |
| 预测提前周期数 | 1-2 个周期 | N 个周期 (N = FTQ 深度) |
| 流水线灵活性 | 低 | 高 |
| 实现复杂度 | 简单 | 中等 |
| 性能 | 中等 | 高 |
| 适用场景 | 简单处理器 | 高性能乱序处理器 |

## 下一步

1. **实现完整的 ICache**: 使用 `icache.scala` 中的实现
2. **添加更多预测器**: TAGE, Perceptron 等
3. **性能测试**: 对比传统前端和解耦式前端的性能
4. **集成到后端**: 完整的前端+后端系统
5. **添加单元测试**: 测试各个模块的功能

## 参考资料

- BOOM处理器: https://github.com/riscv-boom/riscv-boom
- 香山处理器: https://github.com/OpenXiangShan/XiangShan
- "A High-Performance RISC-V Processor with Decoupled Front-End" (BOOM 论文)
- "XiangShan: An Open-Source High-Performance RISC-V Processor" (香山论文)

## 常见问题

### Q: FTQ 满了怎么办？

A: 当 FTQ 满时，BPU Driver 会停止预测（`io.bpuAlloc.ready = false`），等待 IFU 取指腾出空间。

### Q: 如何处理分支预测错误？

A: 后端检测到预测错误时：
1. 发送 `redirect` 信号到 FTQ
2. FTQ 清空错误预测之后的所有条目
3. BPU Driver 从正确的 PC 重新开始预测

### Q: 为什么需要 BPU Driver？

A: BPU 本身只是一个预测器（组合逻辑），需要一个状态机来：
- 管理当前预测的 PC
- 根据预测结果更新 PC
- 将预测结果发送到 FTQ

### Q: 能否在运行时切换预测器？

A: 可以。通过添加配置参数，在 BPU 中选择不同的预测算法。

### Q: 如何提高预测准确率？

A: 
1. 增加 BHT/BTB 容量
2. 使用更高级的预测器（TAGE）
3. 增加历史长度
4. 使用多级预测器

## 相关文档

- [前端测试指南](../test_frontend.sh)
- [ICache 设计文档](../ICACHE_DESIGN.md)
- [后端测试指南](BACKEND_TEST_GUIDE.md)
- [完整系统集成](MILL_BUILD_GUIDE.md)

