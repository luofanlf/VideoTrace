package com.videotrace.parse.agent.tools;

import com.videotrace.parse.TimelineEntry;
import com.videotrace.parse.TimelineSource;
import com.videotrace.parse.VideoChapter;
import com.videotrace.parse.VideoContext;
import com.videotrace.parse.agent.AgentFrame;
import com.videotrace.parse.agent.AgentKnowledge;
import com.videotrace.parse.agent.AgentToolCall;
import com.videotrace.parse.agent.EvidenceRef;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class AgentToolsTest {
    private final FakeKnowledge knowledge = new FakeKnowledge();

    @Test void searchReturnsRowsAndRejectsMixedOrInvalidScope() {
        knowledge.searchRows = List.of(row(7, 10, 20, "第三季度收入增长", VideoContext.Source.ASR),
                row(8, 20, 30, "图表", VideoContext.Source.FRAME));
        var tool = new SearchTool(knowledge);
        var result = tool.execute(call(Map.of("query", "收入", "chapters", List.of(0), "topK", 5)));

        assertEquals(List.of(0), knowledge.lastChapters);
        assertEquals(5, knowledge.lastTopK);
        assertEquals(List.of(7, 8), result.evidence().stream().map(ref -> ref.seq()).toList());
        assertEquals(2, result.coverage().size());
        assertTrue(result.summary().contains("命中 2 行"));
        assertTrue(result.summary().contains("第1章"));
        assertEquals(2, result.data().get("rows"));

        assertThrows(IllegalArgumentException.class, () -> tool.execute(call(Map.of(
                "query", "收入", "chapters", List.of(0), "scope", "all"))));
        assertThrows(IllegalArgumentException.class, () -> tool.execute(call(Map.of(
                "query", "收入", "topK", 9))));
        assertThrows(IllegalArgumentException.class, () -> tool.execute(call(Map.of(
                "query", "收入", "chapters", List.of(9)))));
        assertThrows(IllegalArgumentException.class, () -> tool.execute(call(Map.of(
                "query", "收入", "scope", "chapters"))));
        assertThrows(IllegalArgumentException.class, () -> tool.execute(call(Map.of(
                "query", "收入", "sources", List.of("PDF")))));
        assertThrows(IllegalArgumentException.class, () -> tool.execute(call(Map.of(
                "query", "收入", "startSeconds", 10))));
    }

    @Test void searchSourceFilterKeepsOnlyMatchingRows() {
        knowledge.searchRows = List.of(row(7, 10, 20, "语音", VideoContext.Source.ASR),
                row(8, 20, 30, "画面", VideoContext.Source.FRAME));
        var result = new SearchTool(knowledge).execute(call(Map.of(
                "query", "收入", "sources", List.of("ASR"))));
        assertEquals(List.of(7), result.evidence().stream().map(ref -> ref.seq()).toList());
    }

    @Test void readRangeClampsAndTruncatesLongSpans() {
        knowledge.duration = 1_200;
        knowledge.rangeRows = List.of(row(7, 10, 20, "第一段", VideoContext.Source.ASR));
        var tool = new ReadRangeTool(knowledge);
        var result = tool.execute(call(Map.of("startSeconds", 0, "endSeconds", 2_000, "maxRows", 4)));

        assertEquals(0, knowledge.lastStart);
        assertEquals(600, knowledge.lastEnd);
        assertEquals(4, knowledge.lastMaxRows);
        assertEquals(true, result.data().get("truncated"));
        assertEquals(1, result.evidence().size());
        assertEquals(1, result.coverage().size());
        assertEquals(0.0, result.coverage().getFirst().startSeconds());
        assertEquals(600.0, result.coverage().getFirst().endSeconds());

        assertThrows(IllegalArgumentException.class, () -> tool.execute(call(Map.of(
                "startSeconds", 1_300, "endSeconds", 1_400))));
        assertThrows(IllegalArgumentException.class, () -> tool.execute(call(Map.of(
                "startSeconds", 10, "endSeconds", 10))));
        assertThrows(IllegalArgumentException.class, () -> tool.execute(call(Map.of(
                "startSeconds", 10, "endSeconds", 20, "chapters", List.of(0)))));
    }

    @Test void readChapterReturnsOnlyTheOutline() {
        knowledge.chapter = new VideoChapter(1, 60, 120, "收入拆解", "讨论收入结构", List.of(),
                List.of("收入", "结构"));
        var result = new ReadChapterTool(knowledge).execute(call(Map.of("chapterIndex", 1)));

        assertTrue(result.summary().contains("第2章"));
        assertTrue(result.summary().contains("chapterIndex=1"));
        assertTrue(result.summary().contains("收入拆解"));
        assertTrue(result.evidence().isEmpty());
        assertTrue(result.coverage().isEmpty());
        assertEquals(List.of("收入", "结构"), result.data().get("keywords"));
        assertEquals(0, result.data().get("sections"));

        assertThrows(IllegalArgumentException.class, () -> new ReadChapterTool(knowledge).execute(call(Map.of(
                "chapterIndex", 1, "startSeconds", 10))));
        knowledge.chapter = null;
        assertThrows(IllegalArgumentException.class,
                () -> new ReadChapterTool(knowledge).execute(call(Map.of("chapterIndex", 2))));
    }

    @Test void readFramesReturnsImagesAndRejectsTooManyRows() {
        knowledge.frames = List.of(new AgentFrame(new EvidenceRef(7, 10, 20, "画面",
                Set.of(VideoContext.Source.FRAME), 2), new byte[]{1, 2, 3}));
        var tool = new ReadFramesTool(knowledge);
        var result = tool.execute(call(Map.of("seqs", List.of(7), "reason", "确认颜色")));
        assertEquals(1, result.frames().size());
        assertEquals(7, result.frames().getFirst().seq());
        assertEquals(List.of(7), knowledge.lastFrameSeqs);
        assertTrue(result.summary().contains("1 张"));
        assertEquals("确认颜色", result.data().get("reason"));
        assertThrows(IllegalArgumentException.class, () -> tool.execute(call(Map.of(
                "seqs", List.of(1, 2, 3)))));
        assertThrows(IllegalArgumentException.class, () -> tool.execute(call(Map.of("seqs", List.of()))));
    }

    @Test void toolNamesAreTheWhitelistNames() {
        assertEquals("search", new SearchTool(knowledge).name());
        assertEquals("read_range", new ReadRangeTool(knowledge).name());
        assertEquals("read_chapter", new ReadChapterTool(knowledge).name());
        assertFalse(new SearchTool(knowledge).description().isBlank());
        assertFalse(new ReadRangeTool(knowledge).description().isBlank());
        assertFalse(new ReadChapterTool(knowledge).description().isBlank());
    }

    private static AgentToolCall call(Map<String, Object> args) {
        return new AgentToolCall(7, 3, "问题", args);
    }

    private static TimelineEntry row(int seq, double start, double end, String text, VideoContext.Source source) {
        return new TimelineEntry(seq, start, end, text,
                List.of(new TimelineSource(source, source.name() + seq, source == VideoContext.Source.FRAME ? seq : null)));
    }

    private static final class FakeKnowledge implements AgentKnowledge {
        private List<TimelineEntry> searchRows = List.of();
        private List<TimelineEntry> rangeRows = List.of();
        private VideoChapter chapter;
        private double duration = 120;
        private List<Integer> lastChapters = List.of();
        private List<Integer> lastFrameSeqs = List.of();
        private List<AgentFrame> frames = List.of();
        private int lastTopK;
        private double lastStart;
        private double lastEnd;
        private int lastMaxRows;

        @Override
        public List<TimelineEntry> search(long taskId, long generation, String query, List<Integer> chapters, int topK) {
            lastChapters = new ArrayList<>(chapters);
            lastTopK = topK;
            return searchRows;
        }

        @Override
        public List<TimelineEntry> readRange(long taskId, long generation, double startSeconds, double endSeconds,
                                             int maxRows) {
            lastStart = startSeconds;
            lastEnd = endSeconds;
            lastMaxRows = maxRows;
            return rangeRows;
        }

        @Override
        public List<VideoChapter> outline(long taskId) {
            return List.of(new VideoChapter(0, 0, 60, "开头", "开场", List.of(), List.of()),
                    new VideoChapter(1, 60, 120, "结尾", "收尾", List.of(), List.of()));
        }

        @Override
        public List<AgentFrame> readFrames(long taskId, long generation, List<Integer> seqs) {
            lastFrameSeqs = new ArrayList<>(seqs);
            return frames;
        }

        @Override
        public VideoChapter chapter(long taskId, int index) {
            return chapter;
        }

        @Override
        public double durationSeconds(long taskId, long generation) {
            return duration;
        }
    }
}
