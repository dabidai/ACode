package com.acode.agent;

import com.acode.conversation.Conversation;
import com.acode.context.*;
import com.acode.mcp.*;
import com.acode.provider.*;
import com.acode.skill.*;
import com.acode.tool.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class AgentMcpLoadingTest {
    @TempDir Path root;
    static final com.fasterxml.jackson.databind.ObjectMapper JSON = McpToolFixture.JSON;
    static FakeProvider.Action load(String id, String... names) {
        var input = JSON.createObjectNode(); var values = input.putArray("names"); for (String name : names) values.add(name);
        return FakeProvider.toolUse(id, LoadMcpToolsTool.NAME, input);
    }
    static Conversation conversation() { var c = new Conversation("m", false, 100, 200000); c.addMessage(ChatMessage.of(ChatMessage.Role.USER,"use tools")); return c; }
    static List<String> names(ChatRequest request) { return request.tools().stream().map(Tool::name).toList(); }
    static String text(ChatRequest request) { return request.messages().stream().map(ChatMessage::content).collect(java.util.stream.Collectors.joining("\n")); }
    static List<AgentEvent> finish(Agent agent) {
        var events = agent.run(); assertTimeoutPreemptively(java.time.Duration.ofSeconds(10), agent::awaitTermination);
        assertNotEquals(Agent.Termination.ERROR, agent.termination()); return new ArrayList<>(events);
    }
    Tool tool(String name, Permission permission, AtomicInteger count) {
        var schema = JSON.createObjectNode().put("type", "object");
        schema.putObject("properties").putObject("text").put("type", "string");
        return McpToolFixture.tool(name, permission, "PRIVATE DESCRIPTION " + name, schema, count);
    }
    @Test void nextRequestOnlyLoadsSelectedSchemaAndSameBatchCallIsRejectedAcrossExchanges() {
        var c = conversation(); var tools = new ToolRegistry(); var calls = new AtomicInteger();
        tools.register(tool("srv_echo", Permission.READ, calls)); tools.register(tool("srv_other", Permission.WRITE, new AtomicInteger()));
        var provider = FakeProvider.scripted(List.of(List.of(load("load", "srv_echo"), FakeProvider.toolUse("early", "srv_echo", JSON.createObjectNode()), FakeProvider.complete()),
                List.of(FakeProvider.toolUse("ok", "srv_echo", JSON.createObjectNode().put("text","hello")), FakeProvider.complete()),
                List.of(FakeProvider.delta("done"), FakeProvider.complete())));
        var agent = new Agent(provider,c,tools,new ToolContext(root),10); var events = finish(agent);
        assertEquals(List.of("LoadMcpTools"), names(provider.receivedRequests().getFirst()));
        assertTrue(text(provider.receivedRequests().getFirst()).contains("srv_other"));
        assertFalse(text(provider.receivedRequests().getFirst()).contains("PRIVATE DESCRIPTION"));
        assertEquals(Set.of("srv_echo","LoadMcpTools"), Set.copyOf(names(provider.receivedRequests().get(1))));
        assertEquals(1,calls.get()); assertTrue(events.stream().anyMatch(e -> e instanceof AgentEvent.ToolResultEvent r && r.toolId().equals("early") && r.isError()));
        c.nextEpoch(); c.addMessage(ChatMessage.of(ChatMessage.Role.USER,"again"));
        var next = FakeProvider.streaming("done"); finish(new Agent(next,c,tools,new ToolContext(root),4));
        assertTrue(names(next.receivedRequests().getFirst()).contains("srv_echo"));
        c.replaceAll(List.of(ChatMessage.of(ChatMessage.Role.USER,"summary")));
        var compact = FakeProvider.streaming("done"); finish(new Agent(compact,c,tools,new ToolContext(root),4)); assertTrue(names(compact.receivedRequests().getFirst()).contains("srv_echo"));
        c.clear(); c.addMessage(ChatMessage.of(ChatMessage.Role.USER,"fresh"));
        var cleared = FakeProvider.streaming("done"); finish(new Agent(cleared,c,tools,new ToolContext(root),4)); assertFalse(names(cleared.receivedRequests().getFirst()).contains("srv_echo"));
    }
    @Test void eagerDisabledAndPlanVisibilityUseActualCandidates() {
        for (boolean eager : List.of(false,true)) {
            var c = conversation(); c.mcpTools().setEnabled(!eager); var tools = new ToolRegistry();
            tools.register(tool("srv_read",Permission.READ,new AtomicInteger())); tools.register(tool("srv_write",Permission.WRITE,new AtomicInteger()));
            var p = FakeProvider.streaming("done"); var a = new Agent(p,c,tools,new ToolContext(root),5); a.setPlanMode(true); finish(a);
            assertFalse(names(p.receivedRequests().getFirst()).contains("srv_write")); assertFalse(text(p.receivedRequests().getFirst()).contains("srv_write"));
            assertEquals(eager,names(p.receivedRequests().getFirst()).contains("srv_read"));
            assertEquals(!eager,names(p.receivedRequests().getFirst()).contains("LoadMcpTools"));
        }
    }
    @Test void disablingLoaderOrToolCannotBeBypassedByLoadedState() {
        var c = conversation(); var tools = new ToolRegistry(); tools.register(tool("srv_echo",Permission.READ,new AtomicInteger()));
        finish(new Agent(FakeProvider.streaming("done"),c,tools,new ToolContext(root),4));
        var r = c.mcpTools(); r.commit(r.prepare(List.of("srv_echo"),Set.of("srv_echo"),r.generation()),Set.of("srv_echo"),c.currentEpoch(),false);
        tools.disable("LoadMcpTools"); var p = FakeProvider.streaming("done"); finish(new Agent(p,c,tools,new ToolContext(root),4));
        assertEquals(List.of("srv_echo"),names(p.receivedRequests().getFirst())); assertFalse(text(p.receivedRequests().getFirst()).contains("MCP tool name catalog"));
        tools.disable("srv_echo"); var p2 = FakeProvider.streaming("done"); finish(new Agent(p2,c,tools,new ToolContext(root),4)); assertTrue(p2.receivedRequests().getFirst().tools().isEmpty());
    }
    @Test void skillAllowsMcpWithoutListingLoaderAndSameBatchNarrowingFinalizesFailure() throws Exception {
        Files.createDirectories(root.resolve(".acode/skills"));
        Files.writeString(root.resolve(".acode/skills/only.md"),"---\nname: only\ndescription: only\nallowedTools: [srv_keep]\n---\nKEEP");
        var c = conversation(); var tools = new ToolRegistry(); tools.register(tool("srv_keep",Permission.READ,new AtomicInteger())); tools.register(tool("srv_drop",Permission.READ,new AtomicInteger()));
        var repository = new SkillRepository(root,null,s -> {}); repository.reload(); var skills = new SkillRuntime(repository,tools,c); tools.register(new LoadSkillTool(skills));
        var p = FakeProvider.scripted(List.of(List.of(load("mcp","srv_drop"),FakeProvider.toolUse("skill","LoadSkill",JSON.createObjectNode().put("name","only")),FakeProvider.complete()),
                List.of(load("keep","srv_keep"),FakeProvider.complete()),List.of(FakeProvider.delta("done"),FakeProvider.complete())));
        var a = new Agent(p,c,tools,new ToolContext(root),10); a.setSkillRuntime(skills);
        var posted = new java.util.concurrent.CopyOnWriteArrayList<com.acode.hook.HookContext>();
        var config = new com.acode.hook.HookConfig("observe", com.acode.hook.HookEvents.POST_TOOL_USE,
                ctx -> "LoadMcpTools".equals(ctx.tool()), new com.acode.hook.HookConfig.Action(
                com.acode.hook.HookConfig.ActionType.PROMPT, Map.of("message", ""), java.time.Duration.ofSeconds(1)), false, false, false);
        List<AgentEvent> events;
        try (var hooks = new com.acode.hook.HookEngine(List.of(config), (h, ctx) -> {
            posted.add(ctx); return com.acode.hook.HookAction.Result.success("");
        }, null, null)) {
            a.setHookEngine(hooks, "test"); events = finish(a);
        }
        assertEquals(Set.of("srv_keep"),c.mcpTools().loadedNames());
        var result = events.stream().filter(e -> e instanceof AgentEvent.ToolResultEvent r && r.toolId().equals("mcp")).map(e -> (AgentEvent.ToolResultEvent)e).toList();
        assertEquals(1,result.size()); assertTrue(result.getFirst().isError()); assertTrue(result.getFirst().output().contains("工具不可加载"));
        assertEquals(2, posted.size()); assertTrue(posted.getFirst().error().contains("工具不可加载")); assertNull(posted.getLast().error());
        assertTrue(names(p.receivedRequests().get(1)).contains("LoadMcpTools")); assertFalse(text(p.receivedRequests().get(1)).contains("srv_drop"));
    }
    @Test void cancellationAndRebuildDiscardPreparedLoadWithoutLeakingSuccess() throws Exception {
        for (boolean cancel : List.of(true,false)) {
            var c = conversation(); var tools = new ToolRegistry(); var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
            tools.register(tool("srv_echo",Permission.READ,new AtomicInteger()));
            tools.register(new Tool() {
                public String name(){return "Wait";} public String description(){return "wait";} public Permission permission(){return Permission.READ;}
                public com.fasterxml.jackson.databind.JsonNode inputSchema(){return JSON.createObjectNode();}
                public ToolResult execute(com.fasterxml.jackson.databind.JsonNode input,ToolContext context){entered.countDown();try{release.await();}catch(InterruptedException e){Thread.currentThread().interrupt();}return ToolResult.success("done");}
            });
            var p = FakeProvider.scripted(List.of(List.of(load("load","srv_echo"),FakeProvider.toolUse("wait","Wait",JSON.createObjectNode()),FakeProvider.complete()),List.of(FakeProvider.complete())));
            var a = new Agent(p,c,tools,new ToolContext(root),10); var events = a.run(); assertTrue(entered.await(3,TimeUnit.SECONDS));
            if(cancel)a.cancel();else c.replaceAll(List.of(ChatMessage.of(ChatMessage.Role.USER,"rebuilt"))); release.countDown();
            assertTimeoutPreemptively(java.time.Duration.ofSeconds(5),a::awaitTermination); assertTrue(c.mcpTools().loadedNames().isEmpty());
            assertFalse(events.stream().anyMatch(e -> e instanceof AgentEvent.ToolResultEvent r && r.toolId().equals("load") && !r.isError()));
        }
    }

    @Test void concurrentLoadsCommitUnionAndWriteStillRequiresApprovalOrHook() {
        for (boolean hookReject : List.of(false, true)) {
            var c = conversation(); var registry = new ToolRegistry(); var calls = new AtomicInteger();
            registry.register(tool("srv_write", Permission.WRITE, calls));
            registry.register(tool("srv_read", Permission.READ, new AtomicInteger()));
            var p = FakeProvider.scripted(List.of(
                    List.of(load("one", "srv_write"), load("two", "srv_read", "srv_write"), FakeProvider.complete()),
                    List.of(FakeProvider.toolUse("write", "srv_write", JSON.createObjectNode()), FakeProvider.complete()),
                    List.of(FakeProvider.complete())));
            var agent = new Agent(p, c, registry, new ToolContext(root), 5);
            if (!hookReject) agent.setConfirmationGate((call, events, cancelled) -> com.acode.permission.PermissionResponse.DENY);
            var config = new com.acode.hook.HookConfig("deny", com.acode.hook.HookEvents.PRE_TOOL_USE,
                    ctx -> "srv_write".equals(ctx.tool()), new com.acode.hook.HookConfig.Action(
                    com.acode.hook.HookConfig.ActionType.PROMPT, Map.of("message", "blocked"), java.time.Duration.ofSeconds(1)), true, false, false);
            try (var hooks = new com.acode.hook.HookEngine(List.of(config),
                    (h, ctx) -> com.acode.hook.HookAction.Result.success("blocked"), null, null)) {
                if (hookReject) agent.setHookEngine(hooks, "test");
                var events = finish(agent);
                assertEquals(Set.of("srv_read", "srv_write"), c.mcpTools().loadedNames());
                assertEquals(1, names(p.receivedRequests().get(1)).stream().filter("srv_write"::equals).count());
                assertEquals(0, calls.get());
                assertTrue(events.stream().anyMatch(e -> e instanceof AgentEvent.ToolResultEvent r && r.toolId().equals("write") && r.isError()));
                for (String id : List.of("one", "two")) assertEquals(1, events.stream().filter(e -> e instanceof AgentEvent.ToolResultEvent r && r.toolId().equals(id) && !r.isError()).count());
            }
        }
    }
}
