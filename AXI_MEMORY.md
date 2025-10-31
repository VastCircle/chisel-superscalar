# AXI 统一内存接口设计

## 概述

本设计将指令内存和数据内存统一为一个 AXI4-Lite 接口，符合现代 SoC 设计的标准做法。

## 架构图

```
┌─────────────────────────────────────────────────────┐
│          Superscalar Core with AXI                  │
├──────────────────┬──────────────────────────────────┤
│    Frontend      │         Backend                  │
│  ┌────────────┐  │  ┌────────────┐                  │
│  │  Fetch     │  │  │  Decode    │                  │
│  │  Unit      │  │  │  Issue     │                  │
│  └────┬───────┘  │  │  Execute   │                  │
│       │ I-Req    │  │  ROB       │                  │
│       ↓          │  └────┬───────┘                  │
│  ┌────────────┐  │       │ D-Req                    │
│  │            │  │       ↓                          │
│  │            ├──┼──→┌──────────────────┐          │
│  │  Memory    │  │   │ Memory Arbiter   │          │
│  │  Arbiter   │◄─┼───┤  - Priority      │          │
│  │            │  │   │  - Buffering     │          │
│  └────┬───────┘  │   └────────┬─────────┘          │
│       │          │            │                     │
└───────┼──────────┴────────────┼─────────────────────┘
        │                       │
        └───────────┬───────────┘
                    ↓
            ┌────────────────┐
            │  AXI4-Lite     │
            │  Interface     │
            └────────┬───────┘
                     ↓
            ┌────────────────┐
            │  AXI Memory    │
            │  (External)    │
            └────────────────┘
```

## 主要组件

### 1. AXI4-Lite 接口定义

#### 读事务通道
- **AR (Address Read)**：读地址通道
  - `arvalid`, `arready`: 握手信号
  - `araddr`: 读地址
  - `arprot`: 保护类型

- **R (Read Data)**：读数据通道
  - `rvalid`, `rready`: 握手信号
  - `rdata`: 读数据
  - `rresp`: 响应状态

#### 写事务通道
- **AW (Address Write)**：写地址通道
  - `awvalid`, `awready`: 握手信号
  - `awaddr`: 写地址
  - `awprot`: 保护类型

- **W (Write Data)**：写数据通道
  - `wvalid`, `wready`: 握手信号
  - `wdata`: 写数据
  - `wstrb`: 字节选通

- **B (Write Response)**：写响应通道
  - `bvalid`, `bready`: 握手信号
  - `bresp`: 响应状态

### 2. 内存仲裁器（MemoryArbiter）

**功能**：仲裁来自前端（取指）和后端（数据访问）的内存请求

**仲裁策略**：
- 优先级：指令取指 > 数据访问（避免取指饿死）
- 状态机：
  ```
  IDLE → I_FETCH / D_READ / D_WRITE → WAIT_RESP → IDLE
  ```

**输入**：
- `ireq`: 指令取指请求（来自 Frontend）
- `dreq`: 数据访问请求（来自 Backend）

**输出**：
- `iresp`: 指令取指响应
- `dresp`: 数据访问响应
- `axi`: AXI4-Lite 主接口

### 3. AXI 内存模块（AXI4LiteMemory）

**功能**：AXI 从设备，模拟内存行为

**特性**：
- 容量：可配置（默认 128KB）
- 接口：AXI4-Lite 从设备
- 初始化：可预加载指令
- 延迟：单周期响应（简化版）

## 顶层模块

### 方式一：SuperscalarCoreTopWithAXI
**用途**：仿真和验证

**特点**：
- ✅ 包含内部 AXI 内存
- ✅ 可直接仿真
- ✅ 适合功能验证

**接口**：
```scala
class SuperscalarCoreTopWithAXI {
  val io = new Bundle {
    // 调试接口
    val debug = new Bundle {
      val pc: UInt(64.W)
      val commitValid: Vec[Bool]
      val commitPC: Vec[UInt]
    }
  }
}
```

### 方式二：SuperscalarCoreTopAXIOnly
**用途**：SoC 集成

**特点**：
- ✅ 仅引出 AXI 接口
- ✅ 连接外部内存控制器
- ✅ 适合 SoC 集成

**接口**：
```scala
class SuperscalarCoreTopAXIOnly {
  val io = new Bundle {
    // AXI 内存接口
    val mem = new AXI4LiteMaster(64, 64)
    
    // 调试接口
    val debug = new Bundle {
      val pc: UInt(64.W)
      val commitValid: Vec[Bool]
      val commitPC: Vec[UInt]
    }
  }
}
```

## 使用方法

### 生成 Verilog

```bash
# 方式一：生成带内部内存的版本（用于仿真）
sbt "runMain superscalar.GenerateVerilogAXI"

# 输出文件：
# - SuperscalarCoreTopWithAXI.sv  (带内部内存)
# - SuperscalarCoreTopAXIOnly.sv  (仅 AXI 接口)
```

### 在 Verilog 中使用

#### 使用带内部内存的版本
```verilog
module testbench;
  SuperscalarCoreTopWithAXI core(
    .clock(clk),
    .reset(rst),
    .io_debug_pc(debug_pc),
    .io_debug_commitValid(commit_valid),
    .io_debug_commitPC(commit_pc)
  );
endmodule
```

#### 使用仅 AXI 接口的版本
```verilog
module soc_top;
  // 处理器核心
  SuperscalarCoreTopAXIOnly core(
    .clock(clk),
    .reset(rst),
    
    // AXI 接口
    .io_mem_arvalid(axi_arvalid),
    .io_mem_arready(axi_arready),
    .io_mem_ar_addr(axi_araddr),
    // ... 其他 AXI 信号
    
    // 调试接口
    .io_debug_pc(debug_pc)
  );
  
  // 外部 AXI 内存控制器
  axi_memory_controller mem_ctrl(
    .s_axi_arvalid(axi_arvalid),
    .s_axi_arready(axi_arready),
    .s_axi_araddr(axi_araddr),
    // ... 其他 AXI 信号
  );
endmodule
```

## AXI 时序图

### 读事务
```
Clock    : __|‾‾|__|‾‾|__|‾‾|__|‾‾|__|‾‾|__|‾‾|__
arvalid  : ________|‾‾‾‾‾‾‾‾‾|_________________
arready  : _______________|‾‾‾‾‾‾‾|____________
araddr   : --------< ADDR >---------------------
           
rvalid   : ___________________|‾‾‾‾‾‾‾|________
rready   : _______________|‾‾‾‾‾‾‾‾‾‾‾|________
rdata    : -------------------< DATA >---------
```

### 写事务
```
Clock    : __|‾‾|__|‾‾|__|‾‾|__|‾‾|__|‾‾|__|‾‾|__
awvalid  : ________|‾‾‾‾‾‾‾‾‾|_________________
awready  : _______________|‾‾‾‾‾‾‾|____________
awaddr   : --------< ADDR >---------------------

wvalid   : ________|‾‾‾‾‾‾‾‾‾|_________________
wready   : _______________|‾‾‾‾‾‾‾|____________
wdata    : --------< DATA >---------------------

bvalid   : ___________________|‾‾‾‾‾‾‾|________
bready   : _______________|‾‾‾‾‾‾‾‾‾‾‾|________
```

## 性能考虑

### 当前实现
- **仲裁延迟**：1-2 周期
- **内存延迟**：1 周期（理想化）
- **优先级**：指令优先（避免取指饿死）

### 优化方向
1. **指令预取缓冲**
   - 解耦取指和执行
   - 减少仲裁冲突

2. **数据缓存**
   - L1 D-Cache
   - 减少内存访问

3. **指令缓存**
   - L1 I-Cache
   - 提高取指带宽

4. **多端口内存**
   - 支持并发访问
   - 提高带宽利用率

## 与外部内存控制器集成

### Xilinx AXI Interconnect
```verilog
// 使用 Xilinx AXI Interconnect IP
axi_interconnect_0 interconnect (
  .ACLK(clk),
  .ARESETN(~rst),
  
  // 主接口（处理器）
  .S00_AXI_arvalid(core_axi_arvalid),
  .S00_AXI_arready(core_axi_arready),
  // ... 更多信号
  
  // 从接口（DDR 控制器）
  .M00_AXI_arvalid(ddr_axi_arvalid),
  .M00_AXI_arready(ddr_axi_arready),
  // ... 更多信号
);
```

### 其他 SoC 总线
- AHB 桥接
- APB 桥接
- Wishbone 桥接

## 调试技巧

### 监控 AXI 事务
```scala
// 在仿真中添加
when(io.mem.arvalid && io.mem.arready) {
  printf("AXI READ: addr=0x%x\n", io.mem.ar.addr)
}

when(io.mem.rvalid && io.mem.rready) {
  printf("AXI READ DATA: data=0x%x, resp=%d\n", 
         io.mem.r.data, io.mem.r.resp)
}
```

### 使用 VCD 波形
```bash
# 在 Verilator 仿真中生成波形
./simulation +trace

# 使用 GTKWave 查看
gtkwave simulation.vcd
```

## 与原架构对比

| 特性 | 原架构 | AXI 架构 |
|------|--------|----------|
| 接口类型 | 分离的 I-Mem + D-Mem | 统一 AXI |
| 内存仲裁 | 无 | ✅ 硬件仲裁器 |
| 标准化 | 自定义 | ✅ AXI4-Lite |
| SoC 集成 | 困难 | ✅ 易于集成 |
| 扩展性 | 有限 | ✅ 支持多主多从 |

## 参考资料

- [AMBA AXI4-Lite Specification](https://developer.arm.com/documentation/ihi0022/latest/)
- [Xilinx AXI Reference Guide](https://www.xilinx.com/support/documentation/ip_documentation/axi_ref_guide/latest/ug1037-vivado-axi-reference-guide.pdf)


