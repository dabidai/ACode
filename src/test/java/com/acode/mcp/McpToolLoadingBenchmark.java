package com.acode.mcp;

import com.acode.agent.*;
import com.acode.conversation.Conversation;
import com.acode.context.RequestOverheadEstimator;
import com.acode.provider.*;
import com.acode.provider.anthropic.AnthropicProvider;
import com.acode.provider.openai.OpenAiProvider;
import com.acode.tool.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Offline payload measurement by default. --live uses only explicit environment credentials. */
public final class McpToolLoadingBenchmark {
    private static final String PROMPT = "Return OK without calling tools.";
    public record Sample(ChatRequest request, int estimate) {}

    public static Sample sample(int count, int loaded, boolean lazy, boolean history) {
        var conversation = new Conversation("fixture-model", false, 64, 200000);
        conversation.setSystemPrompt("You are a tool assistant.");
        conversation.addMessage(ChatMessage.of(ChatMessage.Role.USER, PROMPT));
        var tools = new ToolRegistry();
        tools.register(new Tool() {
            public String name() { return "BuiltinProbe"; }
            public String description() { return "A harmless builtin test tool."; }
            public Permission permission() { return Permission.READ; }
            public com.fasterxml.jackson.databind.JsonNode inputSchema() { return McpToolFixture.JSON.createObjectNode().put("type", "object"); }
            public ToolResult execute(com.fasterxml.jackson.databind.JsonNode input, ToolContext context) { return ToolResult.success("OK"); }
        });
        var fixtures = McpToolFixture.tools(count); fixtures.forEach(tools::register); tools.register(new LoadMcpToolsTool());
        conversation.mcpTools().setEnabled(lazy);
        var allowed = fixtures.stream().map(Tool::name).collect(java.util.stream.Collectors.toSet());
        for (int start = 0; start < loaded; start += 20) {
            var names = fixtures.subList(start, Math.min(start + 20, loaded)).stream().map(Tool::name).toList();
            var prepared = conversation.mcpTools().prepare(names, allowed, conversation.mcpTools().generation());
            conversation.mcpTools().commit(prepared, allowed, conversation.currentEpoch(), false);
        }
        if (history && loaded > 0) {
            var args = McpToolFixture.JSON.createObjectNode(); args.putArray("names").add(fixtures.getFirst().name());
            conversation.addMessage(new ChatMessage(ChatMessage.Role.ASSISTANT, List.of(new ToolUseBlock("load", "LoadMcpTools", args))));
            conversation.addToolResults(List.of(new ToolResultBlock("load", "已加载，下轮可用：" + fixtures.getFirst().name(), false)));
        }
        if (tools.list().stream().filter(t -> t.origin() == ToolOrigin.MCP).count() != count) throw new IllegalStateException("Fixture truncated");
        var view = ToolVisibilityPolicy.expose(tools, ToolVisibilityPolicy.eligible(tools, false, null, null), conversation.mcpTools());
        var request = conversation.buildRequestWithReminders(view.tools(), List.of(), null, view.catalog());
        return new Sample(request, RequestOverheadEstimator.estimate(view.tools(), view.catalog()));
    }

    public static long inputTokens(String protocol, Usage usage) {
        if (usage.inputTokens() < 0 || usage.cacheReadTokens() < 0 || usage.cacheCreationTokens() < 0)
            throw new IllegalArgumentException("Negative usage");
        return protocol.equals("anthropic") ? usage.inputTokens() + usage.cacheReadTokens() + usage.cacheCreationTokens() : usage.inputTokens();
    }

    public static void main(String[] args) throws Exception {
        boolean live = Arrays.asList(args).contains("--live");
        boolean confirmed = Arrays.asList(args).contains("--confirm-usage-semantics");
        var options = new HashMap<String, String>();
        for (int i = 0; i < args.length; i++) if (!Set.of("--live", "--confirm-usage-semantics").contains(args[i])) {
            if (i + 1 >= args.length) throw new IllegalArgumentException("Missing option value");
            options.put(args[i], args[++i]);
        }
        Path output = Path.of(options.getOrDefault("--output", "target/mcp-benchmark")); Files.createDirectories(output);
        var report = McpToolFixture.JSON.createObjectNode(); report.put("measuredAt", Instant.now().toString());
        try (var fixture = McpToolLoadingBenchmark.class.getResourceAsStream("/mcp/lazy-loading-tools.json")) {
            report.put("fixtureSha256", HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Objects.requireNonNull(fixture).readAllBytes())));
        }
        report.put("method", live ? "server_usage" : "offline_payload_proxy"); report.put("realTokenGatePassed", false);
        var results = report.putArray("results");
        try {
        if (!live) {
            for (String protocol : List.of("openai", "anthropic")) for (int count : List.of(100, 500)) {
                var row = results.addObject(); row.put("protocol", protocol).put("toolCount", count);
                var samples = row.putObject("samples");
                measureOffline(output, protocol, count, "B", sample(0, 0, false, false), samples);
                measureOffline(output, protocol, count, "E", sample(count, 0, false, false), samples);
                for (int loaded : List.of(0, 1, 5, 20, count)) measureOffline(output, protocol, count, "D" + loaded, sample(count, loaded, true, false), samples);
                measureOffline(output, protocol, count, "D1_history", sample(count, 1, true, true), samples);
                long b = samples.path("B").path("utf8Bytes").asLong(), e = samples.path("E").path("utf8Bytes").asLong(), d = samples.path("D0").path("utf8Bytes").asLong();
                row.put("initialByteReduction", (double) (e - d) / (e - b));
            }
            report.put("status", "Real Token metric pending; bytes/estimates are proxies only.");
        } else {
            String protocol = require(options.get("--protocol"), "--protocol"), model = require(options.get("--model"), "--model");
            if (!Set.of("openai", "anthropic").contains(protocol)) throw new IllegalArgumentException("Unknown protocol");
            String url = require(options.get("--base-url"), "--base-url"), key = require(System.getenv("ACODE_BENCHMARK_API_KEY"), "ACODE_BENCHMARK_API_KEY");
            ChatProvider provider = protocol.equals("anthropic") ? new AnthropicProvider(url, key) : new OpenAiProvider(url, key, false);
            var row = results.addObject(); row.put("protocol", protocol).put("model", model).put("toolCount", 100);
            var samples = row.putObject("samples");
            var inputs = new LinkedHashMap<String, Sample>(); inputs.put("B", sample(0, 0, false, false)); inputs.put("E", sample(100, 0, false, false));
            for (int loaded : List.of(0, 1, 5, 20, 100)) inputs.put("D" + loaded, sample(100, loaded, true, false));
            inputs.put("D1_history", sample(100, 1, true, true));
            for (var entry : inputs.entrySet()) {
                var original = entry.getValue().request();
                var request = ChatRequest.builder().model(model).thinking(false).maxTokens(64).includeUsage(true).messages(original.messages()).tools(original.tools()).build();
                var payload = ProviderPayloadCapture.capture(protocol, request).toString();
                Files.writeString(output.resolve(protocol + "-100-" + entry.getKey() + "-live.json"), payload, StandardCharsets.UTF_8);
                var usage = measureLive(provider, request);
                samples.putObject(entry.getKey()).put("inputTokens", inputTokens(protocol, usage))
                        .put("utf8Bytes", payload.getBytes(StandardCharsets.UTF_8).length)
                        .put("estimatedToolOverhead", entry.getValue().estimate()).set("rawUsage", McpToolFixture.JSON.valueToTree(usage));
            }
            long b = samples.path("B").path("inputTokens").asLong(), e = samples.path("E").path("inputTokens").asLong(), d = samples.path("D0").path("inputTokens").asLong();
            if (e <= b) throw new IllegalStateException("Non-positive MCP baseline increment");
            double reduction = (double) (e - d) / (e - b); row.put("initialTokenReduction", reduction);
            row.put("cacheNormalization", protocol.equals("anthropic") ? "input + cacheRead + cacheCreation" : "prompt total; cached is already included");
            var task = row.putObject("task");
            for (boolean lazy : List.of(false, true)) measureTask(provider, model, protocol, lazy, task.putObject(lazy ? "lazy" : "eager"));
            report.put("usageSemanticsConfirmed", confirmed);
            report.put("realTokenGatePassed", reduction >= 0.85 && confirmed);
            report.put("status", "This result covers the explicitly selected protocol/model; the other protocol requires its own run. Verify compatible-service usage semantics before accepting the gate.");
        }
        } catch (Exception error) {
            report.put("realTokenGatePassed", false).put("status", "Measurement failed: " + error.getClass().getSimpleName());
            Files.writeString(output.resolve("report.json"), McpToolFixture.JSON.writerWithDefaultPrettyPrinter().writeValueAsString(report), StandardCharsets.UTF_8);
            throw error;
        }
        Files.writeString(output.resolve("report.json"), McpToolFixture.JSON.writerWithDefaultPrettyPrinter().writeValueAsString(report), StandardCharsets.UTF_8);
        System.out.println(output.resolve("report.json").toAbsolutePath());
    }
    private static void measureOffline(Path output, String protocol, int count, String name, Sample sample, ObjectNode samples) throws Exception {
        var payload = ProviderPayloadCapture.capture(protocol, sample.request()); String body = payload.toString();
        var row = samples.putObject(name); row.put("utf8Bytes", body.getBytes(StandardCharsets.UTF_8).length).put("estimatedToolOverhead", sample.estimate()).put("exposedTools", sample.request().tools().size());
        Files.writeString(output.resolve(protocol + "-" + count + "-" + name + ".json"), body, StandardCharsets.UTF_8);
    }
    private static Usage measureLive(ChatProvider provider, ChatRequest request) {
        var usage = new java.util.concurrent.atomic.AtomicReference<Usage>();
        var error = new java.util.concurrent.atomic.AtomicReference<ProviderException>();
        provider.streamChat(request, new ChatListener() {
            public void onDelta(String value) {}
            public void onUsage(Usage value) { usage.set(value); }
            public void onError(ProviderException value) { error.set(value); }
        });
        if (error.get() != null) throw error.get();
        if (usage.get() == null || usage.get().inputTokens() + usage.get().cacheReadTokens() + usage.get().cacheCreationTokens() <= 0)
            throw new IllegalStateException("Service did not return trustworthy input usage; metric remains pending");
        return usage.get();
    }
    private static void measureTask(ChatProvider provider, String model, String protocol, boolean lazy, ObjectNode result) throws Exception {
        var c = new Conversation(model, false, 128, 200000); c.mcpTools().setEnabled(lazy);
        c.addMessage(ChatMessage.of(ChatMessage.Role.USER, "Use svc_issues_list with workspace demo, then reply OK."));
        var registry = new ToolRegistry(); var calls = new AtomicInteger();
        var fixtures = McpToolFixture.tools(100); var fixture = fixtures.getFirst();
        registry.register(McpToolFixture.tool(fixture.name(), Permission.READ, fixture.description(), fixture.inputSchema(), calls));
        fixtures.subList(1, fixtures.size()).forEach(registry::register);
        var requests = new AtomicInteger();
        ChatProvider measuredProvider = (request, listener) -> { requests.incrementAndGet(); provider.streamChat(ChatRequest.builder()
                .model(request.model()).thinking(request.thinking()).maxTokens(request.maxTokens())
                .includeUsage(true).messages(request.messages()).tools(request.tools()).build(), listener); };
        var agent = new Agent(measuredProvider, c, registry, new ToolContext(Path.of(".")), 8);
        var events = agent.run(); var usages = result.putArray("rawUsage"); long total = 0; int turns = 0;
        long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(3);
        while (agent.isRunning() || !events.isEmpty()) {
            if (System.nanoTime() > deadline) { agent.cancel(); agent.awaitTermination(); throw new IllegalStateException("Task benchmark timed out"); }
            var event = events.poll(100, TimeUnit.MILLISECONDS);
            if (event instanceof AgentEvent.UsageEvent used) { total += inputTokens(protocol, used.usage()); usages.add(McpToolFixture.JSON.valueToTree(used.usage())); turns++; }
        }
        agent.awaitTermination();
        result.put("toolCount", 100).put("requests", requests.get()).put("requestsWithUsage", turns).put("cumulativeInputTokens", total).put("localBusinessCalls", calls.get()).put("termination", agent.termination().name());
        if (turns != requests.get() || total <= 0) throw new IllegalStateException("Task usage incomplete; cumulative metric remains pending");
        result.put("taskPassed", calls.get() == 1 && agent.termination() == Agent.Termination.NORMAL && turns > 0);
    }
    private static String require(String value, String name) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(name + " is required"); return value;
    }
}
