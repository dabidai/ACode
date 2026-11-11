package com.acode.mcp;

import com.acode.agent.Agent;
import com.acode.config.*;
import com.acode.conversation.Conversation;
import com.acode.provider.*;
import com.acode.tool.*;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class McpLazyLoadingEndToEndTest {
    @TempDir Path root;
    @Test void stdioDiscoveryLoadingExecutionAndNextExchange() throws Exception {
        var command=List.of(Path.of(System.getProperty("java.home"),"bin",ProcessEnv.isWindows()?"java.exe":"java").toString(),"-cp",System.getProperty("java.class.path"),"com.acode.mcp.fakeserver.FakeMcpServer");
        scenario(Map.of("type","stdio","command",command.getFirst(),"args",command.subList(1,command.size()),"permission","read","timeout",5));
    }
    @Test void httpDiscoveryLoadingExecutionAndNextExchange() throws Exception {
        var calls=new AtomicInteger();var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/", exchange -> {
            try {
                var request=McpToolFixture.JSON.readTree(exchange.getRequestBody().readAllBytes());
                if(!request.has("id")){exchange.sendResponseHeaders(202,-1);return;}
                var result=McpToolFixture.JSON.createObjectNode();
                switch(request.path("method").asText()) {
                    case "initialize" -> {result.put("protocolVersion","2025-06-18");result.putObject("capabilities").putObject("tools");result.putObject("serverInfo").put("name","fake").put("version","1");}
                    case "tools/list" -> {var t=result.putArray("tools").addObject();t.put("name","echo").put("description","Echo input text");var schema=t.putObject("inputSchema");schema.put("type","object");schema.putObject("properties").putObject("text").put("type","string");}
                    case "tools/call" -> {calls.incrementAndGet();result.putArray("content").addObject().put("type","text").put("text",request.path("params").path("arguments").path("text").asText());}
                    default -> throw new IllegalStateException(request.toString());
                }
                var response=McpToolFixture.JSON.createObjectNode().put("jsonrpc","2.0");response.set("id",request.get("id"));response.set("result",result);
                var bytes=response.toString().getBytes(StandardCharsets.UTF_8);exchange.getResponseHeaders().add("Content-Type","application/json");exchange.sendResponseHeaders(200,bytes.length);exchange.getResponseBody().write(bytes);
            } finally {exchange.close();}
        });server.start();
        try {scenario(Map.of("type","http","url","http://127.0.0.1:"+server.getAddress().getPort()+"/","permission","read","timeout",5));assertEquals(2,calls.get());}
        finally {server.stop(0);}
    }
    private void scenario(Map<String,Object> server) throws Exception {
        var config=new AppConfig();config.setMcpServers(Map.of("srv",McpServerConfig.fromYaml("srv",server,"test")));
        try(var manager=new McpManager(config,root)) {
            manager.connectAll();var tools=new ToolRegistry();manager.registerTools(tools);assertNotNull(tools.get("srv_echo"));
            var c=new Conversation("m",false,100,200000);c.addMessage(ChatMessage.of(ChatMessage.Role.USER,"echo"));
            var input=McpToolFixture.JSON.createObjectNode();input.putArray("names").add("srv_echo");
            var p=FakeProvider.scripted(List.of(List.of(FakeProvider.toolUse("load","LoadMcpTools",input),FakeProvider.complete()),
                    List.of(FakeProvider.toolUse("echo","srv_echo",McpToolFixture.JSON.createObjectNode().put("text","first")),FakeProvider.complete()),List.of(FakeProvider.delta("done"),FakeProvider.complete())));
            finish(new Agent(p,c,tools,new ToolContext(root),8));assertFalse(p.receivedRequests().getFirst().tools().stream().anyMatch(t->t.name().equals("srv_echo")));
            assertTrue(p.receivedRequests().get(1).tools().stream().anyMatch(t->t.name().equals("srv_echo")));
            assertTrue(c.history().stream().flatMap(m->m.blocks().stream()).anyMatch(b->b instanceof ToolResultBlock r&&r.content().equals("first")));
            c.nextEpoch();c.addMessage(ChatMessage.of(ChatMessage.Role.USER,"again"));
            var next=FakeProvider.scripted(List.of(List.of(FakeProvider.toolUse("echo2","srv_echo",McpToolFixture.JSON.createObjectNode().put("text","second")),FakeProvider.complete()),List.of(FakeProvider.complete())));
            finish(new Agent(next,c,tools,new ToolContext(root),5));assertTrue(next.receivedRequests().getFirst().tools().stream().anyMatch(t->t.name().equals("srv_echo")));
            assertTrue(c.history().stream().flatMap(m->m.blocks().stream()).anyMatch(b->b instanceof ToolResultBlock r&&r.content().equals("second")));
        }
    }
    private static void finish(Agent agent){agent.run();assertTimeoutPreemptively(java.time.Duration.ofSeconds(10),agent::awaitTermination);assertEquals(Agent.Termination.NORMAL,agent.termination());}
}
