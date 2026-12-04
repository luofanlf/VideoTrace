package com.videotrace.parse.agent;

/** One phase of the bounded ReAct trace. */
public enum StepType {
    PLAN,
    TOOL,
    OBSERVE,
    FINAL,
    FALLBACK
}
