# PreChecker (预检查器) 设计与使用指南

## 概述

PreChecker是参考香山处理器设计的一个前端组件，用于在IFU的F3阶段及时检测分支预测错误，减少错误预测的性能损失。

## 设计动机

### 为什么需要PreChecker？

在传统的处理器设计中，分支预测错误通常在执行阶段才被发现：

```
时间线（传统设计）:
T0: BPU预测跳转
T1-T4: IFU取指
T5-T8: 解码、发射
T9: 执行阶段发现预测错误 ← 损失了9个周期
T10: 重定向到正确地址
```

而PreChecker可以提前发现某些类型的预测错误：

```
时间线（带PreChecker）:
T0: BPU预测跳转
T1-T3: IFU取指
T4: F3阶段PreChecker发现错误 ← 仅损失4个周期
T5: 重定向到正确地址
```

**收益**：对于可以被PreChecker检测到的错误预测，可以减少约50%的损失周期。

### PreChecker能检测什么？

PreChecker主要检测以下类型的预测错误：

1. **JAL指令未跳转错误**
   - JAL是无条件跳转，必定跳转
   - 如果BPU预测为不跳转，PreChecker立即发现并重定向

2. **跳转目标地址错误**
   - JAL/条件分支的目标地址可以从指令中解码得到
   - 如果与BPU预测的目标不一致，立即修正

3. **JALR指令记录**
   - JALR的目标地址依赖寄存器值，PreChecker无法检查
   - 但可以做记录，用于统计和调试

### PreChecker不能检测什么？

- **条件分支的跳转方向**：需要计算条件，只能在执行阶段检测
- **JALR的目标地址**：需要寄存器值，只能在执行阶段检测
- **间接跳转的目标**：需要运行时信息

## 架构设计

### 数据流图

```
           F3 Stage
              │
    ┌─────────┼─────────┐
    │         │         │
    ▼         ▼         ▼
[预译码]  [指令PC]  [BPU预测]
    │         │         │
    └─────────┼─────────┘
              ▼
        ┌──────────┐
        │PreChecker│
        └──────────┘
              │
         ┌────┴────┐
         │         │
         ▼         ▼
    [重定向]  [统计信息]
         │
         ▼
       FTQ/BPU
```

### 流水线集成

```
IFU流水线：
┌────┬────┬────┬────────────┐
│ F0 │ F1 │ F2 │    F3      │
│请求│地址│缓存│ 预译码     │
│    │    │响应│            │
│    │    │    │ PreChecker │← 在这里检查
└────┴────┴────┴────────────┘
                     │
                     ▼
              发现错误时重定向
```

## 模块接口

### PreChecker模块

```scala
class PreChecker extends SSModule {
  val io = IO(new Bundle {
    // 输入：预译码信息
    val valid      : Bool                    // 输入有效
    val ftqIdx     : UInt                    // FTQ索引
    val pc         : Vec[UInt]               // 指令PC
    val insts      : Vec[UInt]               // 指令码
    val instMask   : Vec[Bool]               // 指令有效掩码
    val brDecSigs  : Vec[BranchDecodeSignals] // 预译码信号

    // 输入：BPU预测信息
    val predictions : Vec[BranchPrediction]  // BPU预测结果
    val predTaken   : Bool                   // BPU预测是否跳转
    val predTarget  : UInt                   // BPU预测的跳转目标

    // 输出：预检查结果
    val resp : PreCheckerResp

    // 调试接口
    val debug : Bundle
  })
}
```

### PreCheckerResp（检查结果）

```scala
class PreCheckerResp extends SSBundle {
  val redirect        : Bool   // 是否需要重定向
  val redirectTarget  : UInt   // 重定向目标地址
  val redirectIdx     : UInt   // 导致重定向的指令索引
  val ftqIdx          : UInt   // 错误预测的FTQ索引
  val mispredType     : UInt   // 错误预测类型
}
```

### 错误预测类型

```scala
object MispredictType {
  val NONE              = 0  // 无错误预测
  val JAL_NOT_TAKEN     = 1  // JAL被预测为不跳转
  val TARGET_MISMATCH   = 2  // 跳转目标地址不匹配
  val BR_TARGET_WRONG   = 3  // 条件分支目标地址错误
  val JALR_TARGET_WRONG = 4  // JALR目标地址错误（统计用）
}
```

## 核心算法

### 检查逻辑伪代码

```python
for each instruction in fetch_block:
    if not instruction.valid:
        continue

    cfi_type = predecode(instruction)
    decoded_target = compute_target(pc, instruction)

    # 检查1：JAL必定跳转
    if cfi_type == JAL:
        if not bpu_pred_taken:
            # JAL被预测为不跳转 - 错误！
            redirect(decoded_target, JAL_NOT_TAKEN)
            break
        elif bpu_pred_target != decoded_target:
            # JAL目标地址错误 - 错误！
            redirect(decoded_target, TARGET_MISMATCH)
            break

    # 检查2：条件分支的目标地址
    elif cfi_type == BR and bpu_pred_taken:
        if bpu_pred_target != decoded_target:
            # 条件分支目标地址错误 - 错误！
            redirect(decoded_target, BR_TARGET_WRONG)
            break

    # 检查3：JALR（无法完全检查）
    elif cfi_type == JALR:
        # JALR需要寄存器值，无法在此阶段检查
        # 继续执行，错误会在后端发现
        pass
```

### 关键设计点

1. **顺序检查**：按指令顺序检查，找到第一个错误就停止
2. **提前退出**：一旦发现错误，立即生成重定向，不检查后续指令
3. **保守策略**：对于无法确定的情况（如JALR），不做重定向

## 使用方法

### 在IFU中集成

PreChecker已经集成到IFU的F3阶段，使用方法如下：

```scala
// 1. 实例化PreChecker
val preChecker = Module(new PreChecker)

// 2. 连接输入信号
preChecker.io.valid := f3_valid
preChecker.io.ftqIdx := f3_ftq_req.ftqIdx
preChecker.io.pc := f3_pcs
preChecker.io.insts := f3_inst
preChecker.io.instMask := f3_inst_mask
preChecker.io.brDecSigs := f3_brsigs
preChecker.io.predictions := f3_ftq_req.ftqEntry.predictions
preChecker.io.predTaken := f3_ftq_req.ftqEntry.taken
preChecker.io.predTarget := f3_ftq_req.ftqEntry.target

// 3. 处理重定向
when(preChecker.io.resp.redirect) {
    // 重定向到正确地址
    redirectTarget := preChecker.io.resp.redirectTarget
    redirectValid := true.B

    // Flush流水线
    f3_flush := true.B
    f2_flush := true.B
    f1_flush := true.B
    f0_flush := true.B
}

// 4. 输出到FTQ
io.preCheckerRedirect.valid := preChecker.io.resp.redirect
io.preCheckerRedirect.bits.ftqIdx := preChecker.io.resp.ftqIdx
io.preCheckerRedirect.bits.target := preChecker.io.resp.redirectTarget
```

### 在FTQ中处理PreChecker重定向

```scala
// FTQ需要接收PreChecker的重定向
val fromPreChecker = Flipped(Valid(new Bundle {
    val ftqIdx = UInt(log2Ceil(ftqSize).W)
    val target = UInt(vaddrBits.W)
    val mispredType = UInt(3.W)
}))

// 处理重定向
when(io.fromPreChecker.valid) {
    // 更新BPU
    bpuUpdate.valid := true.B
    bpuUpdate.bits.pc := ftqEntries(io.fromPreChecker.bits.ftqIdx).startPC
    bpuUpdate.bits.target := io.fromPreChecker.bits.target
    bpuUpdate.bits.cfi_mispredicted := true.B

    // 通知IFU重新取指
    redirectToIFU := io.fromPreChecker.bits.target
}
```

## 性能分析

### 理论收益

假设：
- 分支预测错误率：10%
- 其中50%可被PreChecker检测到
- 传统设计的错误预测代价：10周期
- PreChecker的错误预测代价：4周期

收益计算：
```
传统设计平均代价 = 10% × 10周期 = 1.0周期/指令
PreChecker设计平均代价 = 5% × 4周期 + 5% × 10周期 = 0.7周期/指令

性能提升 = (1.0 - 0.7) / 1.0 = 30%
```

### 实际测试

可以通过调试接口监控PreChecker的效果：

```scala
// 统计PreChecker的重定向次数
val preCheckerRedirects = RegInit(0.U(32.W))
when(preChecker.io.resp.redirect) {
    preCheckerRedirects := preCheckerRedirects + 1.U
}

// 统计各类错误预测
val jalNotTakenCount = preChecker.io.debug.jalNotTakenCount
val targetMismatchCount = preChecker.io.debug.targetMismatchCount
```

## 调试和验证

### 波形调试关键信号

```
PreChecker输入：
- preChecker.io.valid
- preChecker.io.pc[*]
- preChecker.io.brDecSigs[*].cfi_type
- preChecker.io.predTaken
- preChecker.io.predTarget

PreChecker输出：
- preChecker.io.resp.redirect
- preChecker.io.resp.redirectTarget
- preChecker.io.resp.mispredType

统计信息：
- preChecker.io.debug.jalNotTakenCount
- preChecker.io.debug.targetMismatchCount
- preChecker.io.debug.totalRedirects
```

### 测试用例

1. **JAL未跳转测试**
```scala
// 设置：JAL指令，BPU预测不跳转
inst = JAL_INSTRUCTION
predTaken = false

// 期望：PreChecker检测到错误并重定向
assert(preChecker.resp.redirect === true)
assert(preChecker.resp.mispredType === JAL_NOT_TAKEN)
```

2. **目标地址错误测试**
```scala
// 设置：JAL指令，BPU预测跳转但目标错误
inst = JAL_INSTRUCTION
predTaken = true
predTarget = WRONG_ADDRESS

// 期望：PreChecker检测到目标地址错误
assert(preChecker.resp.redirect === true)
assert(preChecker.resp.mispredType === TARGET_MISMATCH)
assert(preChecker.resp.redirectTarget === CORRECT_ADDRESS)
```

### 常见问题

**Q: PreChecker为什么不能检测条件分支的跳转方向？**
A: 条件分支的跳转方向依赖于条件计算（比较两个寄存器），PreChecker在F3阶段无法获得寄存器值，因此无法判断分支是否应该跳转。它只能检查如果跳转，目标地址是否正确。

**Q: PreChecker会增加关键路径延迟吗？**
A: PreChecker的检查是组合逻辑，会增加一定的延迟。但由于检查逻辑相对简单（比较地址、检查CFI类型），通常不会成为关键路径。如果时序紧张，可以在PreChecker之后插入一级流水线。

**Q: 所有预测错误都能被PreChecker检测到吗？**
A: 不能。PreChecker只能检测到约50%的预测错误（主要是无条件跳转和目标地址错误）。条件分支的跳转方向错误、JALR的目标地址错误仍需要在执行阶段检测。

## 与香山PreChecker的对比

| 特性 | 香山PreChecker | 本实现 |
|------|---------------|--------|
| JAL错误检测 | ✓ | ✓ |
| 目标地址检查 | ✓ | ✓ |
| RVC压缩指令处理 | ✓ | ✗（简化） |
| 跨cacheline处理 | ✓ | ✗（简化） |
| 复杂的重定向仲裁 | ✓ | ✗（简化） |
| 性能计数器 | ✓ | ✓ |
| 代码行数 | ~400行 | ~270行 |

## 优化建议

### 1. 流水线化

如果PreChecker成为关键路径，可以将其流水线化：

```scala
// F3: 预译码
val f3_brDecSigs = ...

// F4: PreChecker（新增一级）
val f4_preCheckerResp = RegNext(preChecker.io.resp)

// F5: 输出到IBuffer
io.toIBuffer <> f5_output
```

### 2. 并行检查

对于宽流水线，可以并行检查多条指令：

```scala
val checkers = Seq.fill(fetchWidth)(Module(new PreChecker))
// 每个checker检查一条指令
val anyRedirect = checkers.map(_.io.resp.redirect).reduce(_ || _)
```

### 3. 选择性启用

可以添加配置选项，允许禁用PreChecker以节省面积：

```scala
val enablePreChecker = p(EnablePreCheckerKey)
when(enablePreChecker) {
    // 使用PreChecker
} .otherwise {
    // 跳过PreChecker
}
```

## 参考资料

- [香山处理器开源仓库](https://github.com/OpenXiangShan/XiangShan)
- IFU实现：`src/main/scala/superscalar/frontend/IFU.scala`
- PreChecker实现：`src/main/scala/superscalar/frontend/PreChecker.scala`
- BranchDecode实现：`src/main/scala/superscalar/frontend/preDecoder.scala`

## 总结

PreChecker是一个轻量级但有效的前端优化组件，通过在F3阶段及时检测部分预测错误，可以显著减少分支预测错误的性能损失。本实现参考了香山处理器的设计，在保留核心功能的同时进行了适当简化，适合教学和中小规模处理器项目使用。
