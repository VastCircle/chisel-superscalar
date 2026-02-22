# BOOM 分支预测器粒度分析

## 问题

分支预测器是以取指块（fetch block）为粒度进行预测的吗？

## 答案

**不是完全以取指块为粒度，而是混合粒度：**
- **索引计算**：以取指块为粒度
- **存储和预测**：以指令槽位（instruction slot）为粒度

## 详细分析

### 1. 索引计算粒度（取指块级别）

**位置**: `generators/boom/src/main/scala/ifu/frontend.scala:163`

```scala
def fetchIdx(addr: UInt) = addr >> log2Ceil(fetchBytes)
```

**工作原理**：
- 使用取指块的起始地址计算索引
- `fetchBytes` 是每个取指块的字节数（例如 16 字节）
- 索引基于取指块对齐的地址

**示例**：
```
PC = 0x1000, fetchBytes = 16
fetchIdx = 0x1000 >> 4 = 0x100

PC = 0x1004, fetchBytes = 16  
fetchIdx = 0x1004 >> 4 = 0x100  // 同一个取指块，相同索引

PC = 0x1010, fetchBytes = 16
fetchIdx = 0x1010 >> 4 = 0x101  // 不同的取指块，不同索引
```

### 2. 存储粒度（指令槽位级别）

**位置**: `generators/boom/src/main/scala/ifu/bpd/btb.scala:65-66`

```scala
val meta = Seq.fill(nWays) { SyncReadMem(nSets, Vec(bankWidth, UInt(btbMetaSz.W))) }
val btb  = Seq.fill(nWays) { SyncReadMem(nSets, Vec(bankWidth, UInt(btbEntrySz.W))) }
```

**存储结构**：
- 每个表项（entry）存储 `Vec(bankWidth, ...)`
- `bankWidth = fetchWidth / nBanks`
- 每个指令槽位都有独立的预测数据

**示例**（假设 `fetchWidth = 4`, `nBanks = 1`, `bankWidth = 4`）：
```
表项 [fetchIdx=0x100]:
  [0] 指令槽位 0 的预测数据
  [1] 指令槽位 1 的预测数据
  [2] 指令槽位 2 的预测数据
  [3] 指令槽位 3 的预测数据
```

### 3. 预测粒度（指令槽位级别）

**位置**: `generators/boom/src/main/scala/ifu/bpd/predictor.scala:127-129`

```scala
class BranchPredictionBankResponse(implicit p: Parameters) extends BoomBundle()(p) {
  val f1 = Vec(bankWidth, new BranchPrediction)
  val f2 = Vec(bankWidth, new BranchPrediction)
  val f3 = Vec(bankWidth, new BranchPrediction)
}
```

**预测输出**：
- 每个阶段（F1, F2, F3）都为每个指令槽位提供独立的预测
- `BranchPrediction` 包含：
  - `taken`: 是否预测 taken
  - `is_br`: 是否是分支指令
  - `is_jal`: 是否是 JAL 指令
  - `predicted_pc`: 预测的目标 PC

### 4. 多 Bank 处理

**位置**: `generators/boom/src/main/scala/ifu/bpd/predictor.scala:325-359`

当 ICache 使用多个 bank 时（`nBanks = 2`）：

```scala
// 每个 bank 独立预测
banked_predictors(0).io.f0_pc := bankAlign(io.f0_req.bits.pc)
banked_predictors(1).io.f0_pc := nextBank(io.f0_req.bits.pc)

// 合并结果
when (bank(io.resp.f1.pc) === 0.U) {
  for (i <- 0 until bankWidth) {
    io.resp.f1.preds(i)           := banked_predictors(0).io.resp.f1(i)
    io.resp.f1.preds(i+bankWidth) := banked_predictors(1).io.resp.f1(i)
  }
}
```

**工作原理**：
1. 每个 bank 独立进行预测（基于各自的 PC）
2. 每个 bank 为 `bankWidth` 个指令槽位提供预测
3. 最终合并为 `fetchWidth` 个预测结果

### 5. 实际例子

**场景**：`fetchWidth = 4`, `nBanks = 1`, `bankWidth = 4`, `fetchBytes = 16`

**取指块**：PC = 0x1000，包含 4 条指令

**预测过程**：

1. **索引计算**（取指块粒度）：
   ```
   fetchIdx = 0x1000 >> 4 = 0x100
   ```

2. **表访问**（一次访问）：
   ```
   从 BTB 表读取 entry[0x100]，包含 4 个槽位的数据：
     entry[0x100][0] = 槽位 0 的预测（可能是分支，目标 PC = 0x2000）
     entry[0x100][1] = 槽位 1 的预测（不是分支）
     entry[0x100][2] = 槽位 2 的预测（可能是 JAL，目标 PC = 0x3000）
     entry[0x100][3] = 槽位 3 的预测（不是分支）
   ```

3. **预测输出**（指令槽位粒度）：
   ```
   preds[0]: taken=true, is_br=true, predicted_pc=0x2000
   preds[1]: taken=false, is_br=false
   preds[2]: taken=true, is_jal=true, predicted_pc=0x3000
   preds[3]: taken=false, is_br=false
   ```

4. **前端处理**（指令槽位粒度）：
   ```scala
   val f1_redirects = (0 until fetchWidth) map { i =>
     s1_valid && f1_mask(i) && s1_bpd_resp.preds(i).predicted_pc.valid &&
     (s1_bpd_resp.preds(i).is_jal ||
       (s1_bpd_resp.preds(i).is_br && s1_bpd_resp.preds(i).taken))
   }
   ```
   前端检查每个指令槽位的预测，决定是否需要重定向。

### 6. 为什么这样设计？

#### 6.1 索引以取指块为粒度

**优点**：
- ✅ **减少索引空间**：索引数量 = 地址空间 / fetchBytes
- ✅ **对齐访问**：与 ICache 的访问模式一致
- ✅ **简化硬件**：一次计算一个索引

**缺点**：
- ❌ 同一个取指块内的不同指令共享索引
- ❌ 需要额外的槽位索引来区分同一块内的指令

#### 6.2 存储和预测以指令槽位为粒度

**优点**：
- ✅ **精确预测**：每个指令槽位都有独立的预测
- ✅ **支持多条分支**：一个取指块内可以有多个分支
- ✅ **灵活处理**：可以处理不同位置的分支指令

**缺点**：
- ❌ **存储开销**：每个表项需要存储多个槽位的数据
- ❌ **硬件复杂度**：需要为每个槽位单独处理

### 7. 存储开销分析

**BTB 存储结构**：
```scala
// 每个表项存储 bankWidth 个槽位的数据
val meta = SyncReadMem(nSets, Vec(bankWidth, UInt(btbMetaSz.W)))
val btb  = SyncReadMem(nSets, Vec(bankWidth, UInt(btbEntrySz.W)))
```

**存储开销**：
- 假设 `nSets = 128`, `bankWidth = 4`, `btbMetaSz = 10`, `btbEntrySz = 14`
- Meta 表：`128 × 4 × 10 = 5,120` 位
- BTB 表：`128 × 4 × 14 = 7,168` 位
- 总计：`12,288` 位 ≈ `1.5 KB`

如果以取指块为粒度（只存储一个预测）：
- Meta 表：`128 × 10 = 1,280` 位
- BTB 表：`128 × 14 = 1,792` 位
- 总计：`3,072` 位 ≈ `0.375 KB`

**开销增加**：约 4 倍（因为 `bankWidth = 4`）

### 8. 与其他设计的对比

| 设计 | 索引粒度 | 存储粒度 | 预测粒度 | 优点 | 缺点 |
|------|---------|---------|---------|------|------|
| **BOOM** | 取指块 | 指令槽位 | 指令槽位 | 精确预测，支持多分支 | 存储开销大 |
| **纯块粒度** | 取指块 | 取指块 | 取指块 | 存储开销小 | 精度低，不支持多分支 |
| **纯指令粒度** | 指令 | 指令 | 指令 | 最精确 | 索引空间大，硬件复杂 |

### 9. 总结

**BOOM 的分支预测器采用混合粒度设计**：

1. **索引计算**：以取指块为粒度
   - 使用 `fetchIdx = PC >> log2Ceil(fetchBytes)`
   - 一次计算一个索引

2. **存储结构**：以指令槽位为粒度
   - 每个表项存储 `Vec(bankWidth, ...)`
   - 每个指令槽位有独立的预测数据

3. **预测输出**：以指令槽位为粒度
   - 为每个指令槽位提供独立的预测
   - 支持一个取指块内多条分支指令

4. **设计权衡**：
   - ✅ 平衡了存储开销和预测精度
   - ✅ 支持现代处理器的宽取指需求
   - ✅ 与 ICache 的 bank 结构匹配

这种设计使得 BOOM 能够在保持合理存储开销的同时，为宽取指流水线提供精确的分支预测。

## 相关代码文件

- `generators/boom/src/main/scala/ifu/frontend.scala`: `fetchIdx` 定义
- `generators/boom/src/main/scala/ifu/bpd/predictor.scala`: 预测器顶层，bank 合并逻辑
- `generators/boom/src/main/scala/ifu/bpd/btb.scala`: BTB 存储结构
- `generators/boom/src/main/scala/ifu/bpd/tage.scala`: TAGE 存储结构
