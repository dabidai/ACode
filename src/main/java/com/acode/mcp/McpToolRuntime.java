package com.acode.mcp;

import com.acode.conversation.Conversation;
import com.acode.tool.ToolResult;
import java.util.*;

/** Conversation-owned state. Every read/write uses the Conversation monitor, never a second lock. */
public final class McpToolRuntime {
    private final Conversation conversation;
    private final Set<String> loaded = new LinkedHashSet<>();
    private long generation;
    private boolean enabled = true;
    private boolean discoveryAllowed = true;

    public McpToolRuntime(Conversation conversation) {
        this.conversation = conversation;
        conversation.addClearHook(() -> { loaded.clear(); generation++; });
        // Compaction keeps loaded definitions, but invalidates any in-flight preparation.
        conversation.addRebuildListener(ignored -> { synchronized (conversation) { generation++; } });
    }
    public void setEnabled(boolean enabled) { synchronized (conversation) { this.enabled = enabled; } }
    public boolean enabled() { synchronized (conversation) { return enabled; } }
    public void setDiscoveryAllowed(boolean allowed) { synchronized (conversation) { discoveryAllowed = allowed; } }
    public boolean discoveryAllowed() { synchronized (conversation) { return discoveryAllowed; } }
    public long generation() { synchronized (conversation) { return generation; } }
    public Set<String> loadedNames() { synchronized (conversation) { return Set.copyOf(loaded); } }
    public record Prepared(List<String> names, long generation, ToolResult result) {
        public Prepared { names = List.copyOf(names); }
    }
    public Prepared prepare(List<String> names, Set<String> allowed, long requestGeneration) {
        synchronized (conversation) {
            for (String name : names) if (!allowed.contains(name))
                return new Prepared(List.of(), requestGeneration, ToolResult.failure("工具不可加载：" + name));
            return new Prepared(names, requestGeneration, ToolResult.success("已加载，下轮可用：" + String.join("、", names)));
        }
    }
    /** Called in the same transaction as batch history/Skill commit. */
    public ToolResult commit(Prepared prepared, Set<String> allowed, long epoch, boolean cancelled) {
        synchronized (conversation) {
            if (prepared.result().isError()) return prepared.result();
            if (cancelled || epoch != conversation.currentEpoch() || prepared.generation() != generation)
                return ToolResult.failure("加载已失效，请重新加载");
            for (String name : prepared.names()) if (!allowed.contains(name))
                return ToolResult.failure("工具不可加载：" + name);
            loaded.addAll(prepared.names());
            return prepared.result();
        }
    }
}
