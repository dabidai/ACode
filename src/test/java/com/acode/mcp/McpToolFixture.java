package com.acode.mcp;

import com.acode.tool.*;
import com.fasterxml.jackson.databind.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Frozen synthetic workload with ordinary workspace CRUD/filter schemas; never contacts external systems. */
public final class McpToolFixture {
    public static final ObjectMapper JSON = new ObjectMapper();
    public static List<Tool> tools(int count) {
        try (var input = McpToolFixture.class.getResourceAsStream("/mcp/lazy-loading-tools.json")) {
            var definitions = JSON.readTree(Objects.requireNonNull(input));
            var result = new ArrayList<Tool>();
            for (int i = 0; i < count; i++) {
                var info = definitions.get(i % definitions.size());
                String name = info.path("name").asText() + (i < 100 ? "" : "_" + i / 100);
                result.add(tool(name, Permission.valueOf(info.path("permission").asText()),
                        info.path("description").asText(), info.path("inputSchema"), new AtomicInteger()));
            }
            return List.copyOf(result);
        } catch (Exception e) { throw new IllegalStateException(e); }
    }
    public static Tool tool(String name, Permission permission, String description, JsonNode schema, AtomicInteger calls) {
        return new Tool() {
            public ToolOrigin origin() { return ToolOrigin.MCP; }
            public String name() { return name; }
            public String description() { return description; }
            public Permission permission() { return permission; }
            public JsonNode inputSchema() { return schema; }
            public ToolResult execute(JsonNode input, ToolContext context) { calls.incrementAndGet(); return ToolResult.success("echo:" + input.path("text").asText("ok")); }
        };
    }
}
