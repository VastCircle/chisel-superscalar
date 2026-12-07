# BTB 更新协议

L1BTB 保持每个 bank 独立 tag 的组织方式。更新使用当前表项做读、合并、写回，
不使用预测时保存的 way 直接定位写入，也不要求 FTQ 保存完整的旧 FTB entry。
条件方向仍由 GShare 提供。

## 事务和字段归属

FTQ 每次提供一条已提交 CFI 的训练记录，并读取该代 FTQ 的预测 metadata 和长度信息。
这份完整训练包进入 4 项 FIFO 后可以独立于原 FTQ entry 存活。同步读取发起前预留容量，
尚未捕获元数据时禁止释放该 FTQ owner。

FTQ→BPU 使用 ready/valid。BPU 仅在所有预测器能接收时广播一次更新脉冲；等待期间不会
重复更新 uBTB 或 GShare。提交历史的更新继续来自真实 ROB commit，与这条延迟训练流分开。

L1BTB 内部使用 8 项更新 FIFO，将提交训练和 false-hit invalidation 有序处理：

1. 读取目标 set 的当前内容。
2. 按 `(set, bank, tag)` 匹配所有 way。命中则合并当前项，未命中则在该 bank 优先选择
   空项，再选择替换项。发现重复匹配时清除多余匹配项。
3. 只写本次 CFI bank 的 metadata，以及本次确实获得的目标。其他 bank 保持不变。

合并后分别比较 metadata 和目标：metadata 逐 way 比较当前 bank，目标只比较所选 way。
只有变化的存储器才写入；两者均未变化时直接结束事务，不占用写端口。目标变化、类型或长度
变化、重复项清理和显式失效仍会触发对应写入。不同 tag 的新分配会建立有效目标。

整包 `rvc_known_mask` 不扩大单 CFI 的写掩码。未在本次训练中出现的槽，不因此变为非 CFI。
not-taken 的实际下一 PC 不是 taken target：已有同 tag 目标保持，冷 not-taken 不发布未知
目标。超出有符号 offset 表示范围的新目标不能截断发表，已有错误目标也会失效。

## 端口和停顿

更新事务串行执行 read→merge→write，因此不会在合并基础读取后被另一条修改插入。
内容未变化的事务在 merge 后直接结束；更新读取仍需正常占用读端口。
更新读与预测读共享读端口；SRAM 模式下更新写也占用预测端口。Reg 模式允许不同 set 的
写与预测读并行，同 set 冲突时停顿，避免依赖未定义的同步存储器同址读写行为。

`lookup_ready` 表示当前预测能否实际得到端口，独立于更新 FIFO 的 `ready`。
BPU 仅在获得端口时推进预测请求。已经返回、尚未消费的预测结果由原 hold 路径保存，
更新查表不会把其原始 SRAM 输出误当作另一个预测响应。

更新不等待 FTQ 或整个预测流水排空；即使 FTQ 满或预测响应受阻，更新仍可完成。
预测 redirect 会清除预测状态，已接收的提交更新继续执行。

IFU→FTQ writeback 也采用 ready/valid。更新包缓冲没有可预留空间时，IFU 保留 F3 包，
直到其 writeback 与 IBuffer 指令同时接收，避免一次性的 false-hit correction 丢失。

## 验证入口

```sh
mill -i compileAll
mill -i superscalar.bpuTest.test
mill -i superscalar.ftqTest.test
mill -i superscalar.frontendTest.test
```

`L1BTBRmwTest` 覆盖完整长度掩码下的多 CFI 保留、陈旧 way、连续更新、队列反压、
失效与训练顺序、not-taken/不可表示目标，以及预测响应在更新期间保持。
FTQ/IFU 测试覆盖完整训练包在反压和队列复用期间的 metadata 归属，以及修复事件的停顿。

开启 `--perf-counters` 后，`l1btb_update` 输出接收/完成数、FIFO 占用和满周期、
更新读写周期、当前 tag 命中/分配/重复项及未知目标跳过次数。
`metadata_write_cycles`、`target_write_cycles` 分别统计实际写入的存储器，
`unchanged_skips` 统计内容相同而省略整次写回的更新。
`bpu_control.prediction_port_stall_cycles` 统计新预测本可发起、但预测器端口未就绪的周期，
包括更新读取占用。性能评估同时检查预测错误减少与新增端口竞争。

## 本轮验证记录

three-wide-fetch8、SRAM、SoC SimDifftestAXIMem、Verilator、NEMU DiffTest 开启。
`compileAll`、48 项 BPU 测试和 34 项性能解析器测试通过；qsort 等 8 个 benchmark、
86 项适用 ISA 及 CoreMark-1 的 CRC/正常退出/完整计数检查通过。

使用相同 CoreMark-1 镜像和 reference，计时周期为：原更新实现 488,197，
RMW 全写回 496,897，跳过未变化写回 482,492。后两版更新写周期为 62,410 和 589，
更新读均为 70,696。短运行用于周期对照，不作为满足运行时长要求的正式 CoreMark 分数。

实际运行命令（仓库根目录）：

```sh
REPO_ROOT=$(git rev-parse --show-toplevel)
NEMU_HOME=${NEMU_HOME:-"$REPO_ROOT/../xs-env/NEMU"}
"$REPO_ROOT/build/btb-rmw-skipwrite-three-wide-fetch8-20261207/design/build/verilator-compile/emu" \
  -i "$REPO_ROOT/build/performance-baseline-vcs-20261201/coremark-1/coremark.bare.riscv" \
  --diff "$NEMU_HOME/build-shared/riscv64-nemu-interpreter-so" \
  --max-cycles 10000000 -- +uart_tx=0
```

全量 Scala 套件仍被已有 41 个旧测试编译错误阻塞。ISA 排除旧版同样不能通过的
`rv64ui-p-ma_data`，它要求直接完成非对齐访存，而当前 LSU 抛非对齐异常。
跳过写回版本轮未重跑 PMP 长 benchmark、CoreMark-10、VCS 或 FPGA。
日志、镜像/reference SHA 和源码校验位于
`build/btb-rmw-skipwrite-three-wide-fetch8-20261207/`；这些本地产物不随源码提交。
