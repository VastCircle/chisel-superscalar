# ICache 相关文件清单

## 📁 源代码文件

### Chisel/Scala 实现

| 文件 | 行数 | 说明 |
|------|------|------|
| `src/main/scala/superscalar/frontend/icache.scala` | ~350 | ICache 核心模块、Wrapper 和测试 |
| `src/main/scala/superscalar/frontend/FrontendWithCache.scala` | ~280 | 集成示例和性能测试 |

**总计**: 2 个文件，约 630 行代码

### 主要模块

1. **ICache** - 核心指令缓存
   - 直接映射，2KB 容量
   - 6 状态状态机
   - 支持超标量取指
   - 性能计数器

2. **ICacheWrapper** - 接口适配器
   - 简化 Frontend 集成
   - 自动请求/响应处理

3. **FrontendWithCache** - 完整前端
   - 集成 ICache + 分支预测
   - 调试接口
   - 性能监控

4. **ICachePerformanceTest** - 性能测试
   - 自动化测试框架
   - 命中率统计
   - 性能分析

5. **ICacheTest** - 基本测试
   - 简单功能验证
   - 内存模拟

## 📚 文档文件

| 文件 | 行数 | 说明 |
|------|------|------|
| `ICACHE_DESIGN.md` | ~510 | 详细设计文档 |
| `ICACHE_QUICK_REF.md` | ~370 | 快速参考指南 |
| `ICACHE_SUMMARY.md` | ~280 | 实现总结 |
| `ICACHE_FILES.md` | ~150 | 本文件 - 文件清单 |

**总计**: 4 个文档，约 1310 行

## 📊 统计汇总

### 代码分布

```
源代码:    630 行 (32%)
文档:     1310 行 (68%)
总计:     1940 行
```

### 模块功能

```
核心缓存逻辑:  ~250 行
状态机控制:    ~100 行
接口适配:      ~80 行
测试代码:      ~200 行
文档注释:      占 15%
```

## 🎯 模块依赖关系

```
ICache
  └─> SuperscalarConfig (隐式参数)
  └─> ICacheConfig (显式参数)

ICacheWrapper
  └─> ICache
  └─> SuperscalarConfig

FrontendWithCache
  ├─> ICacheWrapper
  ├─> BranchHistoryTable
  ├─> BranchTargetBuffer
  └─> FrontendPacket

ICachePerformanceTest
  └─> FrontendWithCache
```

## 🔗 与现有代码的集成点

### 依赖的模块

| 模块 | 文件 | 用途 |
|------|------|------|
| `SuperscalarConfig` | `Config.scala` | 配置参数 |
| `FrontendPacket` | `Frontend.scala` | 输出数据格式 |
| `BranchHistoryTable` | `Frontend.scala` | 分支预测 |
| `BranchTargetBuffer` | `Frontend.scala` | 分支目标 |

### 接口定义

#### CPU 侧接口
```scala
// 请求
val req = Flipped(Valid(new Bundle {
  val addr = UInt(config.xlen.W)
}))

// 响应
val resp = Output(new Bundle {
  val valid = Bool()
  val data = Vec(config.fetchWidth, UInt(32.W))
  val ready = Bool()
})
```

#### 内存侧接口
```scala
// 请求
val req = Decoupled(new Bundle {
  val addr = UInt(config.xlen.W)
})

// 响应
val resp = Flipped(Valid(new Bundle {
  val data = UInt(64.W)
}))
```

## 📝 使用示例

### 最简单的使用

```scala
// 1. 实例化
val icache = Module(new ICacheWrapper())

// 2. 连接 CPU 侧
icache.io.cpu.addr := pc
val insts = icache.io.cpu.inst

// 3. 连接内存侧
icache.io.mem <> memInterface
```

### 完整集成

```scala
// 使用 FrontendWithCache
val frontend = Module(new FrontendWithCache())

// 连接到内存系统
frontend.io.mem <> memArbiter.io.icache

// 连接到后端
frontend.io.toBackend <> backend.io.fromFrontend
frontend.io.fromBackend <> backend.io.toFrontend

// 调试
io.debug := frontend.io.debug
```

## 🧪 测试文件（建议添加）

### 单元测试

```
src/test/scala/superscalar/frontend/
├── ICacheSpec.scala          # 基本功能测试
├── ICacheHitSpec.scala       # 命中测试
├── ICacheMissSpec.scala      # 缺失测试
└── ICachePerformanceSpec.scala  # 性能测试
```

### 测试内容

1. **基本功能**
   - [ ] 缓存命中正确返回数据
   - [ ] 缓存缺失触发内存读取
   - [ ] 标签比较逻辑正确
   - [ ] 数据数组读写正确

2. **边界条件**
   - [ ] 地址边界（0, maxAddr）
   - [ ] 缓存块边界
   - [ ] 连续访问
   - [ ] 冲突访问

3. **性能测试**
   - [ ] 命中率统计
   - [ ] 访问延迟测量
   - [ ] 内存带宽利用率

## 🔄 版本历史

### v1.0 (2025-10-31)
- ✅ 初始实现
- ✅ 直接映射缓存
- ✅ 超标量支持
- ✅ 完整文档

### 未来版本规划

#### v1.1 (计划)
- [ ] 跨块取指支持
- [ ] Critical Word First
- [ ] 增加单元测试

#### v2.0 (计划)
- [ ] 组相联支持
- [ ] 硬件预取器
- [ ] 非阻塞缓存

## 📦 构建产物

### 编译生成

```
target/scala-2.13/classes/
└── superscalar/
    └── frontend/
        ├── ICache.class
        ├── ICache$.class
        ├── ICacheWrapper.class
        ├── FrontendWithCache.class
        └── ... (其他类文件)
```

### Verilog 生成

```bash
sbt "runMain superscalar.GenerateVerilogSim"
```

生成文件：
```
generated/
└── SuperscalarCoreWithSimPeripherals.sv
    (包含 ICache 的 Verilog 代码)
```

## 🛠️ 开发工具

### 推荐工具

1. **IDE**: IntelliJ IDEA + Scala 插件
2. **构建**: sbt 1.9.7
3. **仿真**: Verilator 5.x
4. **波形**: GTKWave
5. **版本控制**: Git

### 调试命令

```bash
# 编译
sbt compile

# 测试
sbt test

# 生成 Verilog
sbt "runMain superscalar.GenerateVerilogSim"

# 查看依赖
sbt dependencyTree
```

## 📖 阅读顺序建议

### 对于新用户

1. **ICACHE_QUICK_REF.md** - 快速了解基本用法
2. **icache.scala** - 查看代码实现
3. **FrontendWithCache.scala** - 学习集成方法
4. **ICACHE_DESIGN.md** - 深入理解设计

### 对于开发者

1. **ICACHE_DESIGN.md** - 理解架构
2. **icache.scala** - 研究实现细节
3. **ICACHE_SUMMARY.md** - 了解状态和计划
4. **本文件** - 查看文件组织

## ✅ 检查清单

### 代码质量

- [x] 编译通过
- [x] 无 linter 警告
- [x] 代码格式规范
- [x] 注释完整
- [ ] 单元测试覆盖

### 文档质量

- [x] 设计文档完整
- [x] 使用示例清晰
- [x] 调试指南详细
- [x] API 说明准确

### 集成准备

- [x] 接口定义明确
- [x] 依赖关系清楚
- [ ] 内存仲裁器适配
- [ ] 端到端测试

## 🎓 学习资源

### 推荐阅读

1. **Cache Memory Design**
   - [Wikipedia: CPU cache](https://en.wikipedia.org/wiki/CPU_cache)
   - [Computer Architecture, 6th Edition](https://www.elsevier.com/books/computer-architecture/hennessy/978-0-12-383872-8)

2. **Chisel/Scala**
   - [Chisel Book](https://github.com/schoeberl/chisel-book)
   - [Chisel API Documentation](https://www.chisel-lang.org/api/latest/)

3. **RISC-V**
   - [RISC-V ISA Specification](https://riscv.org/technical/specifications/)
   - [RISC-V Reader](http://riscvbook.com/)

### 相关项目

- [BOOM](https://github.com/riscv-boom/riscv-boom) - Berkeley Out-of-Order Machine
- [Rocket Chip](https://github.com/chipsalliance/rocket-chip)
- [SiFive Cores](https://github.com/sifive/sifive-blocks)

## 📞 联系和支持

如有问题或建议：

1. 查看相关文档
2. 检查代码注释
3. 运行测试验证
4. 提交 Issue 或 PR

---

**最后更新**: 2025-10-31  
**维护者**: Chisel Superscalar Team  
**状态**: ✅ 完成并文档化

