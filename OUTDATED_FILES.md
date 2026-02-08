# 过时文件和脚本清单

本文档列出了项目中已过时或需要更新的文件和脚本。

## ⚠️ 已过时的文件

### 1. `quickstart.sh` ❌

**状态**: 完全过时  
**问题**: 
- 使用 `sbt` 命令，但项目已迁移到 Mill
- 引用的命令和路径都不再有效

**建议**: 
- 删除此文件，或
- 重写为 Mill 版本

**替代方案**: 使用以下命令：
```bash
# 1. 激活 conda 环境
conda activate chisel-superscalar

# 2. 编译项目
mill compileAll

# 3. 生成 Verilog
mill superscalar.runMain top.GenerateSimTop --target-dir build

# 4. 构建仿真器
make emu
```

---

### 2. `CLAUDE.md` ⚠️

**状态**: 已更新（2025-01-XX）  
**之前的问题**: 
- 所有命令都使用 `sbt`
- 引用了不存在的 `sim/` 目录结构
- 缺少 conda 环境说明

**当前状态**: ✅ 已更新为 Mill 命令

---

### 3. `Makefile` (顶层) ⚠️

**状态**: 部分可用，但包含过时引用  
**问题**: 
- 引用了 `sim/` 目录（已不再使用）
- 部分目标可能不工作

**当前可用的目标**:
- ✅ `make emu` - 构建 Difftest 仿真器（推荐）
- ✅ `make sim-verilog` - 生成 SimTop Verilog
- ❌ `make sim` - 引用了不存在的 `sim/` 目录
- ❌ `make sim-run` - 引用了不存在的 `sim/` 目录

**建议**: 
- 保留 `make emu` 和 `make sim-verilog`
- 删除或更新引用 `sim/` 的目标

---

## 📝 需要更新的内容

### 1. Chisel 版本说明

**位置**: `build.sc` 第 11 行  
**问题**: 
```scala
val chiselV = "7.0.0"  // 升级到 7.3.0 以匹配 difftest
```

**建议**: 
- 确认是否需要升级到 7.3.0
- 如果不需要，删除注释
- 如果需要，执行升级并测试

---

### 2. 项目 README

**状态**: 不存在  
**建议**: 
- 创建 `README.md`，包含：
  - 项目简介
  - 快速开始指南
  - 构建说明
  - 链接到 `PROJECT_ANALYSIS.md` 获取详细信息

---

## ✅ 已更新的文件

1. **`CLAUDE.md`** - 已更新为 Mill 命令
2. **`PROJECT_ANALYSIS.md`** - 新建，包含完整的项目分析
3. **`environment.yml`** - 最新，包含 verilator 5.044 和 zlib
4. **`difftest/Makefile`** - 已添加 conda 环境支持

---

## 🔄 迁移指南

### 从 SBT 到 Mill 的命令对照

| SBT 命令 | Mill 命令 |
|---------|----------|
| `sbt compile` | `mill superscalar.compile` |
| `sbt test` | `mill superscalar.test` |
| `sbt "testOnly X"` | `mill superscalar.test.testOnly X` |
| `sbt "runMain X"` | `mill superscalar.runMain X` |
| `sbt clean` | `mill cleanAll` 或 `rm -rf out` |

### 构建流程变化

**旧流程 (SBT)**:
```bash
sbt "runMain superscalar.GenerateVerilogSim"
cd sim && make
```

**新流程 (Mill + Difftest)**:
```bash
mill superscalar.runMain top.GenerateSimTop --target-dir build
make emu
./build/verilator-compile/emu -i <test>
```

---

## 📋 待办事项

- [ ] 删除或重写 `quickstart.sh`
- [ ] 清理顶层 `Makefile` 中的过时目标
- [ ] 创建 `README.md`
- [ ] 确认并统一 Chisel 版本（7.0.0 vs 7.3.0）
- [ ] 更新所有文档中的版本号引用

---

## 参考

- 详细项目分析: `PROJECT_ANALYSIS.md`
- 更新的开发指南: `CLAUDE.md`
- Difftest 文档: `difftest/README.md`
