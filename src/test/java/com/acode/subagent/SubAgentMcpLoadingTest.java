package com.acode.subagent;

import com.acode.conversation.Conversation;
import com.acode.mcp.*;
import com.acode.permission.PermissionMode;
import com.acode.provider.*;
import com.acode.tool.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class SubAgentMcpLoadingTest {
    @TempDir Path root;
    @Test void childCanDiscoverParentUnloadedToolWithoutMutatingParent() {
        var parent = SubAgentTestSupport.parent(); var registry = new ToolRegistry(); var calls = new AtomicInteger();
        registry.register(McpToolFixture.tool("srv_echo", Permission.READ, "private", McpToolFixture.JSON.createObjectNode(), calls));
        var load = McpToolFixture.JSON.createObjectNode(); load.putArray("names").add("srv_echo");
        var provider = FakeProvider.scripted(List.of(List.of(FakeProvider.toolUse("load","LoadMcpTools",load), FakeProvider.complete()),
                List.of(FakeProvider.toolUse("echo","srv_echo",McpToolFixture.JSON.createObjectNode()),FakeProvider.complete()),
                List.of(FakeProvider.delta("done"),FakeProvider.complete())));
        var runner = new SubAgentRunner(provider,parent,registry,() -> SubAgentTestSupport.checker(root,PermissionMode.DEFAULT),() -> null);
        var result = runner.run(SubAgentTestSupport.definition(List.of("srv_echo"),List.of(),8,PermissionMode.DEFAULT),"work","child",null,root);
        assertTrue(result.isSuccess(),result.content()); assertEquals(1,calls.get()); assertTrue(parent.mcpTools().loadedNames().isEmpty());
        assertEquals(List.of("LoadMcpTools"),provider.receivedRequests().getFirst().tools().stream().map(Tool::name).toList());
        assertTrue(provider.receivedRequests().get(1).tools().stream().anyMatch(t -> t.name().equals("srv_echo")));
    }
    @Test void explicitLoaderBanAndEagerSettingPropagateIntoChildren() {
        for(boolean eager : List.of(false,true)) {
            var parent = SubAgentTestSupport.parent(); parent.mcpTools().setEnabled(!eager);
            var tools = new ToolRegistry(); tools.register(McpToolFixture.tools(1).getFirst());
            var provider = FakeProvider.streaming("done"); var runner = new SubAgentRunner(provider,parent,tools,() -> SubAgentTestSupport.checker(root,PermissionMode.DEFAULT),() -> null);
            var def = SubAgentTestSupport.definition(List.of("svc_issues_list"),List.of("LoadMcpTools"),5,PermissionMode.DEFAULT);
            assertTrue(runner.run(def,"work","child",null,root).isSuccess());
            var request = provider.receivedRequests().getFirst(); assertFalse(request.tools().stream().anyMatch(t -> t.name().equals("LoadMcpTools")));
            assertEquals(eager,request.tools().stream().anyMatch(t -> t.name().equals("svc_issues_list")));
        }
    }
}
