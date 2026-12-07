# 命名迁移清单

已完成整个自有 `superscalar` 命名空间的源码迁移，并同步自有集成层、测试和生成名称消费者。
下表保留旧名到新名的映射，供代码审阅和旧波形对照使用。
规则见 [NAMING.md](NAMING.md)。符号迁移需同时修改所有消费者；共享字段的生产者和消费者已一起迁移；表中位置描述该符号原先的声明位置。

## 确定的拼写迁移

| 声明/模块 | 当前名称 | 目标名称 | 需要一起检查 |
| --- | --- | --- | --- |
| `common/micro-op.scala` 及前端 Bundle | `ftqPtr`、`isRVC` | `ftq_ptr`、`is_rvc` | decode、rename、ROB、EXU、LSU、测试、trace/波形工具 |
| `common/micro-op.scala` | `exceptionVec`、`trapValue`、`isAtomic` | `exception_vec`、`trap_value`、`is_atomic` | 所有 MicroOp 消费者；不改外部 CSR/异常 API |
| `frontend/BPU/BasePredictor.scala` 及预测器 | `rvcKnown`、`rvcMask`、`rvcKnownMask` | `rvc_known`、`rvc_mask`、`rvc_known_mask` | IFU、FTQ、checker、metadata 打包与测试 |
| `frontend/BPU/BasePredictor.scala` | `fetchMask`、`stageFire`、`stageReady` | `fetch_mask`、`stage_fire`、`stage_ready` | BPU、Composer、wrapper、独立预测器测试 |
| `frontend/BPU/BasePredictor.scala` | `invalidateUBTB`、`invalidateL1BTB` | `invalidate_ubtb`、`invalidate_l1btb` | FTQ 更新、Composer、wrapper、测试 |
| `frontend/BPU/BPU.scala` | `s1_ftqPtr`、`s2_ftqPtr` 等硬件局部量 | `s1_ftq_ptr`、`s2_ftq_ptr` | 性能 trace 的生成信号匹配 |
| `frontend/FTQ.scala`、`frontend/IFU.scala` | `startPC`、`fallThroughPC`、`predTarget` | `start_pc`、`fall_through_pc`、`pred_target` | icache 请求、预译码、checker、测试 |
| `backend/issue/{issue,StaticIssueQueue}.scala` | `Entries`、`EntriesValid` | `entries`、`num_valid_entries` | 内部逻辑、断言与读取内部状态的测试 |
| `backend/rob/Rob.scala` | `State` | `state` | FSM 所有引用及波形/探针 |
| `common/consts.scala` 的变换方法 | `GetUop`、`ExpandRVC` | `getUop`、`expandRvc` | 方法调用 |
| `frontend/FTQ.scala` 的硬件 accessor | `SelectStage`、`selectStagePred` | `selected_stage`、`selected_stage_pred` | 当前预测结果的属性式访问 |
| `lsu/SBuffer.scala` 的 Scala 几何参数 | `CacheLineBytes`、`OffsetWidth` | `cacheLineBytes`、`offsetWidth` | 内部位宽表达式；不改硬件位宽 |

`fetchMask` 也可能是生成辅助方法名；上表只要求硬件字段改为 `fetch_mask`，
不能把同名 Scala helper 一起改成下划线。继承或外部 API 里的同名字段不属于
上述自有符号迁移。

## 类型名称

| 当前名称 | 目标名称 | 声明位置 |
| --- | --- | --- |
| `uBTB`、`uBTBParams`、`uBTBWrapper` | `MicroBTB`、`MicroBTBParams`、`MicroBTBWrapper` | `frontend/BPU/` |
| `ftq_pc_entry`、`ftq_pred_entry`、`ftq_meta_entry` | `FtqPcEntry`、`FtqPredEntry`、`FtqMetaEntry` | `frontend/FTQ.scala` |
| `ftqRespBundle`、`toIBufferBundle` | `FtqRespBundle`、`IfuToIBufferBundle` | `frontend/IFU.scala` |
| `ftqToIcacheIO` | `FtqToIcacheIO` | `frontend/FTQ.scala` |
| `toExeUnitsIO` | `ToExeUnitsIO` | `backend/datapath/DataPath.scala` |
| `lqPtr`、`stqPtr` | `LdqPtr`、`StqPtr` | `lsu/LoadQueue.scala`、`lsu/StoreQueue.scala` |

类型改名会影响 imports、构造器、伴生对象、`classOf`、测试以及可能生成的
模块名。文件重命名可与对应类型同一批处理，但不调整 package 或模块层级。

## 需按接口语义迁移的项目

以下名称需在对应模块批次中验证实际方向和载荷，不能做全局字符串替换。

| 当前接口 | 目标名称 | 保留的现有含义 |
| --- | --- | --- |
| `IssueQueueIO.FromDispatch` | `dis_uops` | dispatch 提供的微操作，保留现有 Valid 协议 |
| `IssueQueueIO.toDataPath` | `iss_uops` | 发射到 DataPath 的 Decoupled 微操作 |
| `IssueQueueIO.toDispatch` | `free_entries` | 可用表项数量，保持原位宽/计数方式 |
| `IssueQueueIO.FromDataPath` | `fu_types` | 每个端口的 FU 能力掩码 |
| `IssueQueueIO.FromDataPathFlush` | `issue_kill` | DataPath 中尚未消费的微操作被取消的反馈 |
| `IssueQueueIO.FromWriteBack` | `wb_results` | 完整 EXU 写回结果，保留载荷 |
| `IssueQueueIO.FromFastWakeup` | `fast_wakeup` | 预测唤醒元数据，保留载荷 |
| `BPU.io.fromFtq`、`toFtq` | `from_ftq`、`to_ftq` | 聚合接口的来源/去向，不拆通道 |
| `StoreLoadQuery.sqIdx` | `stq_ptr` | 该字段类型为 `stqPtr`，包含完整指针信息 |

`LSUBundles.scala` 中另外几个请求的 `sqIdx` 是仅含索引的 `UInt`，应命名为
`stq_idx`；不能与上表的完整指针字段一起全局替换成 `stq_ptr`。

不要合并 `predicted_pc`、`pred_target`、`target`、`next_pc`：先核对每处表示
跳转目标、预测后继还是实际后继。BTB 的方向/目标契约问题另行修复。

## 验证和工具引用

| 消费者 | 本次审阅发现的依赖 |
| --- | --- |
| `src/test/scala/superscalar/` | Bundle 字段、类型、内部状态访问 |
| `tools/perf/instrument_bpu_trace.py` | 模块 `BPU`、`GShare`、`Rob`、`BruUnit`，以及 `io_fromFtq_ftqPtr_value`、`s1_ftqPtr`、`s2_ftqPtr`、MicroOp 生成端口 |
| `sim/conf.gtkw` | `ftqPtr`、`fromBackend`、`toIfu` 等生成层次/信号名称 |
| `tools/u280/`、`sim/`、`test/rename_tb/` | 实施对应批次时搜索 SV/C++/Tcl/Python 中生成名称的引用 |
| SRAM collateral 和宏映射 | 实施数组或实例改名时核对按名称匹配的规则 |

每批完成后记录实际迁移范围和验证命令。RTL 修改应完成 Mill 编译与对应
focused test，前端/公共字段修改还需匹配配置的 Difftest workload 验证。
当前全量 `mill superscalar.test` 已知被旧测试 API 编译错误阻塞，不能把
focused test 通过报告成全量测试通过。

历史实验、波形和 bitstream 使用它们自己的冻结源代码快照；保留原有结果。
本次不向第三方子模块或历史 `build/` 目录传播新名字。

## 文件迁移与保留接口

17 个源码文件已按主要类型改名，包括 `MicroOp.scala`、`Constants.scala`、
`Types.scala`、`package.scala`、`Dispatch.scala`、`IssueQueue.scala`、
`FreeList.scala`、`RenameMapTable.scala`、`BusyTable.scala`、`CsrUnit.scala`、
`BoothMul3Stage.scala`、`SRT16Divider.scala`、`BranchDecode.scala`、
`MicroBTB.scala`、`MicroBTBWrapper.scala`、`L1BTB.scala`、`Utils.scala`。
package 路径保持原样。

`LoadQueueIO.uncacheReq` 使用复数 `uncache_reqs`，避免与嵌套的 `uncache.req`
在 FIRRTL 扁平化后产生名称冲突。SBuffer 固定 64 字节存储几何使用
`storageLineBytes`，与构造参数 `cacheLineBytes` 区分；共享核心几何参数
使用 `coreAddrBits`、`coreDataBits`，避免覆盖 bus 本地的同名参数。

明确保留以下契约名称：

- `difftest/DifftestCompat.scala` 的兼容 Bundle 字段，如 `isRVC`、`robIdx`、
  `cycleCnt`。它们按名称动态连接到第三方 Difftest，不属于内部信号命名规则。
- Rocket Chip/Diplomacy/Chisel 继承接口及必须实现的名字，如 `intOutwardNode`。
- 外部协议、DPI、物理 SRAM 宏名称、CLI/JSON/CSV/perf 日志字段与 BoringUtils key。
- 自有 `superscalar` 命名空间之外的顶层端口名字；同步其自有 Bundle 字段消费者，
  不额外扩大本轮模块重命名范围。

逻辑 SRAM 名称（如 `tag_array_ext`、`data_banks_0_ext`、`data_evict_ext`）
已经同步到宏映射脚本、Makefile 和自有模型；物理宏名称保留原值。

## 2026-12-07 验证记录

`mill -i compileAll` 通过。对改名前快照的检查确认：118881 处源码引用的
符号绑定一致；363 个生成模块、28934 个端口的方向和位宽能一一对应。

使用 `three-wide-fetch8`、SRAM、NEMU Difftest 验证了 median、qsort、rsort、
towers、vvadd、memcpy、multiply、dhrystone，均正常退出。最终命名版本的
CoreMark 单迭代通过 NEMU、CRC 和 GOOD TRAP 检查；计时段为 488197 cycles /
367548 instructions，1140 条 PERF 记录与改名前逐条相同。该单迭代用于回归，
不构成满足至少 10 秒要求的官方 CoreMark 成绩。

BPU 40 项、前端 52 项、IQ 20 项、受影响 LSU 22 项测试通过。Python 性能工具
32 项、SRAM 工具 3 项测试通过。IQ 复用旧 VCS 目录时发生的 4 个链接缓存错误，
在全新工作目录重跑后全部通过。

以下问题已在改名前快照上复现，未混入本轮改名修复：全量旧测试有 41 个编译
错误，3 个 SQ 生命周期用例与 1 个 ICache 延迟 PMP 用例失败；既有 TSMC wrapper
尚不支持当前 BTB metadata 的 264-bit / 33-bit mask granularity。

本地详细日志和源码哈希保存在 `build/naming-migration-20261207/`；该目录是
忽略的实验产物，不随 Git 分发。仓库中的 `AGENTS.md`、`CLAUDE.md`、Cursor 和
Copilot 入口均引用 `docs/NAMING.md`，后续命名规则以该共享文件为准。
