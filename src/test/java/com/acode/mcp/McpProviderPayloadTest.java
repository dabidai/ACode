package com.acode.mcp;

import com.acode.conversation.Conversation;
import com.acode.context.RequestOverheadEstimator;
import com.acode.provider.*;
import com.acode.tool.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class McpProviderPayloadTest {
    @Test void usageNormalizationDoesNotDoubleCountOpenAiCache() {
        var usage = new Usage(100, 2, 80, 20);
        assertEquals(100, McpToolLoadingBenchmark.inputTokens("openai", usage));
        assertEquals(200, McpToolLoadingBenchmark.inputTokens("anthropic", usage));
    }
    @Test void bothProtocolsCarryOnlyLoadedDefinitionsAndPreserveSchemaAndCachePlacement() throws Exception {
        for(String protocol:List.of("openai","anthropic")) {
            var c=new Conversation("fixture-model",false,64,200000); c.setSystemPrompt("Use tools.");c.addMessage(ChatMessage.of(ChatMessage.Role.USER,"test"));
            var registry=new ToolRegistry();var fixtures=McpToolFixture.tools(100);fixtures.forEach(registry::register);registry.register(new LoadMcpToolsTool());
            for(int active:List.of(0,1)) {
                if(active==1)c.mcpTools().commit(c.mcpTools().prepare(List.of(fixtures.getFirst().name()),Set.of(fixtures.getFirst().name()),c.mcpTools().generation()),Set.of(fixtures.getFirst().name()),c.currentEpoch(),false);
                var view=ToolVisibilityPolicy.expose(registry,ToolVisibilityPolicy.eligible(registry,false,null,null),c.mcpTools());
                var payload=ProviderPayloadCapture.capture(protocol,c.buildRequestWithReminders(view.tools(),List.of(),null,view.catalog()));
                assertEquals(active+1,payload.path("tools").size());
                for(var entry:payload.path("tools")) {
                    var function=protocol.equals("openai")?entry.path("function"):entry;
                    if(function.path("name").asText().equals(fixtures.getFirst().name()))
                        assertEquals(fixtures.getFirst().inputSchema(),function.path(protocol.equals("openai")?"parameters":"input_schema"));
                    else assertEquals("LoadMcpTools",function.path("name").asText());
                }
                assertFalse(payload.toString().contains(fixtures.get(2).description()));
                assertTrue(payload.toString().contains(fixtures.get(99).name()));
                if(protocol.equals("anthropic"))assertEquals("ephemeral",payload.path("tools").get(active).path("cache_control").path("type").asText());
                int estimate=RequestOverheadEstimator.estimate(view.tools(),view.catalog());
                c.setRequestOverheadSource(()->estimate);
                assertEquals(Conversation.estimateTokens("Use tools.")+Conversation.estimateTokens("test")+estimate,c.estimateContextTokens());
                assertEquals(1,c.history().size());
            }
        }
    }
    @Test void hundredAndFiveHundredToolsAreNotSilentlyTruncated() {
        for(int count:List.of(100,500)) {
            var registry=new ToolRegistry();McpToolFixture.tools(count).forEach(registry::register);registry.register(new LoadMcpToolsTool());
            var c=new Conversation("m",false,32,200000);var view=ToolVisibilityPolicy.expose(registry,ToolVisibilityPolicy.eligible(registry,false,null,null),c.mcpTools());
            assertEquals(count,view.candidates().size());assertEquals(count+1,registry.list().size());assertEquals(1,view.tools().size());
        }
    }
}
