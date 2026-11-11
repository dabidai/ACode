package com.acode.mcp;

import com.acode.tool.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;

/** Stateless metadata entry point. Agent stages changes into its own Conversation runtime. */
public final class LoadMcpToolsTool implements Tool {
    public static final String NAME = "LoadMcpTools";
    public static final String INVALID = "names 必须是包含 1–20 个非空工具名的数组";
    public String name() { return NAME; }
    public String description() { return "Load full MCP tool definitions by exact names from the MCP name catalog. Selected tools become callable in the next request. This does not execute them."; }
    public Permission permission() { return Permission.READ; }
    public JsonNode inputSchema() {
        var schema = new ObjectMapper().createObjectNode();
        schema.put("type", "object");
        var names = schema.putObject("properties").putObject("names");
        names.put("type", "array").put("minItems", 1).put("maxItems", 20);
        names.putObject("items").put("type", "string").put("minLength", 1);
        schema.putArray("required").add("names");
        schema.put("additionalProperties", false);
        return schema;
    }
    public McpToolRuntime.Prepared prepare(JsonNode input, McpToolRuntime runtime, Set<String> allowed, long generation) {
        var values = input == null ? null : input.get("names");
        if (input == null || !input.isObject() || input.size() != 1 || values == null || !values.isArray()
                || values.isEmpty() || values.size() > 20)
            return new McpToolRuntime.Prepared(List.of(), generation, ToolResult.failure(INVALID));
        var names = new LinkedHashSet<String>();
        for (JsonNode value : values) {
            if (!value.isTextual() || value.textValue().isBlank())
                return new McpToolRuntime.Prepared(List.of(), generation, ToolResult.failure(INVALID));
            names.add(value.textValue());
        }
        return runtime.prepare(List.copyOf(names), allowed, generation);
    }
    public ToolResult execute(JsonNode input, ToolContext context) {
        return ToolResult.failure("LoadMcpTools requires an Agent batch context.");
    }
}
