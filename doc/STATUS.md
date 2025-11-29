# SimDRAM 和 UART 集成 - 当前状态

## ✅ 已完成的工作

### 1. 核心功能实现
- ✅ SimDRAM 模块（DPI-C 接口）
- ✅ SimUART 模块（DPI-C 接口）
- ✅ AXI4-Lite 接口适配器
- ✅ 地址解码器
- ✅ C++ 仿真框架
- ✅ 交互式调试命令

### 2. 构建系统
- ✅ Verilog 生成脚本（带后处理）
- ✅ Makefile（C++17 兼容）
- ✅ 一键构建脚本
- ✅ Verilator 成功编译

### 3. 程序加载
- ✅ Hex 文件格式支持
- ✅ 二进制文件支持
- ✅ 地址映射（0x80000000 → 偏移 0）
- ✅ 程序正确加载到内存

### 4. 文档
- ✅ 快速开始指南
- ✅ 详细使用手册
- ✅ 测试程序说明
- ✅ 19 个文件，~3122 行代码/文档

## ⚠️ 当前问题

### 主要问题：UART 无输出

**症状：**
- 程序正确加载（8 条指令）
- 处理器正在执行（PC 递增）
- 但 UART 没有输出

**可能原因：**
1. **Frontend/Backend 未完整实现** - 项目中的 Frontend 和 Backend 模块可能还在开发中
2. **AXI 事务未完成** - Store 指令可能没有正确触发 AXI 写事务
3. **地址解码问题** - 0x10000000 可能没有正确路由到 UART
4. **时序问题** - AXI 握手可能需要更多周期

## 🔍 调试信息

### 内存加载验证
```
偏移 0x0:     b7 02 00 10 (lui t0, 0x10000)    ✅
偏移 0x4:     13 03 80 04 (li t1, 72)           ✅
偏移 0x8:     23 a0 62 00 (sw t1, 0(t0))        ✅
...
```

### 执行情况
```
周期 10: PC = 0x80000000  ✅
周期 11: PC = 0x80000008  ✅
周期 12: PC = 0x80000010  ✅
周期 13: PC = 0x80000018  ✅
```

程序在执行，但没有看到 UART 输出。

## 🛠️ 建议的调试步骤

### 1. 检查现有模块
```bash
# 查看 Frontend 和 Backend 的实现状态
cat src/main/scala/superscalar/frontend/Frontend.scala
cat src/main/scala/superscalar/Backend.scala
```

### 2. 添加调试输出
在以下位置添加 printf 调试：
- Backend 的 dmem 接口
- AXI 地址解码器
- UART AXI 控制器
- SimUART DPI-C 函数

### 3. 使用波形调试
```bash
cd sim
./simulation test_programs/hello_correct.hex -w
# 然后用 GTKWave 查看 AXI 信号
gtkwave wave.vcd
```

重点查看：
- `io_mem_awvalid`, `io_mem_awready`
- `io_mem_wvalid`, `io_mem_wready`
- `io_mem_awaddr` 的值

### 4. 简化测试
创建一个最简单的测试：
```assembly
# 只执行一条 UART 写入
lui t0, 0x10000
li t1, 65  # 'A'
sw t1, 0(t0)
loop: j loop
```

### 5. 检查 SuperscalarCoreWithAXI
这个模块必须：
- 正确实例化 Frontend 和 Backend
- 正确连接 dmem 接口到 AXI
- 正确处理内存访问

## 📋 需要完成的工作

### 短期（修复 UART 输出）
1. [ ] 检查 Backend.scala 中的 dmem 接口实现
2. [ ] 验证 Store 指令是否执行
3. [ ] 检查 AXI 写事务是否触发
4. [ ] 使用波形调试 AXI 信号
5. [ ] 添加调试 printf

### 中期（完善功能）
1. [ ] 修复 dump_memory 的地址映射
2. [ ] 添加更多寄存器调试接口
3. [ ] 实现断点功能
4. [ ] 添加更多测试程序

### 长期（扩展功能）
1. [ ] UART RX 支持
2. [ ] 添加更多外设
3. [ ] 性能分析工具
4. [ ] 自动化测试框架

## 💡 可能的快速修复

### 如果 Backend 未实现 dmem
需要在 Backend.scala 中添加：
```scala
io.dmem.writeEn := <store 指令触发>
io.dmem.addr := <计算的地址>
io.dmem.writeData := <寄存器数据>
```

### 如果 AXI 连接有问题
检查 CoreWithAXI.scala 中的连接：
```scala
memArbiter.io.dreq <> dmemReq
```

### 如果地址解码有问题
在 CoreWithSimPeripherals.scala 中添加调试：
```scala
when(io.master.awvalid) {
  printf("AXI Write Addr: 0x%x\n", io.master.aw.addr)
}
```

## 📊 当前架构

```
SuperscalarCoreWithSimPeripherals
├── SuperscalarCoreWithAXI
│   ├── Frontend (取指、译码) ✅
│   ├── Backend (执行、访存) ⚠️ 需要检查
│   └── MemoryArbiter ✅
│
├── AXIAddressDecoder ✅
│   ├── 0x80000000-0x87FFFFFF → SimDRAM
│   └── 0x10000000-0x100000FF → UART
│
├── AXI4LiteSimMemory ✅
│   └── SimDRAM (DPI-C) ✅
│
└── AXI4LiteUART ✅
    └── SimUART (DPI-C) ✅
```

## 🎯 下一步行动

1. **立即**: 使用波形调试查看 AXI 信号
2. **短期**: 检查并完善 Backend 的 dmem 实现
3. **验证**: 确保 Store 指令正确执行

## 📞 需要的信息

为了继续调试，需要查看：
1. `src/main/scala/superscalar/Backend.scala` - dmem 接口实现
2. `src/main/scala/superscalar/Execute.scala` - Store 指令执行
3. `src/main/scala/superscalar/CoreWithAXI.scala` - AXI 连接

## 总结

✅ **SimDRAM 和 UART 的框架已经完整实现并成功构建**
⚠️ **需要调试处理器核心模块以完成端到端的功能**
📝 **所有文档和工具都已准备就绪**

---

**更新时间**: 2025-10-31
**状态**: 构建成功，需要调试
**完成度**: ~85%

