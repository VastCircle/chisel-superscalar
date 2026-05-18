# ICache 设计说明

这份文档描述的是当前代码里的 `superscalar.frontend.icache.ICache` 实现。

当前活跃源码：

- `ICache.scala`
- `ICacheFrontend.scala`
- `ICachePipe.scala`
- `ICacheReplayQueue.scala`
- `ICacheFetchQueue.scala`
- `ICacheMSHR.scala`
- `ICacheMissUnit.scala`
- `ICacheIntents.scala`
- `ICacheTypes.scala`
- `ICacheUtils.scala`

## 1. 总体定位

当前这版 `icache` 是一个：

- `VIPT` 风格的取指 cache
- 命中主路径写成显式 `s0/s1/s2` 的 pipeline
- 带 `MSHR` 的基本 non-blocking icache
- 对 IFU 按序返回响应的前端 cache

最关键的变化是：

- `io.req` 不再先经过 `fetchQueue -> MetaPipe -> WayLookup -> MainPipe`
- 现在是直接进入 `ICachePipe`
- `TLB lookup` 和 `tag/data array read` 在 `s0` 同拍发起

所以现在的主路径更接近你想要的 VIPT 组织。

## 2. 顶层结构

顶层 [ICache.scala](/home/wzy/project/superscalar/src/main/scala/superscalar/frontend/icache/ICache.scala:12) 只做两类事情：

- 例化并连接各个子模块
- 持有真正的 array 资源：
  - `tagArray`
  - `dataArray`
  - `vbArray`

活跃子模块如下。

### 2.1 `ICacheFrontend`

职责：

- 接收 `io.req`
- 根据 `fetchQueue` 是否可分配、`pipe` 是否可接收，决定 `req.ready`
- 只从 `fetchQueue.head` 返回 `io.resp`

所以它负责：

- 外部请求握手
- 按序 response

它不负责 TLB 和 cache lookup。

### 2.2 `ICachePipe`

职责：

- 命中关键路径的 `s0/s1/s2`
- 新请求与 replay 请求的仲裁
- `s0` 发 TLB 与 array read
- `s1` 判定 hit / miss / merge / replay
- `s2` 写回 `fetchQueue` / `MSHR`

这是现在的主控制/主流水模块。

### 2.3 `ICacheReplayQueue`

职责：

- 保存 cache 侧需要重试的 request entry id
- 给 `ICachePipe` 提供 replay source

当前 replay queue 存的是 `entryId`，不是完整请求。
真正重发时，`ICachePipe` 再回 `fetchQueue` 里把原请求读出来。

注意：

- `TLB miss` 不走这张表
- 当前这张表只服务 cache 内部资源冲突类 replay，例如 `no free MSHR`

### 2.4 `ICacheFetchQueue`

职责：

- 保存所有 in-flight fetch request 的主状态
- 维护 `head/tail/count`
- 提供按序返回所需的队头语义

注意它现在的角色已经变了：

- 它不是“请求进入主流水前的入口队列”
- 它是“已经被接收的请求状态表”

### 2.5 `ICacheMSHRFile`

职责：

- 保存 miss 状态
- 跟踪 secondary miss waiter
- 保存已经回来的 refill beat 数据

### 2.6 `ICacheMissUnit`

职责：

- 从 MSHR 里挑尚未发出的 miss
- 发 `TileLink Get`
- 接收 refill beat
- 更新 `MSHR/data/tag/vb`
- 唤醒等待对应 beat 的 fetch request

## 3. 核心状态结构

## 3.1 Fetch Queue

文件：[ICacheFetchQueue.scala](/home/wzy/project/superscalar/src/main/scala/superscalar/frontend/icache/ICacheFetchQueue.scala:1)

每个 `ICacheFetchQueueEntry` 包含：

- `req`
- `valid`
- `state`
- `rowIdx`
- `translatedPaddr`
- `respData`
- `ae`
- `pf`

活跃状态语义可以这样理解：

- `free`
- `pipeActive`
- `waitMiss`
- `respReady`

其中：

- `pipeActive`：请求已经被 icache 接收，正在主流水里，或者在 replay 中等待再次进入主流水
- `waitMiss`：已经挂在某个 MSHR 上
- `respReady`：结果已就绪，等待从队头返回

虽然代码里保留了 `queued/metaActive/wayLookupReady` 这几个旧名字的别名以兼容旧 helper，但活跃设计已经不再使用旧的串行语义。

## 3.2 Replay Queue

文件：[ICacheReplayQueue.scala](/home/wzy/project/superscalar/src/main/scala/superscalar/frontend/icache/ICacheReplayQueue.scala:1)

内容很简单：

- 一个环形队列
- 表项只有 `fetchQueue entryId`

它承接两类 replay：

- `no free MSHR`

当前设计里，replay queue 里的请求最终都会重新走一遍 `s0/s1/s2`，因此它不保存额外的物理信息。

## 3.3 MSHR

文件：[ICacheMSHR.scala](/home/wzy/project/superscalar/src/main/scala/superscalar/frontend/icache/ICacheMSHR.scala:1)

每个 `ICacheMshrState` 包含：

- `valid`
- `issued`
- `pblock`
- `setIdx`
- `tag`
- `replWay`
- `beatCount`
- `rowMask`
- `waiterMask`
- `data(refillCycles)`

关键字段：

- `issued`：外部 `Get` 是否已发出
- `rowMask`：哪些 row 数据已回来
- `waiterMask`：哪些 `fetchQueue entry` 正在等这个 miss
- `data`：已返回的 beat 数据

所以当前设计支持：

- secondary miss merge
- refill 过程中直接从 `MSHR.data` 取已回来的 row

## 3.4 Cache Array

在顶层 [ICache.scala](/home/wzy/project/superscalar/src/main/scala/superscalar/frontend/icache/ICache.scala:30)：

- `tagArray: SyncReadMem(numSets, Vec(numWays, UInt(tagBits.W)))`
- `dataArray: SyncReadMem(numSets * refillCycles, Vec(numWays, UInt(wordBits.W)))`
- `vbArray: Reg(UInt(numSets * numWays))`

组织方式：

- `tagArray` 按 set 读出所有 way 的 tag
- `dataArray` 按 `(set, row)` 读出所有 way 的这一 row
- `vbArray` 保存 valid bit

## 4. VIPT 组织

核心规则没变：

- `setIdx` 来自虚地址页内偏移
- `rowIdx` 来自虚地址页内偏移
- `tag` 比较使用物理地址

也就是：

- `s0` 可以直接用 `vaddr` 发起 array read
- `s1` 拿到 `tlb.resp.paddr` 后，再做物理 tag 比较

对应 helper：

- `ICacheUtils.setIndex`
- `ICacheUtils.rowIndex`
- `ICacheUtils.tagOf`

所以当前是更正宗的 VIPT hit path，而不是之前那种把 TLB 和 cache lookup 串行起来的结构。

## 5. 主流水

主流水在 [ICachePipe.scala](/home/wzy/project/superscalar/src/main/scala/superscalar/frontend/icache/ICachePipe.scala:1)。

## 5.1 请求来源

`ICachePipe` 的输入有两类：

- 新请求：`io.req.fire`
- replay 请求：`replayQueue.headEntryId`

优先级：

- replay 优先
- replay queue 为空时才接新请求

为了避免把 `req` 再塞回一个前置大队列，`pipe` 内部有一个很小的 `s0` 暂存槽：

- 如果当拍能 launch，就直接 launch
- 如果当拍不能 launch，就先存在 `s0`

这保证：

- `io.req` 不是先排大队列
- 但又不会因为 `tlb.req.ready` 的瞬时 backpressure 直接把请求丢掉

另外，`pipe` 内部还有一个单独的 `tlbResend` 挂起寄存器：

- 专门保存 ITLB miss 后需要重发的那一个请求
- 优先级高于 replay queue 和新请求

## 5.2 `s0`

`s0` 做的事：

- 选择 replay 或 new request
- 发 `io.tlb.req`
- 同拍发 `tagArray/dataArray` read

这是当前版本里最重要的结构点。

也就是说理论上你关心的两件事现在是并行的：

- TLB lookup
- cache array access

## 5.3 `s1`

`s1` 在下一拍拿到：

- `tlb.resp`
- `tagArray/dataArray` 的读结果

然后做分类：

- `fetchQueue entry` 还是否有效
- `tlb miss`
- `tlb exception`
- `cache hit`
- `same-block MSHR` 是否存在
- `same-block MSHR` 的目标 row 是否已经回来
- 是否有空闲 MSHR

分类结果可能是：

- `resp`
- `mergeWait`
- `allocMiss`
- `tlbResend`
- `replay`
- `nop`

## 5.4 `s2`

`s2` 负责提交更新：

- `resp`
  - `fetchQueue.state := respReady`
  - 写入 `respData/ae/pf/translatedPaddr`
- `mergeWait`
  - `fetchQueue.state := waitMiss`
  - 把 entry 挂到已有 MSHR waiter
- `allocMiss`
  - 分配新 MSHR
  - `fetchQueue.state := waitMiss`
  - 清掉目标替换 way 的 `vb`
- `replay`
  - 把 `entryId` 压回 replay queue
- `tlbResend`
  - 把当前请求保存在 pipe 内部
  - 后续优先重发同一个 `tlb.req`

这样 `s0/s1/s2` 的职责已经很清楚了。

## 6. 响应与保序

虽然主命中路径已经直通 pipeline，但对 IFU 的返回仍然保持按序。

机制在 [ICacheFrontend.scala](/home/wzy/project/superscalar/src/main/scala/superscalar/frontend/icache/ICacheFrontend.scala:25)：

- 只有 `fetchQueue.head.state === respReady` 时，`io.resp.valid` 才会拉高
- 后面的请求即使更早在内部命中，也必须等队头先出队

所以当前设计是：

- 内部尽量 hit-under-miss
- 外部依然 in-order response

## 7. TLB miss、cache miss、replay

## 7.1 TLB miss

路径：

1. 请求进入 `s0`
2. 发 TLB 与 array read
3. `s1` 看到 `tlb.resp.miss`
4. `s2` 不分配 MSHR，也不写 replay queue
5. `s2` 把这个请求保存到 `ICachePipe` 内部的 `tlbResend` 寄存器
6. 之后优先重发同一个 `tlb.req`
7. `tlb.resp.miss` 消失后，再继续正常命中/缺失判断流程

所以现在 TLB miss 的处理方式是：

- 不走独立 replay table
- 更接近 XiangShan 那种 “pipe 内单请求重发”
- 当前实现下，`tlbResend` 存在时新请求不会继续进入主流水

## 7.2 Cache miss

路径：

1. `s1` 发现 cache miss
2. 如果没有同 block 的在途 miss 且有空闲 MSHR：
   - `s2` 分配新 MSHR
   - fetch entry 进入 `waitMiss`
3. `MissUnit` 看到 `issued = false` 的 MSHR 后发 `Get`
4. refill beat 返回后更新 `MSHR` 和 `dataArray`
5. 最后一个 beat 返回时写 `tagArray` 并置 `vb`

## 7.3 Secondary miss merge

如果 `s1` 发现同 block 的 MSHR 已存在：

- 若目标 row 已回来，直接从 `MSHR.data(rowIdx)` 返回
- 否则把当前请求挂到 `waiterMask`

所以当前已经支持基本的 merge。

## 7.4 No free MSHR

如果 miss 但没有空闲 MSHR：

- 不丢请求
- 直接 enqueue 到 replay queue
- 后面再重试

## 8. Refill 路径

`MissUnit` 在 [ICacheMissUnit.scala](/home/wzy/project/superscalar/src/main/scala/superscalar/frontend/icache/ICacheMissUnit.scala:29)：

- 选 `valid && !issued` 的 MSHR 发 `TileLink Get`
- 每个 refill beat 返回时：
  - 写 `MSHR.data`
  - 置 `rowMask`
  - 写 `dataArray`
  - 唤醒等这个 row 的 fetch entry
- 最后一个 beat：
  - 写 `tagArray`
  - 置 `vb`
  - 释放该 MSHR

这意味着当前并没有你原来那种显式的 “compare refill_addr then bypass array read” 逻辑。

现在的等价能力来自两处：

- `s1` 可以从 `MSHR.data` 直接取已回来的 row
- `MissUnit` 在 beat 返回时可以直接 wake waiter

## 9. 最短命中时延

在理想条件下：

- `s0` 当拍就 launch
- 下一拍 `s1`
- 再下一拍 `s2`
- 再下一拍 frontend 从队头看到 `respReady`

所以从 `io.req.fire` 到 `io.resp.valid`，best-case 大致是 3 个 cycle。

这和之前那条：

- `fetchQueue -> MetaPipe -> WayLookup -> MainPipe -> fetchQueue`

的串行主路径相比，已经短很多了。

## 10. Redirect 行为

收到 `redirect` 后：

- `fetchQueue` 清空
- `replayQueue` 清空
- `pipe` 的 `s0/s1/s2` 清空
- `MSHR file` 清 waiter

但已经发出去的 memory refill 不会取消：

- MSHR 还会继续收回填
- 只是旧 fetch request 已经被 flush，不会再对 frontend 可见

## 11. 当前限制

这版虽然已经比之前像样很多，但还不是完整的 XiangShan 风格 IFU icache。

现在的限制主要有：

- replay queue 只有 `entryId`，没有更细的 replay 分类
- TLB miss 和 no-free-MSHR 共用同一 replay 通道
- `cacheable/mmio` 目前还没真的分出不同路径
- `tag/data/vb` 还在顶层，没有再封装成独立 array module
- 仍然是按序 response，不支持对 IFU 的 out-of-order return

## 12. 已验证行为

参考测试：[ICacheTest.scala](/home/wzy/project/superscalar/src/test/scala/superscalar/frontend/icache/ICacheTest.scala:1)

已覆盖：

- miss 后 refill，再访问命中
- TLB miss 后 replay，再进入 refill
- 队头 miss 时，后面的 hit 可以在内部推进，但 frontend 仍保持按序
- redirect 后旧 refill 完成也不会把旧响应送出去

## 13. 后续建议

如果继续往 XiangShan 的思路靠，建议下一步按这个顺序做：

1. 把 `tag/data/vb` 封成独立 array module
2. 把 replay queue 按来源拆开，至少区分 `tlb replay` 和 `miss replay`
3. 显式处理 `cacheable/mmio/exception`
4. 再决定是否增加更激进的 refill bypass 或 banked 组织

这样可以继续演进，但不会再回到“所有请求先串过一堆表结构”的方向。
