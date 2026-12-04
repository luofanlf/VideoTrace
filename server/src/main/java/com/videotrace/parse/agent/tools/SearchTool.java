package com.videotrace.parse.agent.tools;

import com.videotrace.parse.VideoChapter;
import com.videotrace.parse.agent.AgentKnowledge;
import com.videotrace.parse.agent.AgentTool;
import com.videotrace.parse.agent.AgentToolCall;
import com.videotrace.parse.agent.AgentToolResult;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/** Hybrid timeline search scoped by chapter or the whole video. */
@Component
public class SearchTool implements AgentTool {
    private final AgentKnowledge knowledge;

    public SearchTool(AgentKnowledge knowledge) {
        this.knowledge = knowledge;
    }

    @Override
    public String name() {
        return "search";
    }

    @Override
    public String description() {
        return "按主题做混合检索。参数：query（必填）、chapters（0 起章节号数组，最多 2 章）、"
                + "scope（省略或 \"all\"，与 chapters 二选一）、sources（ASR/OCR/FRAME）、topK（1–8，默认 8）。"
                + "不接受时间范围；按时间精读请用 read_range。";
    }

    @Override
    public AgentToolResult execute(AgentToolCall call) {
        if (call.hasArg("startSeconds") || call.hasArg("endSeconds"))
            throw new IllegalArgumentException("search 不接受时间范围，请用 read_range");
        String query = call.stringArg("query");
        var chapters = call.intListArg("chapters").stream().distinct().toList();
        String scope = call.optionalStringArg("scope");
        if (!chapters.isEmpty() && scope != null)
            throw new IllegalArgumentException("chapters 与 scope 只能二选一");
        if (scope != null && !"all".equalsIgnoreCase(scope))
            throw new IllegalArgumentException("scope 只接受 \"all\"");
        if (chapters.size() > 2) throw new IllegalArgumentException("chapters 最多选择 2 章");
        int topK = call.intArg("topK", 8, 1, 8);
        var sources = AgentToolSupport.sources(call);

        var outline = knowledge.outline(call.taskId());
        if (!chapters.isEmpty()) {
            var valid = outline.stream().map(VideoChapter::index).collect(Collectors.toSet());
            if (!valid.containsAll(chapters))
                throw new IllegalArgumentException("章节编号超出当前视频范围");
        }

        var rows = AgentToolSupport.filterSources(
                knowledge.search(call.taskId(), call.generation(), query, chapters, topK), sources);
        var evidence = AgentToolSupport.evidence(rows);
        var coverage = AgentToolSupport.coverage(rows);
        String scopeLabel = AgentToolSupport.chaptersLabel(chapters);
        String seqs = evidence.stream().limit(8).map(ref -> "#" + ref.seq())
                .collect(Collectors.joining("、"));
        String summary = evidence.isEmpty()
                ? "检索「" + query + "」（" + scopeLabel + "）未命中行"
                : "检索「" + query + "」（" + scopeLabel + "）命中 " + evidence.size()
                        + " 行（" + seqs + "）；需要相邻上下文时用 read_range";

        var data = new LinkedHashMap<String, Object>();
        data.put("query", query);
        data.put("chapters", chapters);
        data.put("scope", scope == null ? "all" : scope);
        data.put("topK", topK);
        data.put("rows", evidence.size());
        return new AgentToolResult(summary, evidence, coverage, data);
    }
}
