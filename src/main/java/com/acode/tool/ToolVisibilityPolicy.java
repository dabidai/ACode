package com.acode.tool;

import com.acode.mcp.*;
import com.acode.skill.SkillRuntime;
import java.util.*;

/** Business eligibility first, schema exposure second. Neither loading nor discovery grants authority. */
public final class ToolVisibilityPolicy {
    private ToolVisibilityPolicy() {}
    public record View(List<Tool> tools, Set<String> candidates, String catalog) {}
    public static List<Tool> eligible(ToolRegistry registry, boolean plan, SkillRuntime.Snapshot skill, Set<String> ceiling) {
        return registry.availableList().stream()
                .filter(tool -> !LoadMcpToolsTool.NAME.equals(tool.name()))
                .filter(tool -> plan ? tool.permission() == Permission.READ || tool.name().equals("ExitPlanMode")
                        : !tool.name().equals("ExitPlanMode"))
                .filter(tool -> skill == null || skill.allows(tool.name()))
                .filter(tool -> ceiling == null || ceiling.contains(tool.name())).toList();
    }
    public static View expose(ToolRegistry registry, List<Tool> eligible, McpToolRuntime runtime) {
        var candidates = eligible.stream().filter(tool -> tool.origin() == ToolOrigin.MCP).toList();
        var names = candidates.stream().map(Tool::name).collect(java.util.stream.Collectors.toUnmodifiableSet());
        if (!runtime.enabled()) return new View(eligible, names, "");
        var loaded = runtime.loadedNames();
        var visible = new ArrayList<>(eligible.stream()
                .filter(tool -> tool.origin() != ToolOrigin.MCP || loaded.contains(tool.name())).toList());
        Tool loader = registry.available(LoadMcpToolsTool.NAME);
        boolean discover = !candidates.isEmpty() && runtime.discoveryAllowed() && loader != null;
        if (discover) visible.add(loader);
        return new View(List.copyOf(visible), names, discover ? McpToolCatalog.render(candidates) : "");
    }
    /** Propagate explicit prohibitions separately from business allowlists. */
    public static boolean discoveryAllowed(ToolRegistry registry, McpToolRuntime runtime) {
        return runtime.discoveryAllowed() && !registry.isDisabled(LoadMcpToolsTool.NAME);
    }
}
