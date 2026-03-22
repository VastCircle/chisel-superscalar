基于代码，整理一下 XiangShan 中 **store miss** 的完整流程。

---

## XiangShan Store Miss 流程概览

### 一、整体路径

Store 从 Sbuffer 发出后，在 DCache MainPipe 中会走 s0→s1→s2，在 s2 做 tag 检查：

- **Hit**：进 s3 写数据，发 `store_hit_resp`，Sbuffer 释放 entry
- **Miss**：不进 s3，而是走 MissQueue 路径，最终通过 refill 完成写回

---

### 二、Store Miss 的两种结果

#### 1. 成功进入 MissQueue（正常 miss 路径）

**步骤：**

1. **MainPipe s2** 发现 store miss：
   - `s2_can_go_to_mq = true`（store 可以进 MissQueue）
   - `miss_req` 发往 MissQueue，带上 `id`、`store_data`、`store_mask`

2. **MissQueue**：
   - 分配 MSHR
   - 向 L2 发 Acquire
   - L2 返回 Grant 后，把 refill 数据与 store 数据合并（`mergePutData`）
   - 合并结果写入 `refill_and_store_data`

3. **Refill 回 MainPipe**：
   - MissQueue 发 `main_pipe_req`（refill 请求），带 `id`、合并后的 `store_data`、`store_mask`
   - MainPipe 收到 `refill_info`（含合并数据）
   - 在 s2→s3 完成 tag/data/meta 写回

4. **完成**：
   - MainPipe 发 `store_hit_resp`，`id` 为原 sbuffer entry
   - Sbuffer 收到后释放对应 entry

```816:820:src/main/scala/xiangshan/cache/dcache/mainpipe/MainPipe.scala
io.store_hit_resp.valid := s3_valid && (s3_store_can_go || (s3_miss_can_go && s3_req.isStore))
...
io.store_hit_resp.bits.id := s3_req.id
```

---

#### 2. 无法进入 MissQueue → Replay

当 MissQueue 或 Writeback 阻塞时，会走 replay 路径：

```455:456:src/main/scala/xiangshan/cache/dcache/mainpipe/MainPipe.scala
val replay = !io.miss_req.ready || io.wbq_block_miss_req
```

触发条件：

- `!io.miss_req.ready`：MissQueue 满，无法接收新 miss
- `io.wbq_block_miss_req`：Writeback 队列阻塞 miss 请求

此时 MainPipe 不发 `miss_req`，而是发 `store_replay_resp`：

```810:814:src/main/scala/xiangshan/cache/dcache/mainpipe/MainPipe.scala
io.store_replay_resp.valid := s2_valid && s2_can_go_to_mq && replay && s2_req.isStore
io.store_replay_resp.bits.data := DontCare
io.store_replay_resp.bits.miss := true.B
io.store_replay_resp.bits.replay := true.B
io.store_replay_resp.bits.id := s2_req.id
```

**Sbuffer 侧：**

- 收到 `replay_resp` 后，不释放 entry
- 置 `w_timeout := true`，保持 `state_inflight`
- 用 `missqReplayCount` 计数延时
- 超时后，该 entry 被优先选为 eviction，再次发往 DCache

```741:747:src/main/scala/xiangshan/mem/sbuffer/Sbuffer.scala
when (io.dcache.replay_resp.fire) {
  missqReplayCount(replay_resp_id) := 0.U
  stateVec(replay_resp_id).w_timeout := true.B
  ...
}
```

---

### 三、流程小结

| 情况 | MainPipe 行为 | Sbuffer 行为 |
|------|---------------|--------------|
| Store Hit | s2→s3 写 cache，发 `store_hit_resp` | 收到 hit_resp，释放 entry |
| Store Miss，MQ 可接受 | 发 `miss_req` 进 MissQueue，等 refill 后写 cache，再发 `store_hit_resp` | 收到 hit_resp，释放 entry |
| Store Miss，MQ 满或 WB 阻塞 | 发 `store_replay_resp`，不发 `miss_req` | 收到 replay_resp，保持 inflight，延时后重发 |

---

### 四、要点

1. **Store miss 不会直接丢数据**：要么进 MissQueue 等 refill 后写回，要么 replay 后重发。
2. **MissQueue 负责合并**：L2 refill 数据与 store 数据在 MissQueue 中合并，再通过 refill 路径写回 cache。
3. **Sbuffer 只区分两种 resp**：`hit_resp` 表示写完成并释放；`replay_resp` 表示需要延时后重发。
4. **Replay 的代价**：会多占用 sbuffer entry 一段时间，并增加一次重发延迟。