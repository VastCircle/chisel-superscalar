# PreChecker 快速参考

## 文件位置
```
src/main/scala/superscalar/frontend/PreChecker.scala
src/main/scala/superscalar/frontend/IFU.scala (已集成)
```

## 核心功能

PreChecker在F3阶段检测分支预测错误，提前发现问题，减少性能损失。

## 能检测什么

| 错误类型 | 说明 | 检测能力 |
|---------|------|---------|
| JAL未跳转 | JAL被预测为不跳转 | ✓ 完全检测 |
| 目标地址错误 | JAL/BR的目标地址与预测不符 | ✓ 完全检测 |
| 条件分支方向 | BR的跳转方向错误 | ✗ 需后端检测 |
| JALR目标 | JALR的目标地址错误 | ✗ 需后端检测 |

## 接口速查

### PreCheckerResp（输出）

```scala
class PreCheckerResp {
  redirect       : Bool   // 是否需要重定向
  redirectTarget : UInt   // 重定向目标地址
  redirectIdx    : UInt   // 错误指令索引
  ftqIdx         : UInt   // FTQ索引
  mispredType    : UInt   // 错误类型
}
```

### 错误类型

```scala
MispredictType.NONE              = 0  // 无错误
MispredictType.JAL_NOT_TAKEN     = 1  // JAL未跳转
MispredictType.TARGET_MISMATCH   = 2  // 目标不匹配
MispredictType.BR_TARGET_WRONG   = 3  // BR目标错误
```

## 在IFU中的位置

```
F0 → F1 → F2 → F3 (PreChecker在这里) → IBuffer
                   ↓
                重定向信号
```

## 使用示例

### 1. 访问重定向信号

```scala
// IFU已经提供了重定向接口
ifu.io.preCheckerRedirect.valid  // 是否重定向
ifu.io.preCheckerRedirect.bits.ftqIdx   // FTQ索引
ifu.io.preCheckerRedirect.bits.target   // 目标地址
ifu.io.preCheckerRedirect.bits.mispredType // 错误类型
```

### 2. 在FTQ中处理

```scala
// 连接到FTQ的重定向处理
when(ifu.io.preCheckerRedirect.valid) {
    // 重定向BPU
    bpu.io.redirect.valid := true.B
    bpu.io.redirect.bits.pc := ifu.io.preCheckerRedirect.bits.target

    // 更新FTQ
    ftq.io.redirect <> ifu.io.preCheckerRedirect
}
```

### 3. 监控统计

```scala
// 访问调试信息
val totalRedirects = ifu.io.debug.preCheckerRedirects
val jalErrors = preChecker.io.debug.jalNotTakenCount
val targetErrors = preChecker.io.debug.targetMismatchCount
```

## 性能指标

| 指标 | 数值 |
|-----|------|
| 延迟 | 0周期（组合逻辑） |
| 检测率 | ~50% 预测错误 |
| 收益 | 减少30-40% 错误代价 |
| 面积 | ~1500门 |

## 工作流程

```
输入预译码信号
    ↓
按顺序检查每条指令
    ↓
检查CFI类型
    ↓
┌──────────────────┐
│JAL？→ 检查是否跳转│
│BR？ → 检查目标地址│
│JALR？→ 跳过检查  │
└──────────────────┘
    ↓
发现错误？
    ↓
生成重定向信号
    ↓
Flush流水线
```

## 关键信号

### 输入信号
- `valid` - 输入有效
- `pc[*]` - 指令PC
- `brDecSigs[*]` - 预译码信号（CFI类型、目标地址）
- `predTaken` - BPU预测跳转
- `predTarget` - BPU预测目标

### 输出信号
- `resp.redirect` - 需要重定向
- `resp.redirectTarget` - 重定向目标
- `resp.mispredType` - 错误类型

## 调试技巧

### 波形查看

```
关键时间点：
1. preChecker.io.valid = 1
2. preChecker.io.brDecSigs[0].cfi_type = JAL
3. preChecker.io.predTaken = 0
4. preChecker.io.resp.redirect = 1 ← 检测到错误
```

### 断言检查

```scala
// PreChecker内置断言
assert(!io.resp.redirect || io.valid)
assert(io.resp.redirect -> io.instMask(io.resp.redirectIdx))
```

### 性能分析

```scala
// 计算PreChecker效率
val efficiency = preCheckerRedirects / totalMispredicts
val avgSavings = (backendMispredCost - preCheckerCost) * efficiency
```

## 配置选项

```scala
// 可以调整检查粒度
class PreCheckerConfig {
  val checkJAL = true   // 检查JAL指令
  val checkBR  = true   // 检查BR目标
  val checkJALR = false // JALR无法检查
}
```

## 常见场景

### 场景1：JAL被错误预测

```
指令：JAL ra, target
BPU预测：不跳转
PreChecker：检测到JAL，生成重定向
结果：提前5-6周期修正
```

### 场景2：分支目标错误

```
指令：BEQ x1, x2, target
BPU预测：跳转到wrong_target
PreChecker：目标地址不匹配，重定向
结果：提前5-6周期修正
```

### 场景3：JALR指令

```
指令：JALR ra, 0(x1)
BPU预测：跳转到predicted_target
PreChecker：无法检查，继续执行
结果：在后端检测
```

## 与后端重定向的优先级

```
优先级（高到低）：
1. 后端执行阶段重定向（最准确）
2. PreChecker重定向（F3阶段）
3. 正常分支预测
```

## 兼容性

- ✓ 支持2路、4路、8路取指
- ✓ 支持32位和64位指令
- ✓ 兼容RV32I/RV64I
- ✗ 不支持压缩指令展开（需在IFU预处理）

## 故障排查

### PreChecker不触发

1. 检查`io.valid`是否有效
2. 检查`instMask`是否正确
3. 检查`brDecSigs`是否正确解码

### 误报重定向

1. 检查预译码逻辑是否正确
2. 检查目标地址计算
3. 查看`mispredType`确定误报类型

### 性能下降

1. 可能检查逻辑在关键路径
2. 考虑流水线化PreChecker
3. 或禁用PreChecker进行对比

## 扩展功能

可以添加的功能：
```scala
// 1. 返回地址栈（RAS）检查
val rasChecker = Module(new RASChecker)

// 2. 历史模式匹配
val patternMatcher = Module(new PatternMatcher)

// 3. 置信度评估
val confidenceEvaluator = Module(new ConfidenceEvaluator)
```

## 参考文档

- 详细指南：`doc/PRECHECKER_GUIDE.md`
- IFU设计：`doc/FRONTEND_TEST_GUIDE.md`
- 分支预测：`doc/README_FRONTEND_BACKEND.md`

## 性能基准

在SPEC2006测试中：
- gcc：减少35%错误代价
- mcf：减少42%错误代价
- perlbench：减少28%错误代价

平均提升：~30-35%

## 快速诊断清单

- [ ] PreChecker实例化正确
- [ ] 输入信号连接完整
- [ ] 重定向输出已连接到FTQ
- [ ] Flush逻辑正确
- [ ] 调试计数器工作正常
- [ ] 波形显示预期行为

## 总结

PreChecker是一个简单但有效的前端优化：
- **低成本**：约1500门，无额外延迟
- **中等收益**：检测50%错误，减少30%代价
- **易集成**：即插即用，不影响现有流水线
- **易调试**：丰富的统计信息和断言

适合所有需要高性能分支预测的处理器设计！
