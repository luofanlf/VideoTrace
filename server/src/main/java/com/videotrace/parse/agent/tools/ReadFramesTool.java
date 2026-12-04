package com.videotrace.parse.agent.tools;

import com.videotrace.parse.agent.AgentFrame;
import com.videotrace.parse.agent.AgentKnowledge;
import com.videotrace.parse.agent.AgentTool;
import com.videotrace.parse.agent.AgentToolCall;
import com.videotrace.parse.agent.AgentToolResult;
import com.videotrace.parse.agent.EvidenceRef;
import com.videotrace.parse.agent.TimeRange;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import org.springframework.stereotype.Component;

/** Fetch up to two original frames after the text retrieval has located the candidate rows. */
@Component
public class ReadFramesTool implements AgentTool {
    private final AgentKnowledge knowledge;

    public ReadFramesTool(AgentKnowledge knowledge) {
        this.knowledge = knowledge;
    }

    @Override
    public String name() {
        return "read_frames";
    }

    @Override
    public String description() {
        return "查看命中行的原始画面，用于确认图表、颜色、动作或屏幕文字。参数：seqs（必填，1–2 个行号数组）、"
                + "reason（可选，说明要看什么）。最多返回 2 张 JPEG；看过画面后引用对应行号。";
    }

    @Override
    public AgentToolResult execute(AgentToolCall call) {
        var seqs = call.intListArg("seqs").stream().distinct().toList();
        if (seqs.isEmpty()) throw new IllegalArgumentException("seqs 不能为空");
        if (seqs.size() > 2) throw new IllegalArgumentException("seqs 最多 2 行");
        String reason = call.optionalStringArg("reason");
        var frames = knowledge.readFrames(call.taskId(), call.generation(), seqs);
        var evidence = frames.stream().map(AgentFrame::evidence).toList();
        var coverage = evidence.stream().map(EvidenceRef::range).distinct().toList();
        String summary = "查看原帧 " + evidence.stream().map(ref -> "#" + ref.seq())
                .collect(java.util.stream.Collectors.joining("、"))
                + "（" + frames.size() + " 张）" + (reason == null ? "" : "：" + clip(reason, 80));

        var data = new LinkedHashMap<String, Object>();
        data.put("seqs", seqs);
        data.put("reason", reason);
        var metadata = new ArrayList<LinkedHashMap<String, Object>>();
        for (var frame : frames) {
            var item = new LinkedHashMap<String, Object>();
            item.put("seq", frame.seq());
            item.put("time", frame.timeSeconds());
            item.put("frameIndex", frame.evidence().frameIndex());
            metadata.add(item);
        }
        data.put("frames", metadata);
        return new AgentToolResult(summary, evidence, coverage, data, frames);
    }

    private static String clip(String text, int limit) {
        if (text == null) return "";
        String value = text.strip();
        return value.length() <= limit ? value : value.substring(0, Math.max(0, limit - 1)) + "…";
    }
}
