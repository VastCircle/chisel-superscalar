# 性能计数器精化设计：对照 XiangShan

本文是计数语义审查和完整实施方案。第一批 Rename/IQ 归因、提交阶段延迟和 Load attempt 分布已接入 RTL，具体口径与尚未实现的项目见 [DETAILED-COUNTERS.md](DETAILED-COUNTERS.md)。参考本地 XiangShan checkout `16ae9ddcd`；保留当前 `--perf-counters` 的仿真窗口和功能验证要求。

当前统计已能看到前端空、后端反压、ROB 队头 FU 类型、缓存查询命中和 forwarding 阻塞。缺少的是停顿原因沿流水线的关联、同一条指令的阶段延迟，以及队列/就绪数的分布。仅增加更多互相重叠的 `*_stall_cycles` 不能解决这些缺口。

## XiangShan 的具体参考点

路径相对于本仓库根目录；XiangShan 位于相邻 `../xs-env/XiangShan`。

| 参考文件与位置 | 实际行为 | 本核应借鉴的部分 |
|---|---|---|
| `utility/src/main/scala/utility/PerfCounterUtils.scala:65` | `XSPerfAccumulate`，64-bit 累加，打印/等级门控 | 保留事件数与周期数的区别，按需要开启观测 |
| 同文件 `:90` | `XSPerfHistogram`，bin、sum、samples、underflow、overflow | 队列、就绪数、发射宽度和延迟分布 |
| 同文件 `:210` | `QueuePerf`，占用、full、empty、超过半满 | 不只看平均占用或 full 总量 |
| 同文件 `:223`、`:235` | `TransactionLatencyCounter`、`XSPerfRolling` | 合适事务的耗时、随执行阶段变化的性能 |
| `src/main/scala/xiangshan/Bundle.scala:236` | `PerfDebugInfo`：rename/dispatch/enqRs/select/issue/writeback 时间戳 | 按同一动态指令关联阶段 |
| `backend/rob/Rob.scala:1374` | 提交时计算各阶段时间差，按 FU 汇总延迟和指令数 | 将正确路径延迟与推测工作量分开 |
| `backend/dispatch/NewDispatch.scala:887` | 每个 rename lane 选择一个 stall reason，再 `PopCount` 累加 | 固定观测边界上的槽位归因 |
| `frontend/IFU.scala:156`、`frontend/IBuffer.scala:385` | 维护前端 bubble reason，IBuffer 对缺失槽和后端反压赋因 | 分清预测/取指气泡、供指碎片、后端阻塞 |
| `backend/issue/IssueQueue.scala:924` | 按 FU 统计 valid/ready 数量、发射数量的直方图 | 区分指令不够、依赖未就绪、发射容量不足 |
| 同文件 `:956` | register/bypass/forward 数据来源计数与分布 | 验证实际消费了哪条数据通路 |
| `backend/issue/Entries.scala:476` | WB/IQ wakeup 来源、源操作数编号、load/OG0 cancel | 观察唤醒效果与取消，避免把广播次数当效果 |
| `mem/pipeline/LoadUnit.scala:1872` | first issue、replay、逐级握手/停顿、forward 来源 | 区分一次 ISA load 与多次执行尝试 |
| `mem/lsqueue/LoadQueueReplay.scala:828` | TLB、bank、forward、MSHR、违例等 replay 原因 | 区分缓存 miss、流水冲突和依赖重试 |
| `frontend/NewFtq.scala:1383`、`:1506` | prediction→redirect、prediction→training 延迟直方图 | 测量预测结果被修正、被训练的时效 |

表中 `backend/...`、`frontend/...`、`mem/...` 均位于 `src/main/scala/xiangshan/` 下。

参考代码也需要审查：这份 checkout 的 `enq_valid_cnt` 实际使用 `.fire`；部分 `stall_int_dq*` 是相同的占位表达式；`backend_redirect_latency` 从预测时间起算，不能解释成 redirect 后的恢复耗时。`XSPerf` 调试统计与 `HardwarePerfMonitor.scala` 的可编程 HPM 事件路径也不是同一套接口。

## 计量单位和公共契约

每个指标必须声明 scope、采样条件、单位、分母、是否包含推测指令/重试、窗口边界行为。

| 单位 | 例子 | 合法分母 |
|---|---|---|
| CPU cycles | 该周期是否有 Load forwarding 阻塞 | 同一 CPU 计数窗口的 cycles |
| lane-slots | 3-wide 某一级的第几个槽没有推进 | 3 × 同一窗口 cycles |
| entry-cycles | IQ 内所有 BRU 等待操作数的数量之和 | 居留项周期总量或采样周期；不得直接当 CPU 停顿比例 |
| instructions | 提交 BRU 数、唯一 load 数 | 对应唯一指令数 |
| attempts | load 首次执行与各次 replay | 执行尝试数 |
| operand events | 未就绪源被某类生产者唤醒 | 对应有效源操作数/唤醒转换数 |
| latency samples | 某条提交 load 从首次 issue 到最终 WB | 匹配、有效的样本数 |

原始事件允许重叠。固定边界的 `primary_reason` 则必须互斥完备，并保留 `unknown`；其和必须等于该边界被归因的槽数。优先级只是一种明确的会计规则，不代表被选原因是反事实意义下唯一根因。

三发射的 dispatch 槽位图可以检查 `forwarded_slots + Σ blocked_or_empty_slots = 3 × cycles`。其中 forwarded 表示分配成功，不能标成 retired；推测后被清掉的指令也曾成功分配。提交 IPC 和提交宽度分布另外统计，不把不同流水级的计数硬拼成一张 100% 图。

## P0：先补能回答当前问题的观测

### 1. Rename/Dispatch 的精确资源归因

**本地关键约束：** `Rename.scala:409` 的 `out_uop.valid := t1_fires(index)` 已经经过 dispatch ready 门控。`Dispatch.FromRename.valid` 是成功分配脉冲；在这里统计 `valid && !ready` 会漏掉真实阻塞。

采样应在 Rename 内部 `t1_valids/t1_reqs` 和实际 `t1_fires`，并旁观 Dispatch 的各项容量比较，不改变现有握手。

建议每周期/每 lane 保留：

- `offered`、`accepted`、`source_empty`；输出 accepted-width 的 0/1/2/3 分布。
- `redirect_or_walk`、`no_preg`、`rob_credit`、`int_iq_credit`、`mem_iq_credit`、`ldq_credit`、`sq_credit`、`unique_serialization`、`older_lane_blocked`、`other`。
- 原始条件向量与单一主原因分开。连续分配的年轻 lane 若受更老 lane 阻塞，应记录阻塞来源，不能仅因自己的资源充足就标为未知。
- checkpoint 满目前跳过快照而不阻塞，不能计入 rename stall；保留 snapshot-skipped 单独观察。

这能直接解释现有的后端反压 24.07% 究竟来自哪项资源。

### 2. IQ 的就绪、选择、握手及依赖

按 ALU、BRU、Load、store-address、store-data、MGU 分开观察：

- resident-count、operand-ready-count、port-eligible-count、selected-count、accepted-count 的分布；一个指令匹配多个端口时，指令数按槽去重，端口需求另算。
- 每项每周期的原始状态，以及互斥优先归因：flush/cancel、操作数未就绪、FU/端口不允许、可发射但未选中、选中但下游不 ready、成功握手、其他。
- `rs1/rs2/rs3` 未就绪及同时未就绪分布；BRU 等待的生产者类型矩阵：ALU→BRU、Load→BRU、MGU→BRU、其他/未知。
- ready→select、select→accept 延迟。没有 ready 指令与 ready 指令抢不到端口必须分开。

本核的 store 有 AGEN/DGEN 双 FU bit，`issueReady` 是全就绪或任一部分就绪。应使用 `agenReady/dgenReady` 和实际 `issuedAgen/issuedDgen`，不要再用总 FU bit 推导各部分竞争。一个握手可能同时完成两部分，因此部分次数与唯一 store 数分别记账。

### 3. 同一条指令的时间戳

采用仿真侧观察记录，关键点如下：

```text
rename_accept → dispatch/IQ_enqueue → operands_ready → select
→ issue_buffer_accept → RF_response → EXU_accept → EXU_result
→ RF_write/ROB_completion → retire
```

当前设计部分边界可能同周期，必须如实记为 0，不强行造出一个阶段。`operands_ready` 指当次有效发射所需源全部就绪；被取消后需新一轮 ready/issue 记录。

阶段对应关系明确后，按 FU 输出样本数、延迟和、平均值、最大值和直方图。优先 BRU/Load/ALU：

| 延迟 | 要回答的问题 |
|---|---|
| IQ enqueue→operands ready | 主要在等依赖吗？ |
| operands ready→select | 选择或端口容量不够吗？ |
| select→EXU accept | IssueBuffer、RF 或 EXU 输入是否挡住？ |
| EXU accept→result | 执行器本身的延迟是多少？ |
| result→ROB completion | 写回打拍、完成通知花多少周期？ |
| completion→retire | 是在等待更老的指令吗？ |
| producer result→consumer EXU accept | 依赖链实际间隔有多大？ |

提交时汇总的延迟按指令类型统计，另外保留所有 attempt/被 flush 工作量，避免把错误路径执行和正确路径完成混在一起。队头周期再按同一 owner 的当前状态划分，才能把“BRU head 等待”细化成上述路径。

### 4. Load 命中、转发与重试

复用已有 SBuffer 的互斥阻塞原因，再补：

- 首次 issue、replay attempt、首次到最终完成的唯一 load 数；按 `LoadReplayCauses` 统计 MSHR refill/backpressure、store data、TLB、array、store-load conflict、uncache。
- cache hit/no-forward、SQ full-forward、SBuffer full-forward、partial-forward、MSHR/refill、uncache 的完成路径。字节可能混合来源时保留来源 mask；定义单一主路径的优先级。
- 每次 attempt 的 S0→S1、forward probe→ready→response、S1→S2→WB 延迟；唯一 load 的首次 issue→最终 WB 延迟。
- hit load latency 和 replay count 分布，特别区分首次命中成功与先 miss/replay 后命中。
- 同一条 Load/BRU 的 ROB-head 状态关联，分别看 forwarding 当周期阻塞与 forwarding 延迟经依赖链传递的影响。

这样才能解释“D-cache 命中 99.97%，Load 队头等待仍有 16.35%”。

## P1：前端恢复、训练和 fast issue 的效果

### 前端气泡的来源和传播

FTQ/IFU/IBuffer 维持独立的 bubble/recovery 观测状态；对真实包的所有权沿真实握手匹配，对无包气泡按本地级间推进和后端反压更新原因。不能把当前周期的 I-cache miss 直接当成当前 Decode 空槽的根因。

本核原因集应匹配实际结构：BPU lookup/update 端口、FTQ 无可发送项、FTQ 满、S2 override、IFU conditional/JAL/false-hit 修复、I-cache/TLB、尾半字等待、IBuffer refill、取指碎片、后端反压、unknown。没有 TAGE/SC/ITTAGE/RAS 的通路不照搬对应类别。

恢复延迟分别测量：prediction→IFU correction、prediction→backend redirect、EXU resolve→redirect accepted、redirect accepted→正确路径首个 IFU request、→IBuffer packet、→dispatch、→retire。最后一项必须匹配新路径 owner，不能把幸存的旧指令提交当恢复完成。

新 redirect 覆盖旧 redirect 时记录 `superseded`，不要混接起止事件。各恢复阶段同时输出完整样本和窗口边界不完整样本数。

### 分支预测器训练和存储更新

保留已有提交快照及 raw/S2/IFU/backend 层次，增加逐级训练排队/等待和写入延迟、被覆盖/失效/拒绝原因。

针对刚发现的 L1BTB 问题，在可选精细探针中观察每次训练的 per-bank 有效位变化，将目标 CFI 更新、同 tag 其他 CFI 变化、tag replacement、显式 invalidation 分开。若需要确认 SRAM 中的旧 bank 状态，使用仿真 shadow 由真实写使能/掩码维护，不能为了计数另加读端口或改变仲裁。合法替换和非目标 CFI 被错误清除不能混算。

### 唤醒与旁路

- 按消费者 FU、源编号、生产者类型区分 WB wakeup 与 fast wakeup。
- 唤醒命中应统计真正的 not-ready→ready 转换；广播命中已经 ready 的操作数另算。WB/fast 同时命中要有明确优先级和重叠计数。
- fast-woken 消费者的 selected/accepted/cancelled，ready 后等待周期分布，以及是否在普通 WB 前已经推进。该计数展示 fast 路径使用情况，不能直接当“省下的周期”。
- 在实际操作数消费握手采样 RF、各级旁路及 hold 数据来源，避免停顿多拍重复计数。来源编码与实际选择结果都要检查，不能只数 hint。
- 身份不匹配、取消/redirect 拒绝、预期旁路未命中单独保留。当前不存在的 load fast producer 标为未实现，不能让分类暗示已支持。

## 身份、窗口与统计可信度

- 不能只用 PC：循环每次是不同动态实例。IQ 物理槽、ROB value、FTQ value 也都可复用。
- 使用完整指针和仿真侧分配序号/owner；记录 enqueue、redirect、replay、reuse，晚到事件只能更新匹配实例。PREG→producer shadow 必须处理同周期 lane 内依赖、重命名复用和 redirect 恢复；无法确认时计 `unknown`，不猜生产者。
- replay attempt 记录与唯一 ISA 指令记录分别维护，store-address/data 各有阶段状态；不能强行套一个全局 start/stop counter。XiangShan 的 `TransactionLatencyCounter` 也不自动处理多个并发事务身份。
- 周期/事件仍按当前 `(start, stop]` 窗口计数。提交延迟使用 retire-in-window cohort，同时报告出生在窗口外、时间戳不完整的样本；可选 fully-in-window cohort 用于严格 A/B。
- observer 在窗口外也跟踪身份，window clear 只清统计，不随意抹掉活跃指令时间戳。跨窗口保留 observer 和清零统计是两件事。
- 直方图采用明确区间 `[0,1)、[1,2)、[2,4)、…、overflow` 或精确整数 bins；宽度/占用需覆盖 0 至容量的两端。每周期多个提交样本用每桶 `PopCount`，不能 OR 合并。
- 同时输出 sample count、sum、max、overflow，零样本均值为 unavailable；长延迟不得被夹紧后伪装成短延迟。
- 当前 `PerformanceAnalysis.observe` 只接受最多 8-bit 的增量，不能直接承接多个提交 lane 的宽延迟和。需独立 wide accumulate/histogram 接口及显式溢出语义，保留现有小事件接口兼容性。

## 实施与验证顺序

1. 明确上述指标 schema，补 wide accumulator、histogram、样本有效性/溢出检查；保留窗口清零与最终周期一致性。
2. 先接 Rename 原始请求/资源原因、IQ valid/ready/issue 分布、BRU/Load 状态与延迟，再用相同 CoreMark-1/10 ELF、同一内存模型和模拟器复测。
3. 接前端原因传播、分支恢复、fast wakeup/bypass provenance；根据分布决定是否需要抽样逐指令 trace。
4. 校验主原因之和、直方图样本之和、延迟分段与总延迟、三路同时提交、redirect/replay/复用、同周期唤醒及最终 dump；运行 NEMU DiffTest 验证被观察设计。
5. 精细统计先在仿真使用。现有 FPGA 冻结输入继续独立构建；统计语义稳定后再选少量计数器接 FPGA/CSR，避免为观察反复生成 bitstream。

最终报告保留三组互不混用的结果：固定边界的槽位归因、已提交指令的阶段延迟、全流水原始工作量。由这三者交叉验证瓶颈，不把单个 FU 队头等待比例直接解释成执行器数量不足。
