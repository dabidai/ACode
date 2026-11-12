# 当前实现与实施依据

调查日期：2026-10-11。依据本地源码，未访问用户数据库。

原实现启动时通过 McpClient.tools/list 发现完整元数据，McpServerConnection 缓存 wrapper，McpManager 注册完整 Tool。Agent 每轮经 Plan、Skill 和父范围过滤后全量提供 schema；两个 Provider 都发送名称、描述和参数定义。

本次复用完整本地缓存，在 ToolVisibilityPolicy 区分合法候选与实际暴露定义。ToolOrigin 穿透 TeamApproval 装饰器。Conversation 持有 McpToolRuntime；LoadMcpToolsTool 无会话字段，仅生成待提交请求，子任务复用这个无状态入口不会共享父 activation。

Agent 在批末投影最终 Skill 范围、校验代次与取消，并提交加载结果。StreamingToolExecutor 延迟发布 staged 调用的最终 UI 事件和 PostToolUse，避免 prepare 成功提前对外宣称加载完成。本批执行仍使用请求开始时冻结的工具范围。

会话压缩保留 loadedNames，但使待提交准备失效；clear 清空集合；新建子会话、恢复进程或队员 transcript 使用独立空集合。配置开关与显式发现禁令传入子任务。

原 Conversation 估算只包含消息。现加入动态请求开销供应器，压缩判断时重新计算工具及目录；CompactExecutor 现有“总占用减历史”的压后预测因此保留这部分固定开销。估算仍使用字符启发式，不是模型 tokenizer。

限制：启动连接方式不变；重连沿用启动注册定义，工具元数据变化需重启；同一会话不自动淘汰已加载定义。原根文档及先前调查保存在 `.planning/mcp-lazy-loading/`。
