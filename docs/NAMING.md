# Scala/Chisel 命名与排版规范

自有 RTL 采用 BOOM 风格：硬件用 `snake_case`，类型用 `PascalCase`，
Scala 配置和生成辅助函数用 `lowerCamelCase`。这三个层次有意区分，
不把整个 Scala 文件中的标识符统一转换成一种大小写。

## 基本规则

| 对象 | 规则 | 示例 |
| --- | --- | --- |
| Module、Bundle、trait、case class、类型对象 | PascalCase | `MicroOp`、`IssueQueueIO`、`FtqPtr`、`MicroBTBParams` |
| 硬件端口、Bundle 字段、Wire、Reg、硬件表达式 | snake_case | `ftq_ptr`、`is_rvc`、`pred_taken`、`free_entries` |
| 返回硬件状态的属性式 accessor | snake_case | `def is_br: Bool`、`def is_empty: Bool` |
| 流水级硬件信号 | 阶段前缀 + snake_case | `s1_valid`、`s2_req`、`s1_update_meta` |
| 模块实例 | 小写语义名，多词用下划线 | `bpu`、`int_iq`、`load_unit` |
| Scala 配置参数、派生位宽、集合大小 | lowerCamelCase | `fetchWidth`、`numEntries`、`tagSz`、`nWays` |
| 生成/变换辅助方法 | lowerCamelCase | `bankAlign`、`extractTakenInfo`、`toIfuBundle` |
| 既有 ISA、FU、解码编码常量 | 保留 UPPER_SNAKE_CASE | `B_NE`、`FC_SZ`、`IQ_SZ` |
| FSM 状态编码与当前状态 | `s_<state>` 与 `state` | `s_idle`、`s_walk`、`state` |

按语义和返回值区分硬件与 Scala；不能只看 `val`、`def` 或 RHS 是否含有 `Wire`。
例如 `val nWays = params.nWays` 是 Scala 整数，而 `val hit_way = PriorityEncoder(hits)`
是硬件。`val tag_mask = ... .U` 是硬件位常量，应使用信号风格。
`def is_br = br_type.isOneOf(...)` 表示硬件属性，也使用信号风格。

保留 Chisel/Rocket Chip 等外部接口要求的名字，包括继承的参数、方法和 Bundle
字段；不要为大小写重写外部 API。现有模块类型 `BPU`、`FTQ`、`IFU`、`ROB`
及常见类型后缀 `IO`、`BTB` 保留缩写，指针类型沿用 `RobPtr`、`FtqPtr` 模式。
硬件信号中的缩写全部小写：`is_rvc`、`init_pc`、`invalidate_ubtb`。

## 排版与可读性

排版按逻辑职责分组，帮助读者顺着数据和控制流阅读。

- 使用 2 空格缩进，不使用 Tab；删除行尾空白。
- `package`、imports、类型定义之间各留一个空行；不同类型定义之间也留一个空行。
- IO 按指令信息、预测信息、控制、结果、调试等实际职责分组，组间留一个空行。
  同组字段保持紧凑，不给每个字段单独加空行。
- 模块内部按状态声明、候选生成、选择、结果构造、状态更新、断言等职责分组。
  不同职责间留一个空行；同一计算的中间值和使用它的表达式放在一起。
- `map` / `for` / `when` 内部同样按逻辑分组。局部辅助值计算完之后，
  与后续独立计算或最终返回表达式之间留一个空行。
- 单行以 100 字符为目标。复杂 `Mux`、嵌套调用和长参数列表换行，
  多行调用的参数逐行排列，右括号单独一行；布尔表达式在操作符后换行。
  不为凑行宽而修改硬件表达式或引入额外信号。
  多行表达式内部不插入空行，尤其是操作符与下一行操作数之间；Scala 的空行可能影响语句分隔。
- `=`、`:=` 两侧保留单空格。新代码不依赖大段空格做列对齐，避免改名后对齐漂移。
- 较长逻辑块可用简短注释说明职责、约束或优先级。注释放在对应块上方，
  与上一块留一个空行；避免给每次赋值重复解释，或用多行装饰分隔符占据屏幕。
- 连续空行通常不超过一个。只做排版时保留声明、连接和赋值的原有顺序，
  尤其不能移动同一信号的多次连接、`when` 分支或有副作用的 Scala 构造。

参考 [JalPredictionChecker.scala](../src/main/scala/superscalar/frontend/JalPredictionChecker.scala)
中的 IO 分组、候选计算和输出修正排版。该约定适用于后续新增或修改的自有 Scala/Chisel
代码；第三方子模块保留各自风格。仓库尚未接入统一 formatter，批量格式化应独立于功能修改。

## 流水级和握手

阶段编号沿用模块现有时序定义，改名不能调整编号。保持 `s1_`、`s2_` 这样的
前缀；不混用 `s1Valid`、`stage1Valid`。如果现有设计确实区分取指阶段 `fN_`
与内部阶段 `sN_`，应保留这种区别。事务序号不能伪装成流水级编号。

```scala
case class IssueParams(issueWidth: Int, numEntries: Int)

class ExampleIssueIO(params: IssueParams)(implicit p: Parameters) extends SSBundle {
  val dis_uops = Vec(params.issueWidth, Flipped(Decoupled(new MicroOp)))
  val iss_uops = Vec(params.issueWidth, Decoupled(new MicroOp))
  val free_entries = Output(UInt(log2Ceil(params.numEntries + 1).W))
}

// Hardware, even when expressed without Wire/Reg on the right-hand side.
val s1_valid = RegInit(false.B)
val s1_fire = s1_valid && s1_ready
val s1_kill = redirect.valid && s1_rob_ptr.needFlush(redirect)
```

该片段仅展示命名，不规定本工程的 IssueQueue 接口类型。
`valid` 表示请求/结果存在，`ready` 表示可以接受，`fire` 表示本拍实际传输。
不能把 `valid`、`enable`、`advance` 单纯改名为 `fire`；只有协议中真实的传输
条件才能这样命名。对于 Decoupled 接口，优先直接使用 `.valid`、`.ready`、`.fire`。
`flush`、`kill`、`cancel` 的语义也应依据实际作用范围保留。

寄存器优先按所保存的阶段和含义命名，如 `s1_pc`、`head_ptr`，不一律添加
`_reg`。确实显式建模当前值与下一值时，可使用 `state` / `next_state`，
不要在同一个模块中混用 `stateNext`、`state_d`、`nextState`。

## 接口名称表达内容

优先使用 `req`、`resp`、`update`、`commit`、`dis_uops`、`iss_uops`、`fu_types`
等能说明内容的名称，避免 `FromDispatch`、`FromDataPath`、`ToXXX` 这种只说明
来源或去向的命名。对于确实聚合多种通道的接口，可用 `from_ftq`、`to_ifu`，
但内部字段仍按事务含义命名；改名不拆分或重构通道。

例如，当前 IssueQueue 的 `FromDataPath` 实际承载 FU 类型掩码，应命名为
`fu_types`；`FromWriteBack` 承载完整 EXU 结果，可以命名为 `wb_results`。
不能只为了模仿 BOOM，把包含数据的通道改名成暗示只有 tag 的通道。

## 指针、地址和有效性

- `*_ptr`：包含回绕/代际信息的完整队列指针，如 `rob_ptr`、`ftq_ptr`、`ldq_ptr`、`stq_ptr`。
- `*_idx`：表项索引、槽位或编号，如 `cfi_idx`、`set_idx`。改名不能去掉指针的 flag。
- `*_mask`：集合或位掩码；`*_oh`：具有 one-hot 合约的编码。不能把一般位向量叫 one-hot。
- `is_*` / `has_*` / `need_*` / `can_*`：分别描述分类、持有、需求和能力，避免机械替换。
- `*_target`：跳转目标；`next_pc`：下一执行/预测地址；`fall_through_pc`：顺序后继地址。
  它们可能相等，也可能不同，改名不能混合这些含义。
- `rvc_mask` 与 `rvc_known_mask` 分别表示长度值和长度是否已知，不能合并。

队列缩写统一使用 `rob`、`ftq`、`ldq`、`stq`；保留既有 `pdst`、`prs1`、
`prs2`、`prs3`、`uop`、`req`、`resp`、`wb`、`cfi`、`ghr`。这些与 BOOM
接近的名字无需扩写。`sq_idx` 等历史字段如果实际存的是完整指针，
应核对生产者/消费者后改为 `stq_ptr`，而不是只做大小写替换。

## 文件、外部名称和迁移

新增文件优先与主要公开类型同名，保留已有 package 路径。旧文件名的调整应
使用独立的改名清单，并同步构建脚本与测试入口，避免夹在功能修复中。

纯命名提交保留类型、位宽、连线、寄存器初值、流水级数、握手条件和更新优先级。
不顺带修复 BTB 更新逻辑，也不顺带改变 fast wakeup、flush 或队列协议。
旧名到新名的对照及保留接口见 [迁移记录](NAMING-MIGRATION.md)；新代码直接遵守本规范。

Chisel 标识符变化可能改变生成 RTL 的端口名、层次名和寄存器名。迁移时同步：

1. 自有 RTL 的生产者和消费者、Scala 测试及独立 SV/C++ testbench。
2. 解析生成信号的性能脚本、波形配置、ILA/Tcl 层次匹配。
3. 按名称识别 RAM 的 collateral/宏映射与生成脚本。

模块名称、SRAM 宏名、Difftest DPI、外部 Bundle、CLI/JSON/CSV/perf 日志字段
属于需单独检查的契约。不要对字符串做全仓库替换；每次判断它是内部标识符、
生成名称引用还是外部格式。保留第三方子模块和历史 `build/` 结果。
编译通过不足以证明生成名称消费者仍能工作。

## BOOM 参考

本规范参考本地 BOOM v3（审阅时 HEAD `d2a64f7c`）：

- [predictor.scala](../generators/chipyard/generators/boom/src/main/scala/v3/ifu/bpd/predictor.scala)：`is_br`、`predicted_pc`、`s1_valid`。
- [btb.scala](../generators/chipyard/generators/boom/src/main/scala/v3/ifu/bpd/btb.scala)：`nSets`、`nWays` 与 `s1_req_rbtb` 的区分。
- [issue-unit.scala](../generators/chipyard/generators/boom/src/main/scala/v3/exu/issue-units/issue-unit.scala)：`IssueParams`、`dis_uops`、`fu_types`。
- [micro-op.scala](../generators/chipyard/generators/boom/src/main/scala/v3/common/micro-op.scala)：`is_rvc`、`fu_code`、`pdst`、`prs1`。

BOOM 自身存在历史例外。本工程以上面的明确规则为准，无需复制这些例外。
