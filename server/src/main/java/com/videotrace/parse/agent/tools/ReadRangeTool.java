package com.videotrace.parse.agent.tools;

import com.videotrace.parse.agent.AgentKnowledge;
import com.videotrace.parse.agent.AgentTool;
import com.videotrace.parse.agent.AgentToolCall;
import com.videotrace.parse.agent.AgentToolResult;
import com.videotrace.parse.agent.TimeRange;
import java.util.LinkedHashMap;
import java.util.List;
import org.springframework.stereotype.Component;

/** Chronological reading of one time range, the only tool that accepts arbitrary seconds. */
@Component
public class ReadRangeTool implements AgentTool {
    private static final double MAX_SPAN_SECONDS = 600;

    private final AgentKnowledge knowledge;

    public ReadRangeTool(AgentKnowledge knowledge) {
        this.knowledge = knowledge;
    }

    @Override
    public String name() {
        return "read_range";
    }

    @Override
    public String description() {
        return "按时间精读一个区间。参数：startSeconds、endSeconds（必填，秒）、"
                + "maxRows（1–6，默认 6）、sources（ASR/OCR/FRAME）。越界时由服务端裁剪；"
                + "单次跨度超过 10 分钟会截断。不接受章节参数。";
    }

    @Override
    public AgentToolResult execute(AgentToolCall call) {
        if (call.hasArg("chapters") || call.hasArg("chapterIndex"))
            throw new IllegalArgumentException("read_range 不接受章节参数，请用 search 或 read_chapter");
        double requestedStart = call.requiredDoubleArg("startSeconds", -1_000_000_000, 1_000_000_000);
        double requestedEnd = call.requiredDoubleArg("endSeconds", -1_000_000_000, 1_000_000_000);
        int maxRows = call.intArg("maxRows", 6, 1, 6);
        var sources = AgentToolSupport.sources(call);

        double duration = knowledge.durationSeconds(call.taskId(), call.generation());
        if (!Double.isFinite(duration) || duration <= 0)
            throw new IllegalArgumentException("当前视频时长不可用");
        double start = Math.max(0, Math.min(requestedStart, duration));
        double end = Math.max(0, Math.min(requestedEnd, duration));
        if (end <= start) throw new IllegalArgumentException("时间区间为空或超出视频时长");

        boolean truncated = end - start > MAX_SPAN_SECONDS;
        if (truncated) end = Math.min(duration, start + MAX_SPAN_SECONDS);

        var rows = AgentToolSupport.filterSources(
                knowledge.readRange(call.taskId(), call.generation(), start, end, maxRows), sources);
        var evidence = AgentToolSupport.evidence(rows);
        String summary = "阅读 " + AgentToolSupport.clock(start) + "–" + AgentToolSupport.clock(end)
                + " 返回 " + evidence.size() + " 行" + (truncated ? "（跨度超过 10 分钟，已截断）" : "");

        var data = new LinkedHashMap<String, Object>();
        data.put("startSeconds", start);
        data.put("endSeconds", end);
        data.put("maxRows", maxRows);
        data.put("truncated", truncated);
        data.put("rows", evidence.size());
        return new AgentToolResult(summary, evidence, List.of(new TimeRange(start, end)), data);
    }
}
