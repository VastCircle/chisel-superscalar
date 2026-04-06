# XiangShan 异常处理流程梳理

这份文档面向“参考 XiangShan 给本项目补异常处理”的场景来写。重点不是罗列 CSR 规格，而是把 XiangShan 里异常从**产生**、到 **ROB 收敛**、到 **提交点触发 trap**、再到 **CSR 更新与前端重定向恢复** 的整条链路串起来。

## 1. 总体思路

XiangShan 的异常处理本质上是：

1. 异常可以在前端、译码、执行、访存等多个阶段被发现。
2. 但异常不会在发现当拍直接生效。
3. 所有异常最终都要收敛到 **ROB**。
4. 只有当“最老的那个异常对应的指令”走到 **ROB 队头** 时，才真正触发 trap。
5. trap 触发后，CSR 负责更新 `mepc/mcause/mtval` 或 `sepc/scause/stval`，CtrlBlock/Frontend 负责 redirect，ROB/rename 负责回滚年轻指令和投机状态。

也就是说，XiagShan 的核心目标是：

- 支持乱序执行时尽早发现异常
- 但保持 **precise exception**
- 保证从软件视角看，异常一定发生在“所有更老指令已经提交、当前出错指令尚未提交、所有更年轻指令都未生效”的点上

## 2. 核心设计原则

### 2.1 发现异常和处理异常是两件事

- 前端/译码/执行/访存负责“发现异常”
- ROB 负责“决定什么时候让异常生效”

这是 XiangShan 和简单顺序流水的最大差别。

### 2.2 只保留最老异常

ROB 里不会并行处理一堆异常。真正有意义的只有“程序序最老的那个异常”。

原因很简单：

- 一旦更老的异常生效
- 它后面的年轻指令都会被 flush
- 年轻异常也自然失效

### 2.3 trap 走提交点

无论异常是在 IFU、Decode、LoadUnit、StoreUnit、CSR 单元还是别的 FU 里发现，最终都要等到 ROB head 才真正 trap。

这点是 precise trap 的根本。

## 3. 异常从哪里产生

XiagShan 的异常源大致有四类。

### 3.1 前端取指异常

前端可能产生：

- instruction access fault
- instruction page fault
- guest page fault
- 取指相关权限/映射错误

这些异常会随着取回来的指令一起进入后端，而不是前端自己直接跳 trap handler。

### 3.2 译码异常

Decode 阶段会做一些同步检查，例如：

- illegal instruction
- 一部分 system/CSR 指令合法性检查
- 某些向量相关检查

译码一旦发现异常，异常信息会直接挂到 uop 上，并进入后续后端链路。

### 3.3 执行阶段异常

执行单元可能产生：

- CSR 访问非法
- `ecall`
- `ebreak`
- `mret/sret` 非法权限
- 某些控制类指令异常

这些异常通常以执行结果的一部分形式写回 ROB。

### 3.4 访存异常

Load/Store/AMO 流水里会发现：

- misaligned load/store
- load/store access fault
- load/store page fault
- PMP/PMA/TLB 相关异常

这些异常同样不会当场 trap，而是在写回或完成阶段报告给 ROB。

## 4. 异常如何进入 ROB

XiagShan 里，异常进入 ROB 主要有两条路径。

### 4.1 入队时携带的早期异常

前端和译码阶段已经知道的异常，会随着 uop 一起进入 ROB。

典型例子：

- fetch exception
- decode illegal instruction

这类异常在 ROB entry 创建时就已经带上了异常位和 cause。

### 4.2 写回时报告的晚期异常

执行/访存阶段发现的异常，会通过写回口报告给 ROB。

典型例子：

- load/store fault
- CSR illegal access
- `ecall/ebreak`

ROB 收到 FU 写回后，会把对应 entry 标记为：

- `executed = 1`
- `exception = 1`
- `exceptionVec = cause`

## 5. ROB 如何保证 precise exception

这部分是整条流程的核心。

### 5.1 ROB 只允许顺序提交

ROB 每拍只从队头开始看，判断是否能连续提交若干条指令。

基本要求是：

- entry 有效
- 指令已经执行完成
- 前面没有阻断

### 5.2 一旦提交窗口内遇到异常，停止在异常前

如果提交窗口里第 0 条正常、第 1 条异常：

- 第 0 条可以提交
- 第 1 条不能提交
- 第 2 条以及后面也不能提交

这样做的结果是：

- 更老的正常指令先退休
- 异常指令最终会在下一拍成为 ROB head

### 5.3 真正 trap 的条件

只有当异常指令满足下面几个条件时，才会真正 trap：

- 它已经执行完成
- 它是 ROB head
- 它前面所有更老指令都已经提交完

这时 ROB 不再把它当普通 commit，而是发出：

- trap 请求
- flush/redirect 请求

## 6. ExceptionGen/最老异常选择

XiagShan 的文档和实现里有一个非常关键的概念：**ExceptionGen**。

它的职责可以概括成一句话：

- 从多个异常来源里，只选出“最老的那个异常”

来源包括：

- enqueue 阶段进来的前端/译码异常
- writeback 阶段回来的执行/访存异常

对于乱序写回的异常，ROB 需要比较 `robIdx/robPtr`，确保最终留下的是程序序最老者。

## 7. trap 触发后的 CSR 处理

当 ROB 决定“这拍真的要 trap”之后，trap 信息会送到 CSR。

CSR 主要做三件事。

### 7.1 决定 trap 交给哪一级处理

根据当前特权级和委托寄存器：

- `medeleg`
- `mideleg`

CSR 判断本次异常/中断应该进入：

- M-mode trap handler
- S-mode trap handler

### 7.2 更新 trap 相关 CSR

典型更新包括：

- `mepc/sepc`：保存返回 PC
- `mcause/scause`：保存异常或中断原因
- `mtval/stval`：保存 trap value
- `mstatus/sstatus`：保存/切换中断使能和前一特权级

对软件来说，这一步就是 trap 上下文建立。

### 7.3 给出 trap 入口地址

CSR 最终会算出 trap handler 入口：

- `mtvec`
- `stvec`

CtrlBlock/Frontend 就靠这个目标地址完成 redirect。

## 8. CtrlBlock 和 Frontend 怎么响应 trap

ROB 触发 trap 后，不只是改 CSR，还要把整机执行流改掉。

XiagShan 的大致动作是：

1. ROB 发出 robflush/trap 信号
2. CtrlBlock 识别这不是普通分支 redirect，而是真正的 trap redirect
3. CSR 提供 trap target
4. Frontend 收到 redirect 后，从 trap handler 重新取指

这里要注意两类 flush 的区别。

### 8.1 普通 redirect

例如：

- branch mispredict
- load-store violation replay

这类 redirect 只需要改 PC，不需要 CSR 参与 trap 状态更新。

### 8.2 trap redirect

例如：

- exception
- interrupt
- `xret`

这类 redirect 不仅改 PC，还必须同步更新特权态和 trap CSR。

## 9. trap 之后怎么恢复后端状态

trap 触发后，更年轻的投机状态必须全部丢掉。

XiagShan 这部分通常包括：

- flush issue queue / pipeline stage
- 清除更年轻 ROB entry
- 恢复 rename map / freelist 到正确点
- 恢复向量或其它投机状态缓存

本质上是在做一次“从 commit 点回滚到架构态”。

如果没有这一步，即便 PC 跳到了 trap handler，后端内部状态也会脏掉。

## 10. 中断和异常的关系

XiagShan 对中断的处理原则和异常很像：

- 中断来源先由 CSR 侧收集和筛选
- 真正接受中断也放在提交点
- 只有在安全提交边界才让中断生效

这样做的目的还是 precise trap。

区别主要是：

- 异常是某条指令导致的
- 中断通常是异步外部事件

但两者最终都会走“提交点触发 trap -> CSR 更新 -> redirect”这条主链路。

## 11. `mret/sret` 返回流程

`mret/sret` 不是普通算术指令，也不是普通分支。

XiagShan 里的处理方式可以理解成：

1. 先检查它是否合法
2. 如果不合法，转成 illegal instruction 异常
3. 如果合法，在提交点触发一次“trap return redirect”
4. CSR 恢复：
   - `MIE/SIE`
   - `MPIE/SPIE`
   - `MPP/SPP`
   - 当前特权级
5. 前端 redirect 到 `mepc/sepc`

所以 `xret` 的本质是：

- 一条在提交点生效的控制类重定向

## 12. 向量访存的特殊点

XiagShan 在向量访存异常上有额外复杂度。

原因是：

- 一条向量访存可能拆成多个微操作
- 可能存在部分完成
- 异常时还要维护 `vstart`

因此它不仅要记“最老异常是哪条指令”，还要记这条向量指令内部更细的进度信息。

这一部分如果你的处理器暂时不做向量，可以先不跟。

## 13. 你实现时最值得照搬的部分

如果你的目标是给当前处理器补一套“够稳、够清楚”的异常处理，最应该参考 XiangShan 的不是全部细节，而是下面这几个原则。

### 13.1 异常统一收敛到 ROB

不要在 LoadUnit、CSRUnit、Decode 里发现异常后直接改 PC。

正确做法是：

- 在发现处生成 `exception + cause + trap value`
- 交给 ROB entry 保存

### 13.2 只在 ROB head 生效

ROB commit 逻辑应该做到：

- 正常指令连续提交
- 一旦遇到异常或 `xret`，停止在该条前
- 等它成为 head 后再 trap/return

### 13.3 用统一 redirect 基础设施处理 trap

不要单独做一套“异常专用跳转线”。

更好的方式是：

- 分支错判、访存违例、trap 都复用统一 redirect bundle
- 但在控制面上区分“普通 redirect”和“trap redirect”

### 13.4 CSR 只负责特权态和 trap 目标

CSR 不应该自己决定什么时候 trap。

职责分工应该是：

- ROB：决定 trap 生效时机
- CSR：决定 trap 该进哪一级、写哪些 CSR、目标地址是多少

### 13.5 flush 后一定要恢复 rename/投机状态

异常处理不是“跳个 PC”就完了。

必须保证：

- 更年轻指令全部失效
- 物理寄存器映射回到架构正确点
- load/store 队列等投机结构同步清理

## 14. 推荐的实现分层

如果直接映射到本项目，可以按下面分层去做。

### 14.1 Decode / FU / LSU

输出：

- `exception`
- `exceptionVec`
- 可选 `trapValue`

### 14.2 ROB

负责：

- 保存异常位
- 提交窗口遇异常时阻断
- head 异常触发 local redirect
- head `mret/sret` 触发 return redirect

### 14.3 CSRFile

负责：

- 特权级
- `mepc/mcause/mtval`
- `sepc/scause/stval`
- `mtvec/stvec`
- trap target / return target 计算

### 14.4 Backend 控制面

负责：

- 统一选择 redirect 来源
- 保证 trap redirect 优先级高于普通执行期 redirect
- 把 redirect 发给 frontend、rename、issue、lsu

## 15. 一句话总结

XiagShan 的异常处理可以概括为：

- **异常在各处发现**
- **在 ROB 收敛成最老异常**
- **只在提交点生效**
- **由 CSR 更新 trap 上下文**
- **由 CtrlBlock/Frontend 完成 redirect**
- **由 ROB/rename/队列恢复投机状态**

如果你后面要继续把这套东西映射到本项目，最直接的下一步就是把你自己的实现也画成同样的链：

```text
Decode / FU / LSU
  -> ROB entry / wb exception
  -> ROB head detect
  -> CSR trap / xret target
  -> unified redirect
  -> Frontend flush & restart
  -> Rename / IQ / LSU rollback
```

## 16. 参考资料

- XiangShan 用户手册：异常与中断
- XiangShan 设计文档：ROB
- XiangShan 设计文档：CtrlBlock
- XiangShan 设计文档：CSR
- XiangShan 设计文档：Decode
- XiangShan 官方源码中的 `ROB`、`CtrlBlock`、`CSR` 实现

如果后续需要，我可以继续补一版《**把这份流程映射到本项目 superscalar 的实现方案**》，直接按你现在的模块名列出要改哪些接口和状态机。
