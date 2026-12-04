package com.videotrace.parse.agent;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * The switch and hard limits for the bounded ReAct path.
 *
 * <p>It is deliberately not wired into {@code ConversationService} yet: M0 only provides the
 * switch and budget. While {@link #enabled()} is false, {@code /ask} keeps using the existing
 * one-shot {@code QaService} path.
 */
@Component
public class AgentSettings {
    private final boolean enabled;
    private final boolean framesEnabled;
    private final AgentBudget.Limits limits;

    public AgentSettings(boolean enabled, int maxIterations, int maxToolCalls, int maxFrames, int deadlineSeconds) {
        this(enabled, maxIterations, maxToolCalls, maxFrames, deadlineSeconds, true);
    }

    @Autowired
    public AgentSettings(
            @Value("${videotrace.qa.agent.enabled:${VT_QA_AGENT:false}}") boolean enabled,
            @Value("${videotrace.qa.agent.max-iterations:${VT_QA_AGENT_MAX_ITERATIONS:3}}") int maxIterations,
            @Value("${videotrace.qa.agent.max-tool-calls:${VT_QA_AGENT_MAX_TOOL_CALLS:3}}") int maxToolCalls,
            @Value("${videotrace.qa.agent.max-frames:${VT_QA_AGENT_MAX_FRAMES:2}}") int maxFrames,
            @Value("${videotrace.qa.agent.deadline-seconds:${VT_QA_AGENT_DEADLINE_SECONDS:20}}") int deadlineSeconds,
            @Value("${videotrace.qa.agent.frames-enabled:${VT_QA_AGENT_FRAMES:true}}") boolean framesEnabled) {
        this.enabled = enabled;
        this.framesEnabled = framesEnabled;
        this.limits = AgentBudget.Limits.of(maxIterations, maxToolCalls, maxFrames, deadlineSeconds);
    }

    public boolean enabled() { return enabled; }

    public boolean framesEnabled() { return framesEnabled; }

    public AgentBudget.Limits limits() { return limits; }

    public AgentBudget newBudget() { return new AgentBudget(limits); }
}
