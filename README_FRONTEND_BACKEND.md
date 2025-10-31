# 前后端分离架构说明

## 架构概述

处理器现在分为两个主要部分：

### Frontend（前端）
负责取指和分支预测，包含：
- **取指单元（Fetch Unit）**：从指令内存读取指令
- **分支历史表（BHT）**：2-bit 饱和计数器，预测分支是否跳转
- **分支目标缓冲（BTB）**：缓存分支目标地址

### Backend（后端）
负责指令执行，包含：
- **译码阶段（Decode）**：指令译码
- **发射阶段（Issue）**：指令发射队列
- **执行阶段（Execute）**：ALU 执行单元
- **重排序缓冲（ROB）**：乱序执行的提交
- **寄存器文件（RegFile）**：物理寄存器

## 前后端接口

### Frontend → Backend
```scala
class FrontendPacket {
  val valid: Bool                // 指令是否有效
  val pc: UInt                   // 程序计数器
  val inst: UInt(32.W)          // 指令
  val predTaken: Bool           // 预测是否跳转
  val predTarget: UInt          // 预测的跳转目标
}
```

### Backend → Frontend
```scala
{
  val flush: Bool                // 刷新流水线（分支预测错误）
  val redirectPC: UInt          // 重定向的 PC
  val branchUpdate: Valid {     // 分支预测器更新
    val pc: UInt
    val taken: Bool
    val target: UInt
  }
}
```

## 分支预测机制

### 1. 分支历史表（BHT）
- **容量**：256 项
- **预测方式**：2-bit 饱和计数器
- **状态转换**：
  ```
  00 (强不跳转) → 01 → 10 → 11 (强跳转)
  ```
- **预测规则**：最高位为 1 时预测跳转

### 2. 分支目标缓冲（BTB）
- **容量**：128 项
- **组织方式**：直接映射
- **存储内容**：分支指令的 PC 和目标地址

### 3. 预测流程
1. Frontend 使用当前 PC 查询 BHT 和 BTB
2. 如果 BHT 预测跳转 **且** BTB 命中，则：
   - 下一周期 PC = BTB 中的目标地址
3. 否则：
   - 顺序取指：PC = PC + fetchWidth * 4

### 4. 预测错误处理
1. Backend 检测到分支预测错误时：
   - 置 `flush = true`
   - 提供正确的 PC（`redirectPC`）
   - 发送分支更新信号（`branchUpdate`）
2. Frontend 收到 flush 信号后：
   - 清空流水线
   - 更新 PC 到正确的地址
   - 更新 BHT 和 BTB

## 文件说明

### 新增文件
- **`Frontend.scala`**：前端模块，包含取指和分支预测
  - `BranchHistoryTable`：分支历史表
  - `BranchTargetBuffer`：分支目标缓冲
  - `Frontend`：前端顶层模块
  
- **`Backend.scala`**：后端模块，包含译码到提交的所有阶段
  - `Backend`：后端顶层模块
  
- **`CoreWithFrontendBackend.scala`**：使用前后端分离架构的新核心
  - `SuperscalarCoreV2`：新的处理器核心
  - `SuperscalarCoreWithMemV2`：带内存的顶层模块

### 保留文件
- **`Core.scala`**：原始的单体架构（保留用于参考）
- **`Fetch.scala`**：原始的取指模块（可用于参考）

## 使用方法

### 方式一：使用原始架构
```scala
val core = Module(new SuperscalarCore)
```

### 方式二：使用前后端分离架构
```scala
val core = Module(new SuperscalarCoreV2)
```

### 生成 Verilog

修改 `GenerateVerilog.scala`：

```scala
// 使用新架构
ChiselStage.emitSystemVerilog(
  new SuperscalarCoreWithMemV2,
  args = Array("--target-dir", "generated"),
  firtoolOpts = Array("--disable-all-randomization", "--strip-debug-info")
)
```

## 性能优化建议

### 1. 分支预测器优化
- **增加 BHT 容量**：提高预测准确率
- **使用全局历史**：Global History Register (GHR)
- **两级自适应预测**：Gshare, Gselect
- **返回地址栈（RAS）**：优化函数返回

### 2. BTB 优化
- **增加容量**：减少冲突
- **组相联**：提高命中率
- **压缩存储**：节省面积

### 3. 前端带宽
- **更宽的取指**：一次取更多指令
- **指令队列**：解耦前后端
- **预取**：减少取指延迟

## 调试技巧

### 1. 查看分支预测行为
在仿真时添加打印：
```scala
when(frontend.io.toBackend.valid) {
  printf("PC: 0x%x, Pred: %b, Target: 0x%x\n",
    frontend.io.toBackend.bits(0).pc,
    frontend.io.toBackend.bits(0).predTaken,
    frontend.io.toBackend.bits(0).predTarget)
}
```

### 2. 监控分支预测准确率
```scala
val branchCount = RegInit(0.U(32.W))
val mispredCount = RegInit(0.U(32.W))

when(backend.io.toFrontend.branchUpdate.valid) {
  branchCount := branchCount + 1.U
}

when(backend.io.toFrontend.flush) {
  mispredCount := mispredCount + 1.U
}
```

## 下一步计划

- [ ] 实现完整的分支处理逻辑
- [ ] 添加返回地址栈（RAS）
- [ ] 实现更高级的分支预测算法
- [ ] 添加指令队列以解耦前后端
- [ ] 优化前后端之间的握手协议
- [ ] 添加性能计数器


