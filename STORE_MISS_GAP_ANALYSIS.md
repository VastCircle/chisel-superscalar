# Store Miss 流程对比：Xiangshan vs 当前实现

基于 `xiangshan的store_miss.md` 与当前代码的对比分析。

---

## 一、Xiangshan Store Miss 流程概览（目标行为）

| 情况 | MainPipe 行为 | SBuffer 行为 |
|------|---------------|--------------|
| Store Hit | s2→s3 写 cache，发 `store_hit_resp` | 收到 hit_resp，释放 entry |
| Store Miss，MQ 可接受 | 发 `miss_req` 进 MissQueue，等 refill 后写 cache，再发 `store_hit_resp` | 收到 hit_resp，释放 entry |
| Store Miss，MQ 满或 WB 阻塞 | 发 `store_replay_resp`，**不发** `miss_req` | 收到 replay_resp，保持 inflight，延时后重发 |

---

## 二、当前实现 vs Xiangshan 的差异

### 1. MainPipe

| 功能 | Xiangshan | 当前实现 | 状态 |
|------|-----------|----------|------|
| Store miss 发 miss_req | s2 发现 miss → 发 miss_req | s2_store_miss → store_miss_alloc | ✅ 已有 |
| MissQueue 满时 | 发 `store_replay_resp`，不 stall | s3_ready 依赖 store_miss_alloc.ready → **s2 stall** | ❌ 缺失 |
| WBQ 阻塞检查 | `wbq_block_miss_req` 为真时也发 replay | 无 | ❌ 缺失 |
| store_replay_resp 输出 | 有，含 id、miss、replay | 无 | ❌ 缺失 |

**当前问题**：当 MissQueue 满或 WBQ 阻塞时，MainPipe 会 stall 整个 store 流水线（s2 不 fire），SBuffer 一直等 dcacheResp 但永远收不到，可能导致死锁或资源耗尽。

**Xiangshan 做法**：不 stall，发 `store_replay_resp`，让 SBuffer 知道“这次没成功，稍后重发”。

---

### 2. SBuffer

| 功能 | Xiangshan | 当前实现 | 状态 |
|------|-----------|----------|------|
| dcacheResp 区分 | hit_resp vs replay_resp | 只有 id + miss，无 replay 标志 | ❌ 缺失 |
| replay 时行为 | 不释放 entry，保持 state_inflight，置 w_timeout | miss 时清除 state_inflight，保留 entry | ⚠️ 不同 |
| missqReplayCount | 有，用于延时 | 无 | ❌ 缺失 |
| w_timeout 状态 | 有，replay 后置位 | 无 | ❌ 缺失 |
| 替换优先级 | w_timeout 的 entry 优先选为 eviction | 无此逻辑 | ❌ 缺失 |

**当前行为**：miss 时清除 `state_inflight`，entry 会很快再次成为 `isDcacheReqCandidate`，可能立刻重发。若 MissQueue 仍满，会反复重发、反复 miss，形成忙等。

**Xiangshan 行为**：replay 时**保持** `state_inflight`，用 `missqReplayCount` 延时，超时后才优先选为 eviction 重发，避免忙等。

---

### 3. WritebackQueue 阻塞

| 功能 | Xiangshan | 当前实现 | 状态 |
|------|-----------|----------|------|
| WBQ 地址冲突 | `wbq_block_miss_req`：store miss 地址与 WBQ 中写回地址冲突时 block | MissQueue 已有 `wbq_block_addr` 用于 Load/Store 分配 | ⚠️ 需确认 |
| block 含义 | 不能发 miss_req，应发 replay | - | - |

**说明**：当 store miss 的 block 地址与 WBQ 中正在写回的 victim 地址相同，需等 WBQ 完成，否则可能产生数据错误。此时应发 replay 而非发 miss_req。

---

## 三、需要补充的部分（清单）

### MainPipe

1. **新增 `store_replay_resp` 输出**（或扩展现有 `store_resp`）：
   - 增加 `replay` 位，表示“需要 SBuffer 延时后重发”
   - 当 `s2_store_miss && replay` 时拉高

2. **定义 replay 条件**：
   ```scala
   val replay = !io.store_miss_alloc.ready || io.wbq_block_miss_req
   ```

3. **新增 `wbq_block_miss_req` 输入**：
   - 由 NonBlockingDCache 根据 store miss 的 block 地址与 WritebackQueue 的 block_addr 比较生成

4. **修改 s2/s3 逻辑**：
   - 当 `s2_store_miss && replay` 时：**不发** store_miss_alloc，**发** store_replay_resp，s2 可以 fire
   - 当 `s2_store_miss && !replay` 时：发 store_miss_alloc，等 ready 后 s2 fire（保持现有逻辑）

### SBuffer

1. **扩展 dcacheResp**：
   - 增加 `replay: Bool`，或单独 `replay_resp: Valid(id)`

2. **扩展 SbufferEntryState**：
   - 增加 `w_timeout: Bool`

3. **增加 missqReplayCount**：
   - 每个 entry 一个计数器，replay 时清零，之后每周期 +1

4. **replay 响应处理**：
   ```scala
   when (io.dcacheResp.valid && io.dcacheResp.bits.replay) {
     stateVec(resp_id).w_timeout := true.B
     // 保持 state_inflight（不清除）
     missqReplayCount(resp_id) := 0.U
   }
   ```

5. **替换/eviction 优先级**：
   - 在 `isDcacheReqCandidate` 或 eviction 选择逻辑中，`w_timeout && missqReplayCount 超阈值` 的 entry 优先被选

6. **hit 响应处理**（保持）：
   - 清除 state_inflight，释放 entry

### NonBlockingDCache / 顶层连接

1. **生成 wbq_block_miss_req**：
   - store miss 的 block 地址与 `writebackQueue.io.block_addr` 任一冲突 → block

2. **连接 store_replay_resp 到 SBuffer**：
   - SBuffer 的 dcacheResp 需能区分 hit / miss_success / replay

---

## 四、数据流小结

```
Store Miss 且 MQ 可接受:
  SBuffer → MainPipe → store_miss_alloc → MissQueue → refill → MainPipe s3 → store_resp(success)
  SBuffer 收到 success → 释放 entry

Store Miss 且 MQ 满 或 WBQ 阻塞:
  MainPipe s2 发现 replay → 发 store_replay_resp（不发 miss_req）
  SBuffer 收到 replay → 保持 inflight，置 w_timeout，missqReplayCount 计数
  超时后 → 该 entry 优先被选为 eviction → 再次发往 DCache
```

---

## 五、参考：Xiangshan 相关代码位置（文档引用）

- MainPipe replay: `replay = !io.miss_req.ready || io.wbq_block_miss_req`
- store_replay_resp: `s2_valid && s2_can_go_to_mq && replay && s2_req.isStore`
- Sbuffer replay 处理: `when (io.dcache.replay_resp.fire) { w_timeout := true.B; ... }`
