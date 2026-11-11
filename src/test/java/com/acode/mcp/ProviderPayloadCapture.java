package com.acode.mcp;

import com.acode.provider.*;
import com.acode.provider.anthropic.AnthropicProvider;
import com.acode.provider.openai.OpenAiProvider;
import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

/** Captures the real HTTP body, rather than reconstructing a parallel serializer for tests. */
public final class ProviderPayloadCapture {
    public static JsonNode capture(String protocol, ChatRequest request) throws Exception {
        var body = new AtomicReference<JsonNode>(); var failure = new AtomicReference<Throwable>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/", exchange -> {
            try {
                body.set(McpToolFixture.JSON.readTree(exchange.getRequestBody().readAllBytes()));
                String response = protocol.equals("anthropic") ? "data: {\"type\":\"message_stop\"}\n\n" : "data: [DONE]\n\n";
                var bytes = response.getBytes(StandardCharsets.UTF_8); exchange.getResponseHeaders().add("Content-Type","text/event-stream");
                exchange.sendResponseHeaders(200,bytes.length); exchange.getResponseBody().write(bytes);
            } catch (Throwable e) { failure.set(e); } finally { exchange.close(); }
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort();
            ChatProvider provider = protocol.equals("anthropic") ? new AnthropicProvider(url,"test") : new OpenAiProvider(url+"/v1","test",false);
            provider.streamChat(request,new ChatListener() {
                public void onDelta(String value) {}
                public void onError(ProviderException error) { failure.set(error); }
            });
            if (failure.get()!=null) throw new AssertionError(failure.get());
            if (body.get()==null) throw new AssertionError("No HTTP payload captured");
            return body.get();
        } finally { server.stop(0); }
    }
}
