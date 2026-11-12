# MCP 工具定义延迟加载实施任务

状态：T1–T10 主要代码已实施；已执行的离线验证与尚未覆盖的组合场景按项记录在 checklist.md 和 test-review.md。T11 离线端到端已通过，全量回归记录见 test-review.md。真实 Token 基准程序已提供，服务端计数验收待执行，不能据此宣称性能目标已通过。

路径约定：生产代码均以 `src/main/java/com/acode/` 为前缀，测试代码以 `src/test/java/com/acode/` 为前缀；资源、脚本和文档使用仓库相对完整路径。标为“新建”的文件是拟新增文件。代码参考定位依据制定计划时的工作区，后续优先按方法名查找。

## 已确认决策
- 名称目录 + 显式加载；不做关键词或语义搜索。
- 默认启用，可关闭；准确配置与接口契约见 checklist。
- 同一会话保留加载集合；不做自动淘汰或持久化。
- 固定 100 工具样本首轮 MCP 增量 Token 开销减少至少 85%；加载后另报，不要求整个任务累计节省同一比例。

## 实际情况与改动依据

| 现状 | 证据位置 | 对实施的影响 |
|---|---|---|
| 启动后完整连接和注册 | `ConversationController.java:384,425`；`mcp/McpManager.java:56,67` | 在请求暴露层改造，复用连接和本地完整定义 |
| wrapper 保存完整 schema | `mcp/McpServerConnection.java:71`；`mcp/McpToolWrapper.java:28,56` | 注册中心仍保存完整 Tool，不能改为空 schema 占位 |
| 请求先过滤再发送 | `agent/Agent.java:553` 的 buildPlanAwareRequest | 延迟暴露位于 Plan / Skill / toolCeiling 之后 |
| 执行器拒绝范围外调用 | `agent/StreamingToolExecutor.java:177` | 继续用本轮实际 tools 名称冻结执行范围 |
| 每次输入重新创建 Agent | `ExchangeRunner.java:142`；`team/TeamSession.java:137` | 加载 runtime 与 Conversation 同寿命 |
| 子代理多数工具复用父实例 | `subagent/SubAgentRunner.java:59`；`team/TeamSession.java:121` | 加载入口采用无状态工具，由当前 Agent 绑定本会话 runtime |
| Team 审批包装成匿名 Tool | `team/TeamApproval.java:33` | 来源标记必须穿透包装，不能只用 instanceof |
| 估算漏掉工具定义 | `conversation/Conversation.java:192,213,263` | 增加请求固定开销，保留“估算”标识 |
| 压缩先于请求组装 | `agent/Agent.java:312`；`context/CompactExecutor.java:64,124` | 先计算快照和开销，再判断压缩，发送时重算过期快照 |
| 重连未更新注册 wrapper 元数据 | `mcp/McpServerConnection.java:79`；`mcp/McpManager.java:67` | 首版按启动定义快照，变更需重启，不附带热更新 |

## 任务

### T1 固化基线与固定工具样本
- 交付：冻结可复现的 100 个唯一注册工具定义样本及其哈希，覆盖读写执行权限、长短描述、嵌套对象、数组、枚举和必填字段；名称碰撞使用独立场景，另备 500 工具离线规模检查。保存现有全量请求样本、注册数量与计量口径，不把代理估算称为真实 Token。
- 影响文件：新建 `src/test/resources/mcp/lazy-loading-tools.json`、`mcp/McpToolFixture.java`（测试）、`docs/ch06/lazy-loading/investigation.md`、`docs/ch06/lazy-loading/benchmark.md`；按需扩展 `mcp/fakeserver/FakeMcpServer.java`（测试）。
- 依赖：无。
- 参考：`mcp/McpClient.java:72` listTools 页数上限；`mcp/fakeserver/FakeMcpServer.java:78,132`（测试）；`provider/Usage.java:7`；本次 findings。
- 完成边界：固定样本先于测量冻结，说明选样与分布，不为达到比例事后填充描述。

### T2 增加来源标记与兼容开关
- 交付：Tool 有可传递的来源元数据（建议新增 ToolOrigin，内置工具默认 BUILTIN，MCP wrapper 为 MCP）；新增布尔开关并覆盖默认、多层合并、非法值。Registry 完整保存 Tool，启禁用与加载状态互不替代。
- 影响文件：`tool/Tool.java`、新建 `tool/ToolOrigin.java`、`mcp/McpToolWrapper.java`、`config/AppConfig.java`、`config/ConfigLoader.java`、`src/main/resources/config.yaml`；`mcp/McpToolWrapperTest.java`、`config/ConfigLoaderMcpTest.java`（测试）。
- 依赖：T1。
- 参考：`config/ConfigLoader.java:27,116,200,210`；`config/AppConfig.java:143` 附近 MCP getter；`tool/ToolRegistry.java:46,61`；`mcp/McpToolWrapper.java:28`。

### T3 建立会话加载状态与代次保护
- 交付：新增 McpToolRuntime，持有已加载名称集合、generation、不可变快照及 staged prepare/commit；运行态归 Conversation 所有或由等寿命对象管理。清空会话失效、压缩保留、重复加载幂等，提交检查取消与 epoch。
- 影响文件：新建 `mcp/McpToolRuntime.java`、`mcp/McpToolRuntimeTest.java`（测试）；`conversation/Conversation.java`；按需 `conversation/ConversationContextTest.java`（测试）。
- 依赖：T2。
- 参考：`conversation/Conversation.java:116,126,157,164`；`skill/SkillRuntime.java:27,68`；`context/CompactExecutor.java:106`。
- 完成边界：不向 SessionEntry/SessionCodec 添加持久字段，历史中的旧调用不恢复 activation。

### T4 实现名称目录与显式加载入口
- 交付：新增 LoadMcpTools 本地元数据工具；目录只列准确注册名，按注册顺序生成请求级提示。验证批量名称、数量、候选权限和重复项，生成待提交加载请求与简短结果；结果不重复塞入完整 schema。
- 影响文件：新建 `mcp/LoadMcpToolsTool.java`、`mcp/McpToolCatalog.java`；新增对应测试；`mcp/McpToolRuntime.java`。
- 依赖：T3。
- 参考：`skill/LoadSkillTool.java`；`agent/Agent.java:502` 现有 staged skill load；`tool/ToolRegistry.java:46`；`mcp/McpManager.java:67` 注册冲突处理。
- 完成边界：仅从成功注册且已授权的 MCP 候选生成目录，不执行 tools/call；名称作为数据转义；不会产生残缺 function 定义。

### T5 接入请求快照与批量提交
- 交付：抽取统一的可见性计算（建议 ToolVisibilityPolicy）；在既有模式、Skill 和上限过滤后产生 MCP 候选，组装“内置工具 + 加载入口 + 已激活 MCP”；冻结 requestToolNames。执行器延用该冻结范围，加载的提交在整批结果确定后下一轮生效。
- 增加 staged 结果最终确定接缝：prepare 阶段不发布加载的最终成功事件或 PostToolUse；整批准备后按最终 Skill 的投影范围校验，在会话同步边界内检查 epoch/generation/取消并确定提交与最终结果，保持“配对工具结果在前、Skill 正文在后”的历史顺序。最终 UI 事件和调用后 Hook 在会话锁外发布，成功/失败与保存结果和 activation 一致。
- 影响文件：`agent/Agent.java`、`agent/StreamingToolExecutor.java`、`skill/SkillRuntime.java`（最终范围投影与 staged 提交接缝）、新建 `tool/ToolVisibilityPolicy.java`；新建 `agent/AgentMcpLoadingTest.java`，扩展 `agent/StreamingToolExecutorTest.java`、`agent/AgentPlanModeTest.java`、`skill/SkillEndToEndTest.java`（测试）。
- 依赖：T4。
- 参考：`agent/Agent.java:499,502,511,553,585,597`；`agent/StreamingToolExecutor.java:100,177,183,231`（runCall 当前提前发布结果）；`skill/SkillEndToEndTest.java:91`（测试）。
- 完成边界：同批加载与未激活调用仍拒绝后者；LoadSkill 与加载同时出现时，按最终 Skill 范围重新校验待提交请求，并使结果与提交一致；取消、clear 和代次变化不会迟到写入。

### T6 兼容 Skill 范围与子代理隔离
- 交付：加载入口按合法 MCP 候选派生，旧 Skill/Agent 只允许业务工具名称时无需补列加载入口；显式禁用加载入口的限制沿父子链传播。子代理/Fork 建立独立空 runtime，复用无状态加载工具，不继承父可变集合。
- 影响文件：`skill/SkillRuntime.java`、`subagent/ToolFilter.java`、`subagent/SubAgentRunner.java`、`subagent/SkillForkAdapter.java`（必要时）、`tool/ToolVisibilityPolicy.java`；`skill/SkillRuntimeTest.java`、`skill/SkillEndToEndTest.java`、`subagent/ToolFilterTest.java`、`subagent/SubAgentAdaptersTest.java`、`subagent/SubAgentBoundaryTest.java`、`subagent/AgentToolIntegrationTest.java`（测试）。
- 依赖：T5。
- 参考：`SkillRuntime.java:43,79,101`；`ToolFilter.java:9`；`SubAgentRunner.java:49,54,59`；`ConversationController.java:243`。
- 完成边界：父候选上限基于合法工具范围，不基于已激活集合；子任务可自行加载父尚未加载但允许的工具。

### T7 接入 Team 与来源装饰器
- 交付：审批包装保留来源元数据；队员会话持有独立 runtime，每次唤醒复用；加载入口不能突破 coordinator 固定上限、团队审批或父级限制。恢复 transcript 后从空激活集合开始。
- 影响文件：`team/TeamApproval.java`、`team/TeamSession.java`、`team/TeammateRuntime.java`（必要时）、`tool/ToolVisibilityPolicy.java`；`team/TeamSessionTest.java`、`TeamIntegrationTest.java`（测试）。
- 依赖：T6。
- 参考：`TeamApproval.java:33` guard；`TeamSession.java:101,113,121,137,212`；`TeammateRuntime.java:54`；`team/TeamSessionTest.java:113,130,153`（测试）。

### T8 将工具开销纳入上下文预算
- 交付：新增统一请求开销估算器，计算本轮名称目录、加载入口、已发送 schema 及相关提示；Conversation 通过动态供应器读取当前范围，供页脚与压缩判断使用，无需另存易过期的固定快照。手动、恢复时的压缩同样重算。压后预测保留固定开销，摘要请求仍不携带业务工具。
- 影响文件：新建 `context/RequestOverheadEstimator.java`；`conversation/Conversation.java`、`context/ContextManager.java`、`context/CompactExecutor.java`、`agent/Agent.java`、`ConversationController.java`；`conversation/ConversationContextTest.java`、`context/CompactExecutorTest.java`、`context/AutoCompactAgentTest.java`、`context/ForceCompactAgentTest.java`（测试）。
- 依赖：T5、T7。
- 参考：`Conversation.java:192,213,263`；`Agent.java:312,553`；`CompactExecutor.java:64,95,124`；`ConversationController.java:415,490,522,649`。
- 完成边界：避免目录在历史和固定开销中重复计数；内置 schema 也要计入；不能只增加 UI 数字而漏掉压缩判定。沿用估算口径并明确其不是精确 Token。

### T9 验证双协议载荷并实现基准
- 交付：用本地 HTTP mock 检查真实 Provider 序列化载荷；实现固定 fixture 的控制/全量/延迟计量程序，输出样本哈希、模型、协议、原始 usage、缓存归一化方式、请求字节量、首轮比例与加载后数据。
- 影响文件：`provider/ChatRequest.java`、`provider/openai/OpenAiProvider.java`（显式启用流式 usage）、`provider/openai/OpenAiProviderTest.java`、新建 `mcp/McpProviderPayloadTest.java`、`mcp/ProviderPayloadCapture.java`（测试）；新建 `mcp/McpToolLoadingBenchmark.java`（测试辅助）、`scripts/benchmark-mcp-loading.ps1`；`docs/ch06/lazy-loading/benchmark.md`。
- 依赖：T1、T8。
- 参考：`ToolSchemaConverter.java:18`；`AnthropicProvider.java:128`；`OpenAiProvider.java:167`；两协议现有 ProviderTest；`Usage.java:7`、两协议 SseParser 的 usage 解析；`ExchangeRunner.java:232`。
- 完成边界：功能测试离线可运行；真实 Token 模式显式启动，使用指定模型服务计数，缺少真实计数时报告待验而非达标。缓存命中只影响计量归一化，不算额外节省。

### T10 接入主流程
- 交付：配置传入主对话、子代理、Skill Fork 和 Team；注册、装配、clear/resume/compact 与重建 Agent 均使用正确 runtime；旧关闭模式返回全量行为；更新面向用户的说明。
- 影响文件：`ConversationController.java`、`ExchangeRunner.java`、`subagent/SubAgentRunner.java`、`team/TeamSession.java`、`src/main/resources/config.yaml`、`README.md`、`docs/ch06/spec.md`、`docs/ch06/tasks.md`、`docs/ch06/checklist.md`（仅加演进链接，保留原历史）；`McpWiringTest.java`、`ExchangeRunnerTest.java`、`SessionLifecycleTest.java`、`SessionResumeTest.java`（测试）。
- 依赖：T9。
- 参考：`ConversationController.java:158,252,303,384,425,490,702,824`；`ExchangeRunner.java:127`；`McpWiringTest.java:38`；`SessionLifecycleTest.java:141`。
- 完成边界：更新“首轮存在 srv_echo”旧断言为默认延迟与关闭全量两组；文档区分已实现功能与待测性能，不提前宣传 85%。

### T11 端到端验证
- 交付：用脚本模型 + 本地 stdio/HTTP 假 MCP 验证“目录 → 加载 → 下一请求出现 schema → 实际调用 → 下一次用户输入仍可用”；串行执行定向回归、全量测试和打包，再执行显式真实 Token 基准并记录结果。
- 影响文件：新建 `mcp/McpLazyLoadingEndToEndTest.java`；`mcp/McpEndToEndTest.java`、`mcp/fakeserver/FakeMcpServer.java`（测试）；新建 `docs/ch06/lazy-loading/test-review.md`；更新 `docs/ch06/lazy-loading/benchmark.md`、`docs/ch06/lazy-loading/checklist.md`。
- 依赖：T10。
- 参考：`mcp/McpEndToEndTest.java:76,90,136`；`docs/ch06/lazy-loading/checklist.md`；`provider/FakeProvider.java`（测试）；`pom.xml` Java 21 与 Surefire 配置。
- 完成边界：普通发现轮计入原 maxIterations；最后一轮不新增例外执行路径。先通过离线边界测试，再测真实性能。无凭据或不支持可信计数时性能项保持未勾选，功能通过不等于指标通过。

## 统一实施约束
- 首次连接、tools/list、注册与断线重连路径保持本地完整定义语义。目录基于注册成功工具，不直接枚举连接缓存。
- 不把名称占位作为可调用 function 发给模型；完整 schema 只通过 request.tools 暴露，加载结果只报告名称与状态。
- 元工具自动纳入仅为支持已允许的 MCP 候选。显式 disable/disallowedTools 禁止加载入口时，不展示加载入口或目录；已加载且仍合法的 MCP 可继续发送，未加载工具保持隐藏。父级显式禁止必须传到子级。
- 不增加自动连接恢复、元数据刷新或重命名规则。已有冲突和失败告警继续生效；远端 schema 改变需重启。
- 后续实施测试不访问用户数据库；原 root 文档快照和其他任务改动保留。
