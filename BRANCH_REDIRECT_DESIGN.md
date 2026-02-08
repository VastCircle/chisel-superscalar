# 分支重定向设计文档

## 核心问题

用户提出的关键问题：
1. **重定向的时机**：什么时候应该触发重定向？
2. **需要刷掉的指令范围**：哪些指令需要被刷掉？理论上不是所有指令都需要被刷掉
3. **状态恢复**：重映射表（MapTable）等需要恢复到分支指令时的状态

## 设计原则

### 1. 重定向时机

**触发时机**：分支指令执行完成（写回）时立即触发

**原因**：
- 不需要等到提交阶段，可以更快地恢复
- 减少性能损失
- 符合现代处理器的设计

**实现位置**：
- `Rob.scala` 的写回阶段检测分支预测错误
- 当 `io.wb_res(w).valid && io.wb_res(w).bits.redirect` 时触发

### 2. 需要刷掉的指令范围

**核心原则**：只有在该分支指令**之后**（按程序顺序）进入流水线的指令才需要被刷掉

**判断方法**：使用 ROB 索引（`rob_idx`）比较
- `rob_idx > mispredict_rob_idx` 的指令需要被刷掉（比分支指令年轻）
- `rob_idx <= mispredict_rob_idx` 的指令继续执行（包括分支指令本身）

**需要刷掉的模块**：
1. **ROB**：清空所有 `rob_idx > mispredict_rob_idx` 的条目
2. **Issue Queue**：清空所有 `rob_idx > mispredict_rob_idx` 的条目
3. **Load Queue**：清空所有 `rob_idx > mispredict_rob_idx` 的条目
4. **Store Queue**：清空所有 `rob_idx > mispredict_rob_idx` 的条目
5. **Rename 流水线**：清空所有比分支指令年轻的指令
6. **前端流水线**：从重定向目标重新取指

**不需要刷掉的**：
- 比分支指令老的指令（`rob_idx < mispredict_rob_idx`）
- 分支指令本身（`rob_idx == mispredict_rob_idx`）

### 3. 状态恢复

#### 3.1 寄存器重命名表（MapTable）

**问题**：当前 `maptable.scala` 中有 `snapshot` 变量但逻辑未实现（第164-168行被注释）

**需要实现**：
1. **快照保存**：在分支指令进入 Rename 阶段时保存快照
   - 识别分支指令：`uop.br_type =/= B_N`
   - 保存整个 `map_table` 到 `snapshot` 数组
   - 需要管理快照索引（与 ROB 索引或 FTQ 指针关联）

2. **快照恢复**：在 redirect 时恢复快照
   - 从重定向信号中获取快照索引
   - 恢复 `map_table := snapshot(snapshotIdx)`
   - 回退快照指针

**关键代码位置**：`src/main/scala/superscalar/backend/rename/maptable.scala`

#### 3.2 自由寄存器列表（FreeList）

**当前状态**：已有 redirect 支持（第73-83行），但需要验证

**需要检查**：
1. `archHeadPtr` 是否在分支指令时被正确保存
2. redirect 时是否正确恢复到 `archHeadPtr`
3. 可能需要实现快照机制（类似 MapTable）

**关键代码位置**：`src/main/scala/superscalar/backend/rename/freelist.scala`

#### 3.3 ROB 指针回退

**需要实现**：
1. 回退 `enqPtr` 到 `mispredict_rob_idx + 1`
2. 清空所有 `rob_idx > mispredict_rob_idx` 的 ROB 条目
3. 需要实现循环队列的年龄比较逻辑

**关键代码位置**：`src/main/scala/superscalar/backend/rob/Rob.scala`

## 实现细节

### 1. 指令年龄比较逻辑

ROB 是循环队列，需要实现正确的年龄比较：

```scala
// 判断 robIdx1 是否比 robIdx2 年轻（在循环队列中）
def isYounger(robIdx1: UInt, robIdx2: UInt, enqPtr: RobPtr): Bool = {
  val ptr1 = RobPtr(false.B, robIdx1)
  val ptr2 = RobPtr(false.B, robIdx2)
  
  // 如果两个指针在同一侧（都小于或都大于 enqPtr），直接比较
  // 如果跨越边界，需要特殊处理
  val sameSide = (ptr1 < enqPtr) === (ptr2 < enqPtr)
  Mux(sameSide, 
      ptr1 > ptr2,  // 同一侧：较大的索引更年轻
      ptr1 < enqPtr && ptr2 >= enqPtr  // 跨越边界：ptr1 在左侧（更年轻）
  )
}
```

### 2. ROB 分支预测错误检测

```scala
// 检测分支预测错误
val branchMispredicts = Wire(Vec(ssParams.writebackWidth, Bool()))
val mispredictRobIdxs = Wire(Vec(ssParams.writebackWidth, UInt(log2Ceil(robSize).W)))
val mispredictTargets = Wire(Vec(ssParams.writebackWidth, UInt(ssParams.vaddrBitsExtended.W)))

// 扫描所有写回数据
for (w <- 0 until ssParams.writebackWidth) {
  val wb = io.wb_res(w)
  branchMispredicts(w) := wb.valid && wb.bits.redirect
  mispredictRobIdxs(w) := wb.bits.robIdx
  mispredictTargets(w) := wb.bits.redirectTarget
}

// 找到最早的分支预测错误（rob_idx 最小的）
val hasMispredict = branchMispredicts.reduce(_ || _)
val earliestMispredictIdx = PriorityEncoder(branchMispredicts)
val mispredictRobIdx = mispredictRobIdxs(earliestMispredictIdx)
val mispredictTarget = mispredictTargets(earliestMispredictIdx)

// 生成 flush 信号
io.flush := hasMispredict
io.redirect_target := Mux(hasMispredict, mispredictTarget, 0.U)

// 回退 ROB 指针
when(hasMispredict) {
  enqPtr := mispredictRobIdx + 1.U
  
  // 清空所有比分支指令年轻的 ROB 条目
  for (i <- 0 until robSize) {
    val idx = RobPtr(false.B, i.U)
    val isYounger = isYounger(idx, mispredictRobIdx, enqPtr)
    when(isYounger) {
      robMem(i).valid := false.B
      robMem(i).executed := false.B
    }
  }
}
```

### 3. MapTable 快照实现

```scala
// 快照索引管理
val snapshotPtr = RegInit(0.U(log2Ceil(ssParams.renameSnapshotNum).W))
val snapshotValid = RegInit(VecInit(Seq.fill(ssParams.renameSnapshotNum)(false.B)))

// 当分支指令进入 Rename 时保存快照
when(branch_instruction_in_rename) {
  snapshot(snapshotPtr) := map_table  // 保存整个映射表
  snapshotValid(snapshotPtr) := true.B
  snapshotPtr := snapshotPtr + 1.U
}

// 当 redirect 时恢复快照
when(io.redirect) {
  // 找到对应的快照索引（需要从重定向信号中获取）
  val snapshotIdx = // 从重定向信号中获取，或通过 ROB 索引查找
  when(snapshotValid(snapshotIdx)) {
    map_table := snapshot(snapshotIdx)
    snapshotPtr := snapshotIdx  // 回退快照指针
  }
}
```

## 实施顺序

1. **第一步**：实现指令年龄比较逻辑（`isYounger` 函数）
2. **第二步**：修复 ROB 的分支预测错误检测和指针回退
3. **第三步**：实现 MapTable 快照机制
4. **第四步**：验证和修复 FreeList 的 redirect 恢复
5. **第五步**：修复 Issue Queue 的 flush 逻辑（只清空年轻指令）
6. **第六步**：修复 LSU 的 flush 处理（只清空年轻指令）
7. **第七步**：完善后端重定向信号生成
8. **第八步**：测试和调试

## 注意事项

1. **循环队列边界**：ROB 是循环队列，比较指令年龄时需要正确处理边界情况
2. **快照管理**：快照数量有限（`renameSnapshotNum`），需要管理快照的分配和释放
3. **快照索引关联**：快照索引需要与分支指令的 ROB 索引或 FTQ 指针关联
4. **多分支处理**：如果同一周期有多个分支预测错误，需要选择最早的那一个（rob_idx 最小的）
5. **状态一致性**：确保所有模块（ROB、MapTable、FreeList、Issue Queue 等）的状态恢复保持一致

## 相关文件

- `src/main/scala/superscalar/backend/rob/Rob.scala` - ROB 核心逻辑
- `src/main/scala/superscalar/backend/rename/maptable.scala` - 寄存器重命名表
- `src/main/scala/superscalar/backend/rename/freelist.scala` - 自由寄存器列表
- `src/main/scala/superscalar/backend/Backend.scala` - 后端顶层
- `src/main/scala/superscalar/backend/issue/issue.scala` - Issue Queue
- `src/main/scala/superscalar/lsu/LSU.scala` - Load/Store Unit
