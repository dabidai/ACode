# dsh-TUI / DSH 上下文管理设计精选

来源：dsh-TUI（`@deepseek-harness-tui/dsh-tui` v0.11.1）源码 + 上游 [deepseek-harness](https://github.com/deepseek-ai/deepseek-harness) master 分支源码研究（2026-09-28）。上游路径为仓库内相对路径。

核心架构判断：**上下文管理分两层**——域层（DSH core）拥有上下文本身（组装、压缩、持久化），呈现层（dsh-TUI）只做感知、呈现、触发；呈现层不重实现域服务，只经服务缝隙调用。以下按"值得抄的设计决策"组织。

## 1. 双轨用量账本（估算 + 真实）

TUI 同时维护两套账，互为补充：

- **估算账**：按内容类型分五段（system / prompt / assistant / thinking / tools）累加 token，用"字符数 ÷ 4"启发式。价值是**分段可视化**——能画出一行里哪类内容占多少，而不是只有一个总数。
- **真实账**：从最近一次请求的 usage 事件取数，是警告与判定的依据。

关键口径细节：真实账的分子是 **input + cacheRead + cacheWrite**，不是 input 单独——resume 的会话会以全尺寸回放缓存写，只看 input 会严重低估占用。上游 tokenMeter 同口径（"Prompt-side pressure: input plus cache traffic, no output"），并做两件事防漂移：

- **sanity check**：usage 采样只有在 `usageTokens >= 估算锚点` 时才可信，否则回退估算值；
- **替换语义**：每个 turn/step 的 usage 用 `addReplacing`（先减旧样本再加新），重渲染的旧样本不会重复计数。

## 2. 上下文条的信息设计

- **段内无文字，颜色即信号**：五个已用段只涂色（早期版本里塞过 `s`/`p`/`t` 字母，社区反馈是噪音——窄段里字母根本放不下）。明细交给 hover：悬停整条才在 footer 展开逐段 token 数。
- **列宽用最大余数法分配**，且保证每个非零段至少 1 列（`allocateBarColumns`）。
- **读数有降级阶梯**：`13k/64k 19.5%` → 空间不够时只显示 `19.5%`，右对齐，逐级尝试放得下的最长形式。
- **压力阈值全局共享一套**：≥80% 琥珀、≥95% 红，条、mini gauge、hover 读数三处引用同一函数，不会出现两处变色不一致。
- token 缩写 `988 / 3.4k / 12k / 1.0M` 一条 ladder 管到底。

## 3. 低上下文警告：一次、诚实、可重武装

- 剩余空间 < **20k token**（固定缓冲）才警告，弹一次 8 秒通知后**锁存**（`warning.value`），压缩完成后重置锁存重新武装——不会每轮对话重复骚扰。
- 报剩余百分比而不是"已用百分比"——用户此刻关心的是还剩多少。

## 4. 自动压缩的决策（上游 compaction-basic）

决策不在 agent loop 也不在 host，就在压缩插件里（`config.auto` 默认 true），两个触发点：

- **压力触发**：挂在 `agent/pre-step` waterfall 上，每步请求之前检查——**只在步与步之间，绝不 mid-stream**。
- **溢出恢复**：请求报 `CONTEXT_WINDOW_EXCEEDED` 时压缩后返回 `{ kind: 'retry' }`（默认重试 1 次）；任何一次成功响应就重置重试计数。

**阈值公式**（常数可复用）：

```
thresholdTokens = floor(min(窗口 × 0.8, 窗口 − 预留输出maxTokens − 65536))
保留尾部         = floor((窗口 − 预留输出) × 0.16)   或显式绝对值（必须 < threshold）
```

- 输出预留也算进窗口占用——压缩给"下一轮还要生成的输出"留了真实空间。
- 测量优先取 provider usage（sanity check 通过时），否则估算。
- **先剪枝再压缩**：挂了 tool-result-pruner 就先剪超长工具结果再重测，可能因此免掉一次完整压缩。
- **没有迟滞/去抖**，用"压缩后复检循环"（默认再压一轮，仍超阈值才报错）兜底。
- 每模型可覆盖（`modelPolicies`），摘要模型也可单独指定。

**区间选择**：从尾部向前累积 token 直到保留预算满足，然后**逐节点回退直到边界不把 tool-call/result 对切开**（tool-pairing balance）——压缩切面永远落在工具调用对之外；system prompt 节点永不被压缩。

## 5. 摘要算法：逐字重放 + 固定结构 + shrink check

- **摘要是逐字重放被压缩区间**（system head + 区间内全部 surface 消息），不是再造一份速记；工具 schema 复用上次请求的——让这次摘要调用成为对话的真实前缀、**复用 provider KV cache**，"只有尾部指令和输出不命中缓存"。
- **摘要指令是固定文本**，要求恰好九段：主请求与意图 / 关键技术概念 / 文件与代码 / 错误与修复 / 问题求解 / 待办任务 / 当前工作 / 下一步 / 关键上下文。三条硬规则：文件路径、命令、标识符**逐字保留**；旧的 `<compacted-summary>` 块**合并进新摘要**而不是原样前传（防嵌套膨胀）；输出中不得提及压缩过程本身。
- 输出用 `<compacted-summary>` 标签包裹 + 一段"对话检查点"框架词（告诉模型把摘要当已确立背景继续，不要复述）；解析器容错——没打标签就回退原始文本，未闭合就 throw 进重试。
- **shrink check：摘要必须严格小于被压缩区间的定价 token**，否则视为失败重试。防止"压缩反而变大"的退化。
- 失败恢复走 `compaction/summary-error` waterfall，重试前先跑一轮恢复钩子。

## 6. 压缩是一个带持久锁的事务

管线（`compactSurfaceRegion`）：校验（tool-pair 平衡、无未闭合压缩）→ append `compaction/start`（**持久化的锁标记**，"摘要在锁让位之前已经落盘"）→ 准备并快照重放输入（中途 surface 变了就 SurfaceError）→ 摘要 → 稳定性复检 → 提交（`compaction/summary` 日志事件 + 带 `compact-checkpoint` source 的 `user/message`，`surfaceOp: replace` 盖掉旧区间）→ `compaction/end`。

失败纪律：任何一步失败**恰好补一次** `compaction/end`（带 error 链）；若补 end 本身也抛，就故意留一个未匹配的 start——它是可检测的锁残留信号。

UI 侧（dsh-TUI `/compact`）的事务细节：

- 工作中拒绝压缩；执行前过扩展决策门（可否决）。
- **状态行替代 toast**：实测压缩中位 ~25s、p90 ~70s，4 秒 toast 撑不住——长操作要有持久可见的进度行。
- **切会话/fork 前必须 settle**：abort + 最多等 3 秒；用户主动取消（Esc）与所有权失效（切换）走不同消息路径，不误报错误。
- handler 绑定当前会话绑定：残留的旧 handler 调用直接返回错误，绝不把别的会话卷进来。

## 7. 压缩的可见性与账本复位（TUI 侧的两个精巧点）

- **自动压缩也可见**：宿主发起的自动压缩不经过 TUI，但 TUI 监听 `compaction/start|end` 事件对补画状态行——手动与自动在 UI 上无差别。
- **replay 时不画**：进程在 start 和 end 之间被杀会留下孤立的 start，重放时画出来就是一条永远不会消失的僵尸状态行。重放只投影已结算的历史。
- **checkpoint 落地立即重置账本**（整个系统唯一一处乐观更新）：surface replace 丢弃了全部压缩前历史，此刻不等下一次 usage 事件——否则状态条会显示几秒钟已不存在的占用。重置规则：保留 system 段、prompt 设为摘要估算、其余清零、重置警告锁存。

## 8. 持久化：append-only + shadow，永不截断日志

- **日志只追加**；回溯/压缩的 `surfaceOp: replace` 是把替换节点 splice 进 surface 视图，**旧节点被遮蔽（shadow）而非删除**——原始历史永远可重放、可审计、可恢复。不变量：节点 0 是 system prompt、只能被 system/message 原地重写；tool/result 替换只许改内容。
- **只有 5 类事件是 surface-eligible**（system/developer/user/assistant 消息 + tool/result），其余 54 种全是 trace/replay 数据。"模型可见面"和"审计日志"在类型层面就分开。
- **JSONL + zstd**：header 一帧 + 每个 append batch 一帧，每帧带 checksum；路径按 `项目slug/session-id` 编码，session id 用注入式编码防路径穿越。
- **持久性纪律**：temp（`wx`）→ sync → **无覆盖发布**（POSIX `link()` / Win32 助手）→ fsync 目录；每 batch fsync 后才 resolved。文档明确："resolved 的 append 只是可见，只有 resolved 的 flush 才保证崩溃后存活。"
- **崩溃恢复**：撕裂的尾帧只贡献其中完整记录；不完整尾字节缓冲、下次写之前截断并持久重写；完整帧校验失败报 CorruptionError；seq 严格连续（`assertContiguous`）。
- **fork = 前缀复制进新会话** + 合成 `session/end-seed` 标记 + 用 `forked` 理由关闭未闭合 turn——父日志原封不动，resume 靠 end-seed 锚定继承切点。

## 9. 可直接落地的清单

1. 用量感知双轨：分段估算账（可视化）+ usage 真实账（判定），分子 input+cacheRead+cacheWrite。
2. 压缩阈值公式 `min(W×0.8, W−reserved−65536)`、保留尾 16%、输出预留计入占用——常数拿来即用。
3. 压缩边界回退到 tool-call/result 对之外；先剪枝（超长工具结果头尾保留+占位符）再决定是否压缩。
4. 摘要：固定九段指令、逐字重放输入、复用工具 schema 的 KV 前缀、shrink check、`<compacted-summary>` 标签 + 检查点框架词。
5. 压缩事务：`start`/`end` 事件对作为持久锁；失败恰好补一次 end；UI 切会话前 settle。
6. UI：状态行替代 toast；自动压缩靠事件对补可见性；重放忽略孤立 start；checkpoint 落地立即复位账本（唯一乐观点）。
7. 低上下文警告一次性锁存 + 压缩后重武装；上下文条无字着色 + hover 明细 + 80/95 共享阈值。
8. 持久化：append-only + shadow replace，永不截断；只有 surface 事件进模型视图；fsync/无覆盖发布/撕裂恢复三件套。
