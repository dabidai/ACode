package com.acode.mcp;

import com.acode.conversation.Conversation;
import com.acode.provider.ChatMessage;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class McpToolRuntimeTest {
    @Test void batchIsAtomicDuplicateIsIdempotentAndClearInvalidatesPending() {
        var c = new Conversation("m", false, 100, 10000);
        var runtime = c.mcpTools(); var allowed = Set.of("s_a", "s_b");
        var load = new LoadMcpToolsTool();
        var invalid = load.prepare(McpToolFixture.JSON.createObjectNode().set("names",
                McpToolFixture.JSON.createArrayNode().add("s_a").add("missing")), runtime, allowed, runtime.generation());
        assertTrue(runtime.commit(invalid, allowed, c.currentEpoch(), false).isError()); assertTrue(runtime.loadedNames().isEmpty());
        var good = load.prepare(McpToolFixture.JSON.createObjectNode().set("names",
                McpToolFixture.JSON.createArrayNode().add("s_a").add("s_a")), runtime, allowed, runtime.generation());
        assertTrue(runtime.commit(good, allowed, c.currentEpoch(), false).isSuccess());
        assertTrue(runtime.commit(good, allowed, c.currentEpoch(), false).isSuccess()); assertEquals(Set.of("s_a"), runtime.loadedNames());
        c.clear(); assertTrue(runtime.loadedNames().isEmpty());
        assertTrue(runtime.commit(good, allowed, c.currentEpoch(), false).isError());
    }
    @Test void rebuildRetainsLoadedButInvalidatesPendingAndNewEpochRejectsLateCommit() {
        var c = new Conversation("m", false, 100, 10000); var r = c.mcpTools(); var names = Set.of("s_a");
        var prepared = r.prepare(List.of("s_a"), names, r.generation());
        assertTrue(r.commit(prepared, names, c.currentEpoch(), false).isSuccess());
        c.replaceAll(List.of(ChatMessage.of(ChatMessage.Role.USER, "summary")));
        assertEquals(names, r.loadedNames()); assertTrue(r.commit(prepared, names, c.currentEpoch(), false).isError());
        var next = r.prepare(List.of("s_a"), names, r.generation()); long epoch = c.currentEpoch(); c.nextEpoch();
        assertTrue(r.commit(next, names, epoch, false).isError());
        assertTrue(r.commit(next, names, c.currentEpoch(), true).isError());
    }
    @Test void rejectsMalformedArraysAndRawLimitBeforeDeduplication() {
        var c = new Conversation("m", false, 100, 10000); var r = c.mcpTools(); var load = new LoadMcpToolsTool();
        for (String input : List.of("{}", "{\"names\":[]}", "{\"names\":[3]}", "{\"names\":[\" \"]}", "{\"names\":\"s_a\"}")) {
            try { assertEquals(LoadMcpToolsTool.INVALID, load.prepare(McpToolFixture.JSON.readTree(input), r, Set.of("s_a"), r.generation()).result().content()); }
            catch (Exception e) { throw new AssertionError(e); }
        }
        var many = McpToolFixture.JSON.createArrayNode(); for (int i = 0; i < 21; i++) many.add("s_a");
        assertTrue(load.prepare(McpToolFixture.JSON.createObjectNode().set("names", many), r, Set.of("s_a"), r.generation()).result().isError());
        assertTrue(r.loadedNames().isEmpty());
    }
}
