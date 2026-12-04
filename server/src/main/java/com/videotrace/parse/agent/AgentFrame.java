package com.videotrace.parse.agent;

import java.util.Objects;

/** One JPEG fetched for the model, paired with the timeline row it may cite. */
public record AgentFrame(EvidenceRef evidence, byte[] jpeg) {
    public AgentFrame {
        Objects.requireNonNull(evidence, "evidence");
        if (evidence.frameIndex() == null) throw new IllegalArgumentException("原帧缺少画面编号");
        if (jpeg == null || jpeg.length == 0) throw new IllegalArgumentException("原帧为空");
    }

    public int seq() { return evidence.seq(); }

    public double timeSeconds() { return evidence.startSeconds(); }
}
