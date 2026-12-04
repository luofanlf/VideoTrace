package com.videotrace.parse.agent;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/** Immutable whitelist of the tools the model may select. */
@Component
public class AgentToolRegistry {
    private final Map<String, AgentTool> tools;

    public AgentToolRegistry(List<AgentTool> tools) {
        this(tools, true);
    }

    @Autowired
    public AgentToolRegistry(AgentSettings settings, List<AgentTool> tools) {
        this(tools, settings.framesEnabled());
    }

    private AgentToolRegistry(List<AgentTool> tools, boolean framesEnabled) {
        var byName = new LinkedHashMap<String, AgentTool>();
        for (var tool : Objects.requireNonNull(tools, "tools")) {
            String name = tool.name();
            if (name == null || name.isBlank()) throw new IllegalStateException("Agent 工具名不能为空");
            if (!framesEnabled && "read_frames".equals(name)) continue;
            if (byName.putIfAbsent(name, tool) != null) throw new IllegalStateException("Agent 工具名重复：" + name);
        }
        var sorted = new LinkedHashMap<String, AgentTool>();
        byName.keySet().stream().sorted().forEach(name -> sorted.put(name, byName.get(name)));
        this.tools = Collections.unmodifiableMap(sorted);
    }

    public Optional<AgentTool> find(String name) {
        return Optional.ofNullable(tools.get(name));
    }

    public List<AgentTool> tools() {
        return List.copyOf(tools.values());
    }

    public List<String> names() {
        return List.copyOf(tools.keySet());
    }
}
