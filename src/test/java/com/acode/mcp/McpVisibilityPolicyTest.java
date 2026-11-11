package com.acode.mcp;

import com.acode.conversation.Conversation;
import com.acode.tool.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class McpVisibilityPolicyTest {
    @Test void catalogEscapesNamesPreservesOrderAndDoesNotMutateRegistryOrHistory() {
        var registry = new ToolRegistry(); var c = new Conversation("m", false, 32, 10000);
        var first = McpToolFixture.tool("srv_\"quoted\"\nname", Permission.READ, "PRIVATE", McpToolFixture.JSON.createObjectNode(), new AtomicInteger());
        var second = McpToolFixture.tools(1).getFirst();
        registry.register(first); registry.register(second); registry.register(new LoadMcpToolsTool());
        var eligible = ToolVisibilityPolicy.eligible(registry, false, null, null);
        var initial = ToolVisibilityPolicy.expose(registry, eligible, c.mcpTools());
        assertTrue(initial.catalog().contains("[\"srv_\\\"quoted\\\"\\nname\",\"svc_issues_list\"]"));
        assertFalse(initial.catalog().contains("PRIVATE")); assertEquals(initial, ToolVisibilityPolicy.expose(registry, eligible, c.mcpTools()));
        var r = c.mcpTools(); assertTrue(r.commit(r.prepare(List.of(first.name()), initial.candidates(), r.generation()), initial.candidates(), c.currentEpoch(), false).isSuccess());
        assertSame(first, registry.available(first.name())); assertEquals(first.inputSchema(), registry.available(first.name()).inputSchema());
        assertTrue(c.history().isEmpty()); assertFalse(registry.isDisabled(first.name()));
        var empty = ToolVisibilityPolicy.expose(registry, List.of(), r);
        assertTrue(empty.tools().isEmpty()); assertTrue(empty.catalog().isEmpty());
    }
    @Test void activationDoesNotBypassModeAndReturnsWhenReadmitted() {
        var registry = new ToolRegistry(); var c = new Conversation("m", false, 32, 10000);
        var write = McpToolFixture.tool("srv_write", Permission.WRITE, "private", McpToolFixture.JSON.createObjectNode(), new AtomicInteger());
        registry.register(write); registry.register(new LoadMcpToolsTool());
        var r = c.mcpTools(); r.commit(r.prepare(List.of(write.name()), Set.of(write.name()), r.generation()), Set.of(write.name()), c.currentEpoch(), false);
        assertTrue(ToolVisibilityPolicy.expose(registry, ToolVisibilityPolicy.eligible(registry, true, null, null), r).tools().isEmpty());
        assertTrue(ToolVisibilityPolicy.expose(registry, ToolVisibilityPolicy.eligible(registry, false, null, null), r).tools().contains(write));
    }
}
