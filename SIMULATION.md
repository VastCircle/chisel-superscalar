# 仿真快速开始指南

本文档介绍如何使用 Verilator 仿真框架进行超标量处理器的仿真和调试。

## 目录

1. [环境准备](#环境准备)
2. [快速开始](#快速开始)
3. [命令详解](#命令详解)
4. [调试技巧](#调试技巧)
5. [扩展开发](#扩展开发)

## 环境准备

### 安装依赖

```bash
# Ubuntu/Debian
sudo apt-get install verilator gtkwave

# 或者从源码安装最新版 Verilator
# git clone https://github.com/verilator/verilator
# cd verilator
# autoconf && ./configure && make && sudo make install
```

### 检查版本

```bash
verilator --version  # 推荐 >= 4.0
```

## 快速开始

### 方式一：使用顶层 Makefile（推荐）

```bash
# 1. 生成 Verilog 并编译仿真器
make sim

# 2. 运行仿真器
make sim-run
```

### 方式二：手动步骤

```bash
# 1. 生成 Verilog
make verilog

# 2. 编译仿真器
cd sim
make sim

# 3. 运行仿真器
make run
# 或直接运行：./build/simulation
```

## 命令详解

启动仿真器后，你会看到类似 NEMU 的命令提示符：

```
========================================
  超标量处理器仿真器 (类 NEMU 界面)
========================================
输入 'help' 查看命令列表

(nemu) 
```

### 基本控制命令

#### `c [N]` - Continue（继续运行）

运行 N 个时钟周期。如果省略 N，则持续运行直到手动停止。

```
(nemu) c 100       # 运行 100 个周期
已执行 100 个周期

(nemu) c           # 持续运行
运行中... (按 Ctrl+C 停止)
```

#### `s [N]` - Step（单步执行）

单步执行 N 个时钟周期，默认为 1。

```
(nemu) s           # 执行 1 个周期
周期 1

(nemu) s 5         # 执行 5 个周期
单步执行 5 个周期
周期 2
周期 3
周期 4
周期 5
周期 6
```

#### `q` - Quit（退出）

退出仿真器。

```
(nemu) q
退出仿真
```

### 信息查看命令

#### `info r` - 显示寄存器

显示处理器的寄存器状态。

```
(nemu) info r
=== 寄存器状态 ===
PC  = 0x80000000
注：需要在设计中添加调试接口以读取寄存器
```

**注意**：当前需要在 Chisel 设计中添加调试接口才能读取实际的寄存器值。

#### `info w` - 显示监视点

显示所有监视点（watchpoint）的列表。

```
(nemu) info w
监视点功能待实现
```

#### `x ADDR [N]` - Examine Memory（查看内存）

查看指定地址的内存内容，N 为要显示的字数（默认 4）。

```
(nemu) x 0x80000000
查看内存 0x80000000:
0x80000000: 00000000 00000000 00000000 00000000

(nemu) x 0x80000000 8
查看内存 0x80000000:
0x80000000: 00000000 00000000 00000000 00000000
0x80000010: 00000000 00000000 00000000 00000000
```

### `help` - 帮助

显示所有可用命令的帮助信息。

```
(nemu) help
命令列表：
  c [N]          - 运行 N 条指令（默认一直运行）
  s [N]          - 单步执行 N 条指令（默认1条）
  info r         - 显示寄存器状态
  info w         - 显示监视点
  x ADDR [N]     - 查看内存，N 为字数（默认4）
  q              - 退出
  help           - 显示此帮助
```

## 调试技巧

### 1. 逐周期调试

使用 `s` 命令逐周期查看处理器状态：

```
(nemu) s
(nemu) info r
(nemu) s
(nemu) info r
```

### 2. 批量执行

先快速执行一定周期，再进入关键区域进行单步调试：

```
(nemu) c 1000      # 快速跳过前 1000 个周期
(nemu) s 10        # 仔细观察接下来的 10 个周期
```

### 3. 查看内存变化

在执行前后查看内存，观察数据变化：

```
(nemu) x 0x80000000
(nemu) c 100
(nemu) x 0x80000000
```

## 扩展开发

### 添加调试接口到 Chisel 设计

在 `Core.scala` 中添加调试端口：

```scala
class SuperscalarCoreWithMem(implicit val config: SuperscalarConfig) extends Module {
  val io = IO(new Bundle {
    // 现有接口...
    
    // 调试接口
    val debug = if (config.enableDebug) Some(new Bundle {
      val pc = Output(UInt(64.W))
      val regFile = Output(Vec(32, UInt(64.W)))
      val commit = Output(Bool())
      val commitInst = Output(UInt(32.W))
    }) else None
  })
  
  // 连接调试信号
  if (config.enableDebug) {
    io.debug.get.pc := core.fetchStage.pc
    io.debug.get.regFile := core.regFile.regs
    // ...
  }
}
```

### 在 C++ 中读取调试信号

修改 `sim_main.cpp` 的 `cmd_info` 函数：

```cpp
void cmd_info(const std::string& subcmd) {
    if (subcmd == "r") {
        std::cout << "=== 寄存器状态 ===" << std::endl;
        std::cout << "PC  = 0x" << std::hex << top->io_debug_pc << std::dec << std::endl;
        
        for (int i = 0; i < 32; i++) {
            std::cout << "x" << std::setw(2) << i << " = 0x" 
                      << std::hex << top->io_debug_regFile[i] << std::dec;
            if ((i + 1) % 4 == 0) std::cout << std::endl;
            else std::cout << "  ";
        }
    }
}
```

### 生成波形文件

修改 `sim/Makefile`，确保启用了 `--trace` 选项，然后在 C++ 代码中添加：

```cpp
#include <verilated_vcd_c.h>

VerilatedVcdC* tfp = new VerilatedVcdC;
top->trace(tfp, 99);
tfp->open("simulation.vcd");

// 在每个周期调用
tfp->dump(sim_time);
```

使用 GTKWave 查看波形：

```bash
gtkwave simulation.vcd
```

### 加载程序镜像

实现内存加载功能，从文件加载测试程序：

```cpp
// 在 main() 中添加
if (argc > 1) {
    if (!memory->load_image(argv[1], 0x80000000)) {
        return 1;
    }
}
```

运行时指定镜像文件：

```bash
./build/simulation program.bin
```

## 与 NEMU 的对比

| 特性 | NEMU | 本仿真器 |
|------|------|----------|
| 仿真对象 | 软件模拟的 CPU | Verilog RTL 设计 |
| 精度 | 指令级 | 周期精确 |
| 速度 | 快 | 较慢（RTL 仿真） |
| 调试命令 | ✅ 完整 | ⏳ 基本功能 |
| 监视点 | ✅ | ⏳ 待实现 |
| 表达式求值 | ✅ | ⏳ 待实现 |
| DiffTest | ✅ | ⏳ 待实现 |

## 常见问题

### Q1: 找不到 Verilator？

确保已安装 Verilator 并且在 PATH 中：

```bash
which verilator
verilator --version
```

### Q2: 编译错误 "VSuperscalarCoreWithMem.h: No such file"

需要先生成 Verilog 代码：

```bash
make verilog
```

### Q3: 如何加速仿真？

1. 使用 `-O3` 优化编译
2. 减少波形输出（仅在需要时启用 trace）
3. 考虑使用 Verilator 的多线程支持

### Q4: 如何添加自定义命令？

在 `sim_main.cpp` 的 `main_loop()` 中添加新的命令处理分支。

## 参考资料

- [Verilator 官方文档](https://verilator.org/guide/latest/)
- [一生一芯 NEMU 文档](https://ysyx.oscc.cc/docs/ics-pa/nemu.html)
- [Chisel/FIRRTL 调试指南](https://www.chisel-lang.org/chisel3/docs/explanations/debugging.html)

## 下一步

- 实现监视点功能
- 添加 DiffTest 支持（与 Spike/NEMU 对比）
- 实现指令级单步（而不是周期级）
- 添加性能计数器
- 实现更完善的反汇编显示

