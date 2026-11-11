package com.acode.context;

import com.acode.agent.Agent;
import com.acode.conversation.Conversation;
import com.acode.mcp.*;
import com.acode.provider.*;
import com.acode.tool.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class McpRequestBudgetTest {
    @TempDir Path root;
    @Test void schemaOverheadTriggersCompressionBeforeFirstBusinessRequest() {
        var c = new Conversation("m",false,100,100000); c.mcpTools().setEnabled(false);
        c.addMessage(ChatMessage.of(ChatMessage.Role.USER,"x".repeat(180000)));
        c.addMessage(ChatMessage.of(ChatMessage.Role.USER,"latest"));
        assertTrue(c.estimateContextTokens()<ContextPolicy.triggerPointFor(c.maxContextTokens()));
        var registry = new ToolRegistry(); McpToolFixture.tools(100).forEach(registry::register);
        var p = FakeProvider.scripted(List.of(List.of(FakeProvider.delta("<summary>brief</summary>"),FakeProvider.complete()),List.of(FakeProvider.delta("done"),FakeProvider.complete())));
        var cm = new ContextManager(root,p,c); var agent = new Agent(p,c,registry,new ToolContext(root),5,cm);
        assertTrue(c.estimateContextTokens()>=ContextPolicy.triggerPointFor(c.maxContextTokens()));
        agent.run(); assertTimeoutPreemptively(java.time.Duration.ofSeconds(10),agent::awaitTermination);
        assertEquals(2,p.receivedRequests().size());assertTrue(p.receivedRequests().getFirst().tools().isEmpty());
        assertFalse(p.receivedRequests().getFirst().messages().stream().anyMatch(m -> m.content().contains("MCP tool name catalog")));
        assertEquals(100,p.receivedRequests().get(1).tools().size());
        assertTrue(c.estimateContextTokens()>RequestOverheadEstimator.estimate(registry.list().stream().filter(t -> t.origin()==ToolOrigin.MCP).toList(),""));
    }
    @Test void fixedSchemaPressureDoesNotCauseRepeatedIneffectiveSummaries() {
        var c=new Conversation("m",false,100,80000);c.mcpTools().setEnabled(false);
        c.addMessage(ChatMessage.of(ChatMessage.Role.USER,"x".repeat(100000)));c.addMessage(ChatMessage.of(ChatMessage.Role.USER,"latest"));
        var registry=new ToolRegistry();McpToolFixture.tools(500).forEach(registry::register);
        var p=FakeProvider.streaming("done");var cm=new ContextManager(root,p,c);var agent=new Agent(p,c,registry,new ToolContext(root),5,cm);
        assertFalse(cm.executor().needsAutoCompact());agent.run();assertTimeoutPreemptively(java.time.Duration.ofSeconds(10),agent::awaitTermination);
        assertEquals(1,p.receivedRequests().size());assertEquals(500,p.receivedRequests().getFirst().tools().size());
    }
}
