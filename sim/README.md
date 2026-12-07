# 超标量处理器 Verilator 仿真器

类似 NEMU 的交互式仿真调试环境。

## 目录结构

```
sim/
├── csrc/              # C++ 源文件
│   ├── sim_main.cpp   # 主程序（命令行界面）
│   ├── memory.h/cpp   # 内存模型
│   └── debug.h/cpp    # 调试工具
├── Makefile           # Verilator 编译配置
└── build/             # 编译输出（自动生成）
```

## 编译与运行

### 1. 生成 Verilog 代码

首先需要从 Chisel 生成 Verilog：

```bash
cd ..
make verilog
```

这会在 `generated/` 目录生成 `SuperscalarCoreWithMem.sv`

### 2. 编译仿真器

```bash
cd sim
make sim
```

### 3. 运行仿真器

```bash
make run
```

或直接运行：

```bash
./build/simulation
```

## 命令列表

仿真器提供类似 NEMU 的交互式命令行界面：

### 基本控制命令

- `c [N]` - Continue，运行 N 个时钟周期（省略 N 则持续运行）
- `s [N]` - Step，单步执行 N 个时钟周期（默认 1）
- `q` - Quit，退出仿真器
- `help` - 显示命令帮助

### 信息查看命令

- `info r` - 显示寄存器状态
- `info w` - 显示监视点列表
- `x ADDR [N]` - Examine memory，查看内存地址的内容（N 为字数，默认 4）

### 使用示例

```
(nemu) s 10          # 单步执行10个周期
(nemu) c 1000        # 运行1000个周期
(nemu) info r        # 查看寄存器
(nemu) x 0x80000000  # 查看内存
(nemu) q             # 退出
```

## 功能特性

### 已实现

- ✅ 交互式命令行界面
- ✅ 单步执行（按周期）
- ✅ 连续执行指定周期数
- ✅ 内存模型（128MB）
- ✅ 基本的调试信息输出

### 待实现

- ⏳ 读取设计中的寄存器值（需要添加调试接口）
- ⏳ 监视点功能
- ⏳ 反汇编显示
- ⏳ 波形生成（VCD）
- ⏳ 从文件加载程序镜像
- ⏳ DiffTest（与参考模型对比）

## 扩展设计

### 添加调试接口

要实现寄存器读取功能，需要在 Chisel 设计中添加调试接口：

```scala
class SuperscalarCoreWithMem extends Module {
  val io = IO(new Bundle {
    // ... 其他接口 ...
    
    // 调试接口
    val debug = new Bundle {
      val reg_file = Output(Vec(32, UInt(64.W)))
      val pc = Output(UInt(64.W))
      val commit = Output(Bool())
      val commitInst = Output(UInt(32.W))
    }
  })
}
```

### 添加波形输出

在运行时添加 `+trace` 参数即可生成 VCD 波形文件：

```bash
./build/simulation +trace
```

波形文件可用 GTKWave 查看：

```bash
gtkwave simulation.vcd
```

## 依赖

- Verilator >= 4.0
- C++ 编译器（支持 C++14）
- Make

## 参考

- [Verilator 官方文档](https://verilator.org/guide/latest/)
- [NEMU 文档](https://ysyx.oscc.cc/docs/ics-pa/nemu.html)

