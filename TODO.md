# FTQ/BPU Refactor TODO

## ✅ 已完成 (Completed)

1. **✅ 基于香山设计创建简化版 FTQ**
   - 创建了 `SimpleFTQ.scala` - 基于香山 FTQ 的核心功能
   - 定义了 `SimpleFTQEntry` 包含必要字段：startPC, nextPC, predictions, taken, cfiIndex, bpuMeta
   - 实现了多指针管理：bpuPtr, ifuPtr, commitPtr
   - 支持 BPU 分配、IFU 请求、提交和重定向功能

2. **✅ 更新 BPU 输出接口**
   - 修改 BPU 输出为 `Decoupled(new SimpleFTQEntry)`
   - 构造完整的 SimpleFTQEntry 包含所有必要信息
   - 正确设置 CFI 索引和预测状态

3. **✅ 更新顶层连接**
   - 修改 `DecoupledFrontend` 使用 `SimpleFTQ`
   - 更新 BPU-FTQ 和 FTQ-IFU 连接
   - 移除不必要的 BPUDriver 中间层

4. **✅ 创建测试用例**
   - 实现 `SimpleFTQTest.scala` 验证基本功能
   - 测试分配、取指、提交和重定向流程

## 🔄 进行中 (In Progress)

5. **修复接口兼容性**
   - IFU 缺少 icache 接口定义
   - 需要更新 IFU 使用 SimpleFTQEntry
   - 修复 DecoupledFrontend 中的参数传递问题

## 📋 待完成 (TODO)

6. **完善功能**
   - 添加更详细的 BPU 元数据处理
   - 实现更精确的重定向逻辑
   - 添加性能计数器和调试信息

7. **集成测试**
   - 更新 `DecoupledFrontendTest.scala` 使用新接口
   - 运行完整的前端测试
   - 验证与后端的接口兼容性

## 📝 设计说明

### SimpleFTQ vs 香山 FTQ 主要差异：
- **简化的条目结构**：移除了复杂的预取、多级流水线支持
- **统一的指针管理**：简化为3个主要指针而非香山的多个复制指针
- **直接的状态管理**：使用简单的 valid/fetched/committed 状态
- **基础的重定向处理**：支持分支预测错误的基本恢复机制

### 核心功能保持：
- ✅ BPU 预测结果缓存
- ✅ IFU 取指请求管理  
- ✅ 重定向和提交处理
- ✅ 预测更新支持
