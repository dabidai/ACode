package com.acode;

import com.acode.agent.Agent;
import com.acode.agent.AgentEvent;
import com.acode.agent.AgentEvent.ChoiceRequestEvent;
import com.acode.agent.AgentEvent.ConfirmationRequestEvent;
import com.acode.agent.AgentEvent.ErrorEvent;
import com.acode.agent.AgentEvent.LoopComplete;
import com.acode.agent.AgentEvent.Notice;
import com.acode.agent.AgentEvent.RetryEvent;
import com.acode.agent.AgentEvent.StreamText;
import com.acode.agent.AgentEvent.ToolResultEvent;
import com.acode.agent.AgentEvent.ToolUseEvent;
import com.acode.agent.AgentEvent.TurnComplete;
import com.acode.agent.AgentEvent.UsageEvent;
import com.acode.agent.EventConfirmationGate;
import com.acode.config.AppConfig;
import com.acode.config.ConfigValidator;
import com.acode.context.ContextManager;
import com.acode.conversation.Conversation;
import com.acode.memory.MemoryManager;
import com.acode.permission.PermissionChecker;
import com.acode.permission.PermissionResponse;
import com.acode.provider.ChatMessage;
import com.acode.provider.ChatProvider;
import com.acode.provider.ProviderException;
import com.acode.provider.ToolResultBlock;
import com.acode.provider.ToolUseBlock;
import com.acode.provider.Usage;
import com.acode.tool.ToolContext;
import com.acode.tool.ToolRegistry;
import com.acode.tool.ToolResult;
import com.acode.ui.LiveRegionRenderer;
import com.acode.ui.OutputPane;
import com.acode.ui.RenderContext;
import com.acode.ui.StreamPrinter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;

/** 单轮 exchange 的执行：追加用户消息 → 建 Agent → 事件轮询分发 → 收尾。 */
public class ExchangeRunner {
    private com.acode.hook.HookEngine hookEngine;
    void setHookEngine(com.acode.hook.HookEngine engine) { this.hookEngine = engine; }
    private com.acode.skill.SkillRuntime skillRuntime;
    void setSkillRuntime(com.acode.skill.SkillRuntime runtime) { this.skillRuntime = runtime; }
    private java.util.function.Consumer<Agent> agentConfigurer = agent -> {};
    void setAgentConfigurer(java.util.function.Consumer<Agent> configurer) { agentConfigurer = configurer; }

    private static final Logger log = LoggerFactory.getLogger(ExchangeRunner.class);

    private final ChatProvider provider;
    private final AppConfig config;
    private final Conversation conversation;
    private final ToolRegistry toolRegistry;
    private final OutputPane output;
    private final RenderContext renderContext;
    private final Function<ConfirmationRequestEvent, PermissionResponse> confirmAnswerer;
    private final Function<ChoiceRequestEvent, String> choiceAnswerer;
    private final Path projectRoot;
    private Supplier<Path> workingDirectory;
    void setWorkingDirectory(Supplier<Path> supplier) { workingDirectory = supplier; }
    private final Supplier<PermissionChecker> permissionCheckerSupplier;

    /** 上下文管理门面（T8 装配注入）：大结果落盘 + 自动/紧急压缩随 Agent 每轮生效；null 则跳过 */
    private ContextManager contextManager;

    /** 一次性轮次提醒（恢复会话后首轮用）：本次 exchange 首轮注入后即清，不进历史、不落盘 */
    private ChatMessage pendingReminder;

    /** 记忆装配门面（T9 装配注入）：随 Agent 每轮自然结束触发一次异步提取；null 则跳过 */
    private MemoryManager memoryManager;

    public ExchangeRunner(ChatProvider provider, AppConfig config, Conversation conversation,
                          ToolRegistry toolRegistry, OutputPane output, RenderContext renderContext,
                          Function<ConfirmationRequestEvent, PermissionResponse> confirmAnswerer,
                          Function<ChoiceRequestEvent, String> choiceAnswerer,
                          Path projectRoot, Supplier<PermissionChecker> permissionCheckerSupplier) {
        this.provider = provider;
        this.config = config;
        this.conversation = conversation;
        this.toolRegistry = toolRegistry;
        this.output = output;
        this.renderContext = renderContext;
        this.confirmAnswerer = confirmAnswerer;
        this.choiceAnswerer = choiceAnswerer;
        this.projectRoot = projectRoot;
        this.permissionCheckerSupplier = permissionCheckerSupplier;
    }

    /** 注入上下文管理门面（会话装配时一次调用；测试可缺省）。 */
    void setContextManager(ContextManager contextManager) {
        this.contextManager = contextManager;
    }

    /** 挂一条一次性轮次提醒（恢复会话后首轮注入；下一次 run 用掉即清）。 */
    void setPendingReminder(ChatMessage reminder) {
        this.pendingReminder = reminder;
    }

    /** 注入记忆装配门面（会话装配时一次调用；测试可缺省）。 */
    void setMemoryManager(MemoryManager memoryManager) {
        this.memoryManager = memoryManager;
    }

    /**
     * 单次输入触发 Agent 循环：追加 user 消息 → new Agent(...).run() 在虚拟线程跑 ReAct 循环 →
     * 主线程订阅事件队列逐条渲染（流式文本 / 工具卡片 / 轮次收尾 / 重试 / 错误 / 循环结束提示）。
     * ctrlC 注入中断源（真实终端为 Ctrl+C）；repaint 为保留参数（渲染已全部经活跃区完成）。
     * 返回本次 exchange 计划交付的落盘路径（非计划交付返回 null），供上层记为会话内状态。
     */
    Path run(String input, BooleanSupplier ctrlC, Runnable repaint, boolean planMode) {
        return runPrepared(() -> input, ctrlC, repaint, planMode);
    }

    Path runPrepared(Supplier<String> prepareInput, BooleanSupplier ctrlC, Runnable repaint, boolean planMode) {
        String input;
        synchronized (conversation) {
            input = prepareInput.get();
            if (input == null) return null;
            conversation.nextEpoch();
            conversation.addMessage(ChatMessage.of(ChatMessage.Role.USER, input));
        }
        output.append("● " + input + "\n");
        LiveRegionRenderer live = renderContext.liveRenderer();
        if (live instanceof com.acode.ui.ScreenRenderer screen) screen.bottom();
        Writer writer = renderContext.screenWriter();
        live.commitRegion(); // 上一轮活跃区已留在屏上作历史，本轮菜单重绘状态归零
        live.appendCommitted(writer, "● " + input);

        Agent agent = new Agent(provider, conversation, toolRegistry,
                new ToolContext(workingDirectory == null ? projectRoot : workingDirectory.get()), maxIterations(), contextManager);
        agent.setPlanMode(planMode);
        conversation.mcpTools().setEnabled(config.isMcpLazyLoading());
        agent.setSkillRuntime(skillRuntime);
        agent.setHookEngine(hookEngine, input);
        agent.setConfirmationGate(new EventConfirmationGate());
        agent.setPermissionChecker(permissionCheckerSupplier.get());
        agent.setOneShotReminder(pendingReminder);
        agent.setMemoryManager(memoryManager);
        agentConfigurer.accept(agent);
        pendingReminder = null; // 只用一次：恢复后的第二轮不再注入
        BlockingQueue<AgentEvent> events = agent.run();

        StreamPrinter printer = new StreamPrinter(output, live, writer, config.isTeeEnabled());
        List<ToolResult> turnResults = new ArrayList<>();
        List<Long> elapsedList = new ArrayList<>();
        Usage lastUsage = null;
        Path deliveredPlan = null;
        while (true) {
            if (ctrlC.getAsBoolean()) {
                agent.cancel();
                printer.finishTurn(); // 半截 footer 先转正进回滚，中断提示再追加
                output.appendLine("（已请求中断，等待当前工具结束…）");
                live.appendCommitted(writer, "（已请求中断，等待当前工具结束…）");
                awaitLoopEnd(agent);
                output.appendLine("（已中断）");
                live.appendCommitted(writer, "（已中断）");
                break;
            }
            AgentEvent event = pollEvent(events);
            if (event == null) {
                if (!agent.isRunning() && events.isEmpty()) {
                    break; // 取消等无 LoopComplete 收尾：循环线程结束且事件耗尽即结束
                }
                continue;
            }
            if (event instanceof LoopComplete) {
                if (lastUsage != null) {
                    printUsageFootnote(lastUsage, live, writer);
                    lastUsage = null;
                }
                printer.updateToolCalls(turnResults, elapsedList);
                printer.finishTurn();
                deliveredPlan = completeLoop(agent, live, writer);
                break;
            } else if (event instanceof StreamText streamText) {
                printer.onDelta(streamText.text());
            } else if (event instanceof ToolUseEvent toolUse) {
                printer.onToolUse(new ToolUseBlock(toolUse.toolId(), toolUse.toolName(), toolUse.args()));
            } else if (event instanceof ToolResultEvent toolResult) {
                turnResults.add(toolResult.isError()
                        ? ToolResult.failure(toolResult.output())
                        : ToolResult.success(toolResult.output()).withDisplay(toolResult.display()));
                elapsedList.add(toolResult.elapsedMs());
            } else if (event instanceof TurnComplete) {
                if (lastUsage != null) {
                    printUsageFootnote(lastUsage, live, writer);
                    lastUsage = null;
                }
                printer.updateToolCalls(turnResults, elapsedList);
                printer.finishTurn(); // 本轮文本与卡片转正进回滚，下一轮从下方开始
                turnResults = new ArrayList<>();
                elapsedList = new ArrayList<>();
                printer = new StreamPrinter(output, live, writer, config.isTeeEnabled());
            } else if (event instanceof UsageEvent usageEvent) {
                lastUsage = usageEvent.usage();
            } else if (event instanceof RetryEvent retry) {
                output.appendLine("（重试中：" + retry.reason() + "）");
                live.appendCommitted(writer, "（重试中：" + retry.reason() + "）");
            } else if (event instanceof Notice notice) {
                output.appendLine(notice.message());
                live.appendCommitted(writer, notice.message());
            } else if (event instanceof ErrorEvent error) {
                printer.onError(new ProviderException(error.message()));
            } else if (event instanceof ConfirmationRequestEvent confirm) {
                confirm.response().answer(confirmAnswerer.apply(confirm));
            } else if (event instanceof ChoiceRequestEvent choice) {
                choice.response().answer(choiceAnswerer.apply(choice));
            }
        }
        return deliveredPlan;
    }

    /** 循环轮数上限：配置缺失时用默认值（与 ConfigValidator 一致） */
    private int maxIterations() {
        Integer configured = config.getMaxIterations();
        return configured != null && configured > 0 ? configured : ConfigValidator.DEFAULT_MAX_ITERATIONS;
    }

    /** 每轮 TurnComplete 输出 usage 脚注行（终端 + 文件日志），供缓存命中观察 */
    private void printUsageFootnote(Usage usage, LiveRegionRenderer live, Writer writer) {
        String line = "usage: in " + usage.inputTokens()
                + " · cache_read " + usage.cacheReadTokens()
                + " · cache_write " + usage.cacheCreationTokens()
                + " · out " + usage.outputTokens();
        output.appendLine(line);
        live.appendCommitted(writer, line);
        log.info("{}", line);
    }

    /** 事件轮询：20ms 超时；中断恢复中断位并返回 null */
    private static AgentEvent pollEvent(BlockingQueue<AgentEvent> events) {
        try {
            return events.poll(20, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    static void awaitLoopEnd(Agent agent) {
        agent.awaitTermination();
    }

    /** 循环收尾：按终止原因补提示（MAX_ITERATIONS / PLAN_DELIVERED / CANCELED / ERROR）；
     *  返回计划交付的落盘路径（非计划交付返回 null），供上层记为会话内状态 */
    private Path completeLoop(Agent agent, LiveRegionRenderer live, Writer writer) {
        switch (agent.termination()) {
            case MAX_ITERATIONS -> {
                output.appendLine("（达到最大轮数，已停止执行）");
                live.appendCommitted(writer, "（达到最大轮数，已停止执行）");
            }
            case PLAN_DELIVERED -> {
                output.appendLine("（计划已交付）");
                live.appendCommitted(writer, "（计划已交付）");
                Path plan = agent.planPath();
                if (plan != null) {
                    try {
                        String content = Files.readString(plan);
                        output.append(content);
                        live.appendCommitted(writer, content);
                    } catch (IOException e) {
                        log.warn("读取计划文件失败：{}", e.getMessage());
                    }
                }
                output.appendLine("输入 /do 退出 plan 模式开始执行");
                live.appendCommitted(writer, "输入 /do 退出 plan 模式开始执行");
                return plan;
            }
            case CANCELED -> {
                output.appendLine("（已中断）");
                live.appendCommitted(writer, "（已中断）");
            }
            case ERROR -> { /* ErrorEvent 已输出错误行，无需重复 */ }
            case NORMAL -> { /* 自然收尾，无提示 */ }
        }
        return null;
    }
}
