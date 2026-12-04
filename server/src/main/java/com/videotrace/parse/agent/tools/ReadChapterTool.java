package com.videotrace.parse.agent.tools;

import com.videotrace.parse.VideoChapter;
import com.videotrace.parse.agent.AgentKnowledge;
import com.videotrace.parse.agent.AgentTool;
import com.videotrace.parse.agent.AgentToolCall;
import com.videotrace.parse.agent.AgentToolResult;
import java.util.LinkedHashMap;
import java.util.List;
import org.springframework.stereotype.Component;

/** Reads only the published outline of one chapter, not its raw rows. */
@Component
public class ReadChapterTool implements AgentTool {
    private final AgentKnowledge knowledge;

    public ReadChapterTool(AgentKnowledge knowledge) {
        this.knowledge = knowledge;
    }

    @Override
    public String name() {
        return "read_chapter";
    }

    @Override
    public String description() {
        return "读取一章的标题、时段、摘要和关键词。参数：chapterIndex（必填，0 起）。"
                + "不返回整章原文；需要原文时再调用 read_range。";
    }

    @Override
    public AgentToolResult execute(AgentToolCall call) {
        if (call.hasArg("startSeconds") || call.hasArg("endSeconds") || call.hasArg("query"))
            throw new IllegalArgumentException("read_chapter 只接受 chapterIndex");
        int index = call.requiredIntArg("chapterIndex", 0, Integer.MAX_VALUE);
        VideoChapter chapter = knowledge.chapter(call.taskId(), index);
        if (chapter == null) throw new IllegalArgumentException("找不到第 " + (index + 1) + " 章");
        String title = chapter.title() == null || chapter.title().isBlank() ? "未命名章节" : chapter.title();
        String summary = "第" + (index + 1) + "章（chapterIndex=" + index + "）《" + title + "》"
                + AgentToolSupport.clock(chapter.startSeconds()) + "–" + AgentToolSupport.clock(chapter.endSeconds())
                + "，摘要 " + clip(chapter.summary(), 120) + "；需要原文请用 read_range";

        var data = new LinkedHashMap<String, Object>();
        data.put("index", index);
        data.put("title", title);
        data.put("startSeconds", chapter.startSeconds());
        data.put("endSeconds", chapter.endSeconds());
        data.put("summary", chapter.summary());
        data.put("keywords", chapter.keywords());
        data.put("sections", chapter.sections().size());
        return new AgentToolResult(summary, List.of(), List.of(), data);
    }

    private static String clip(String text, int limit) {
        if (text == null) return "";
        String value = text.strip();
        return value.length() <= limit ? value : value.substring(0, Math.max(0, limit - 1)) + "…";
    }
}
