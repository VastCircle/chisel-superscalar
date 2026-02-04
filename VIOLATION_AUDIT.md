# 访存违例检查审计报告

## 当前实现情况

### ✅ 已实现的违例检查

#### 1. RAW (Read After Write) - Store to Load 违例
**位置**：
- `StoreUnit.scala:116-122` - Store 流水线 s1 阶段检查
- `LoadUnit.scala:196-200` - Load 流水线 s2 阶段检查
- `LoadQueue.scala:109-135` - LoadQueue RAW 检查逻辑

**实现状态**：
- ✅ Store 执行时检查 LoadQueue 中是否有更年轻的 Load 已执行
- ✅ 地址匹配（cache line 级别）
- ⚠️ **问题**：`LoadQueue.scala:118` 使用 `entry.uop.sqIdx > rawCheckSqIdx` 比较年龄，但应该使用 `lqIdx` 比较 Load 之间的年龄
- ⚠️ **问题**：地址匹配只检查 cache line（6 位），没有字节级匹配
- ⚠️ **问题**：没有检查 Load 是否已经获得数据（datavalid）或正在等待 refill（miss）

**参考**：XiangShan 设计文档要求：
- 检查 LoadQueue 中已完成的 Load（datavalid）和正在等待 refill 的 Load（miss）
- 字节级地址匹配
- 找到最老的违例 Load

### ❌ 缺失的违例检查

#### 2. WAR (Write After Read) - Load to Store 违例
**状态**：❌ **未实现**

**需求**：
- 当 Load 执行时，检查 StoreQueue 中是否有更年轻的 Store 已执行
- 如果 Load 读取了旧数据，但后续有 Store 写入相同地址，可能导致顺序错误
- 在单核环境下通常不是问题（因为 Store 会前递数据），但在某些情况下可能需要检查

**参考**：XiangShan 设计文档中未明确提到 WAR 检查（因为 Store-to-Load forwarding 已经处理了这种情况）

#### 3. WAW (Write After Write) - Store to Store 违例
**状态**：❌ **未实现**

**需求**：
- 当 Store 执行时，检查 StoreQueue 中是否有更年轻的 Store 已执行
- 如果两个 Store 写入相同地址，需要确保提交顺序正确
- 通常通过 StoreQueue 的顺序提交保证，但可能需要显式检查

**参考**：XiangShan 设计文档中未明确提到 WAW 检查（因为 StoreQueue 的顺序提交已经保证）

#### 4. RAR (Read After Read) - Load to Load 违例
**状态**：❌ **未实现**

**需求**：
- 多核环境下，如果两个 Load 之间有另一个核的 Store，可能导致顺序错误
- 当 DCache 收到 Probe 请求时，需要标记相关 Load 为 release
- Load 执行时检查 LoadQueue 中是否有更年轻的 Load 已执行且被标记为 release

**参考**：XiangShan 设计文档 `LoadQueueRAR.md` 详细描述了 RAR 检查机制

## 问题总结

### 1. RAW 检查的问题

#### 问题 1：年龄比较错误
**位置**：`LoadQueue.scala:118`
```scala
val isYounger = entry.uop.sqIdx > rawCheckSqIdx
```
**问题**：使用 `sqIdx` 比较 Load 之间的年龄，应该使用 `lqIdx` 或 `robIdx`

#### 问题 2：地址匹配粒度
**位置**：`LoadQueue.scala:119`
```scala
val addrMatch = (entry.paddr.bits(PAddrBits-1, 6) === rawCheckPaddr(PAddrBits-1, 6))
```
**问题**：只检查 cache line（6 位），应该使用字节级匹配（类似 StoreQueue forward 的 `byteOverlap`）

#### 问题 3：检查条件不完整
**位置**：`LoadQueue.scala:117`
```scala
val isValid = entry.valid && entry.executed
```
**问题**：应该检查：
- Load 已经获得数据（`datavalid`）或
- Load 正在等待 refill（`miss`）
- 这些 Load 可能没有 forward 到 Store 的数据

### 2. 缺失的违例检查

#### WAR 检查
- 单核环境下通常不需要（Store-to-Load forwarding 已处理）
- 多核环境下可能需要

#### WAW 检查
- 通常通过 StoreQueue 的顺序提交保证
- 可能需要显式检查以确保正确性

#### RAR 检查
- 多核环境下必需
- 需要实现 LoadQueueRAR 模块
- 需要处理 DCache Probe 请求

## 建议的修复和实现

### 优先级 1：修复 RAW 检查
1. 修复年龄比较逻辑（使用 `lqIdx` 或 `robIdx`）
2. 实现字节级地址匹配
3. 添加检查条件（datavalid 或 miss）

### 优先级 2：实现 RAR 检查
1. 实现 LoadQueueRAR 模块
2. 处理 DCache Probe 请求
3. 在 Load 执行时检查 RAR 违例

### 优先级 3：实现 WAR/WAW 检查（如果需要）
1. 评估是否需要 WAR/WAW 检查
2. 如果需要，实现相应的检查逻辑
