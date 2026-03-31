# DCache cocotb

这个目录提供 `NonBlockingDCache` 的 cocotb 验证流，当前覆盖这些主路径：

- `load miss -> TileLink refill -> re-issue load hit`
- `store hit -> subsequent load observes updated data`
- `store miss -> refill_success -> later load hit`
- `secondary load miss merge -> single AcquireBlock`
- `dirty eviction -> ReleaseData/ReleaseAck`
- `MSHR full` 下的 `load/store replay` 检查以 expected-fail 形式保留，用来暴露当前 RTL 缺口

## 生成 RTL

```bash
mill superscalar.runMain superscalar.lsu.dcache.GenerateDCacheCocotbVerilog
```

输出文件：

```text
generated/dcache/NonBlockingDCache.sv
```

## 运行测试

如果本机 Verilator 版本和这个仓库当前环境一致（`5.008`），建议使用 `Python 3.10` 创建虚拟环境，再安装依赖：

```bash
virtualenv -p python3.10 /tmp/dcache-cocotb-py310
/tmp/dcache-cocotb-py310/bin/pip install -r test/dcache_cocotb/requirements.txt
```

然后执行：

```bash
PATH=/tmp/dcache-cocotb-py310/bin:$PATH make -C test/dcache_cocotb SIM=verilator
```

如果要一并生成覆盖率产物：

```bash
PATH=/tmp/dcache-cocotb-py310/bin:$PATH make -C test/dcache_cocotb coverage SIM=verilator
```

## 当前范围

- 直接验证真实 `NonBlockingDCache` 顶层，不额外包 test wrapper
- cocotb 侧实现了一个最小 TileLink memory responder
- 会输出两类覆盖率结果：
- `coverage/functional_coverage.json` 和 `coverage/functional_coverage.md`
- `coverage/verilator_coverage.dat` 和 `coverage/rtl_coverage.info`
- 当前仍然没有覆盖 probe 流程和 store secondary merge
- 当前已知 RTL 缺口：
- `load` 在 `MSHR full` 时会返回 `miss`，但没有拉起 `replay`
- `store` 在 `MSHR full` 时仍然会继续尝试分配 MissQueue，而不是返回 replay

其中 `store secondary merge` 目前在 RTL 里也还不完整：`MissEntry` 记录了 `merged_store`，但没有保存 secondary store 的 `data/mask/id`，所以这条路径暂时不适合当作通过项回归。

如果要继续扩展，下一步建议加：

1. probe 请求与 `ProbeAck/ProbeAckData`
2. store secondary merge 逻辑补全后再加对应回归
3. 多组并发 miss 下的更细粒度时序检查
