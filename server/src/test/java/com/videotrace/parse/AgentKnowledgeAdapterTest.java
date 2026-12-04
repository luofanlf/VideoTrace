package com.videotrace.parse;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.videotrace.parse.agent.AgentFrame;
import java.io.ByteArrayInputStream;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AgentKnowledgeAdapterTest {
    private final TimelineStore timeline = mock(TimelineStore.class);
    private final ChapterStore outlines = mock(ChapterStore.class);
    private final IndexService indexes = mock(IndexService.class);
    private final TaskStore tasks = mock(TaskStore.class);
    private final VideoParser parser = mock(VideoParser.class);
    private final AgentKnowledgeAdapter adapter = new AgentKnowledgeAdapter(timeline, outlines, indexes, tasks,
            parser, new ObjectMapper());
    private final TaskStore.Task task = new TaskStore.Task(7, "SUCCEEDED", null,
            "{\"durationSeconds\":120}", 3, 0, null, null, 2, "timeline", true, null, null);

    @Test void searchFusesBothChannelsAndKeepsTheChapterScope() throws Exception {
        when(outlines.outline(7)).thenReturn(List.of(chapter(0, 0, 60), chapter(1, 60, 120)));
        when(indexes.status(7, 3)).thenReturn(new IndexService.State("READY", null));
        when(indexes.embedQuery("收入")).thenReturn(List.of(0.1, 0.2));
        when(indexes.dense(eq(7L), eq(3L), anyList(), eq("timeline"), eq(List.of(0)), eq(12)))
                .thenReturn(List.of(2, 1));
        when(indexes.bm25(eq(7L), eq(3L), eq("收入"), eq(List.of(0)), eq(12))).thenReturn(List.of(1, 3));
        when(timeline.bySeq(eq(7L), eq(3L), anyCollection())).thenReturn(List.of(row(1, 0, 10), row(2, 10, 20)));

        var result = adapter.search(7, 3, "收入", List.of(0), 2);

        assertEquals(List.of(1, 2), result.stream().map(TimelineEntry::seq).toList());
        verify(indexes).dense(eq(7L), eq(3L), anyList(), eq("timeline"), eq(List.of(0)), eq(12));
        verify(indexes).bm25(eq(7L), eq(3L), eq("收入"), eq(List.of(0)), eq(12));
    }

    @Test void searchFallsBackToBm25WhenEmbeddingFails() throws Exception {
        when(outlines.outline(7)).thenReturn(List.of(chapter(0, 0, 60)));
        when(indexes.status(7, 3)).thenReturn(new IndexService.State("READY", null));
        when(indexes.embedQuery(anyString())).thenThrow(new RuntimeException("embedding offline"));
        when(indexes.bm25(eq(7L), eq(3L), eq("收入"), eq(List.of()), eq(12))).thenReturn(List.of(1));
        when(timeline.bySeq(eq(7L), eq(3L), anyCollection())).thenReturn(List.of(row(1, 0, 10)));

        var result = adapter.search(7, 3, "收入", List.of(), 8);

        assertEquals(List.of(1), result.stream().map(TimelineEntry::seq).toList());
        verify(indexes, never()).dense(anyLong(), anyLong(), anyList(), anyString(), anyList(), anyInt());
    }

    @Test void searchRejectsAnUnknownChapterBeforeTouchingTheIndex() {
        when(outlines.outline(7)).thenReturn(List.of(chapter(0, 0, 60)));
        assertThrows(IllegalArgumentException.class,
                () -> adapter.search(7, 3, "收入", List.of(1), 8));
        verifyNoInteractions(indexes);
    }

    @Test void searchFailsOnlyWhenBothChannelsFail() throws Exception {
        when(outlines.outline(7)).thenReturn(List.of(chapter(0, 0, 60)));
        when(indexes.status(7, 3)).thenReturn(new IndexService.State("READY", null));
        when(indexes.embedQuery(anyString())).thenThrow(new RuntimeException("dense offline"));
        when(indexes.bm25(anyLong(), anyLong(), anyString(), anyList(), anyInt()))
                .thenThrow(new RuntimeException("bm25 offline"));

        assertThrows(IllegalStateException.class, () -> adapter.search(7, 3, "收入", List.of(), 8));
    }

    @Test void readFramesReadsTheRowFrameWithinTheSizeLimit() throws Exception {
        var row = new TimelineEntry(1, 0, 10, "画面",
                List.of(new TimelineSource(VideoContext.Source.FRAME, "F2", 2)));
        when(timeline.bySeq(eq(7L), eq(3L), anyCollection())).thenReturn(List.of(row));
        when(tasks.frameObjectKey(7, 2)).thenReturn("frame-key");
        when(parser.openFrame("frame-key")).thenReturn(new ByteArrayInputStream(new byte[]{1, 2, 3}));

        var frames = adapter.readFrames(7, 3, List.of(1));

        assertEquals(1, frames.size());
        assertEquals(1, frames.getFirst().seq());
        assertEquals(2, frames.getFirst().evidence().frameIndex());
        assertArrayEquals(new byte[]{1, 2, 3}, frames.getFirst().jpeg());
    }

    @Test void readFramesRejectsRowsWithoutAFrame() {
        var row = new TimelineEntry(1, 0, 10, "只有语音",
                List.of(new TimelineSource(VideoContext.Source.ASR, "T1", null)));
        when(timeline.bySeq(eq(7L), eq(3L), anyCollection())).thenReturn(List.of(row));
        assertThrows(IllegalArgumentException.class, () -> adapter.readFrames(7, 3, List.of(1)));
    }

    @Test void readRangeSamplesUniformlyIncludingBothEndpoints() {
        var rows = IntStream.range(0, 10).mapToObj(i -> row(i, i * 10.0, i * 10.0 + 5)).toList();
        when(timeline.between(7, 3, 0, 100)).thenReturn(rows);

        var result = adapter.readRange(7, 3, 0, 100, 3);

        assertEquals(List.of(0, 5, 9), result.stream().map(TimelineEntry::seq).toList());
    }

    @Test void durationComesFromThePublishedSnapshotAndFallsBackToTheOutline() {
        when(tasks.task(7)).thenReturn(task);
        assertEquals(120, adapter.durationSeconds(7, 3));

        var withoutSnapshot = new TaskStore.Task(7, "SUCCEEDED", null, null, 3, 0,
                null, null, 2, "timeline", true, null, null);
        when(tasks.task(7)).thenReturn(withoutSnapshot);
        when(outlines.outline(7)).thenReturn(List.of(chapter(0, 0, 60), chapter(1, 60, 120)));
        assertEquals(120, adapter.durationSeconds(7, 3));
    }

    private static TimelineEntry row(int seq, double start, double end) {
        return new TimelineEntry(seq, start, end, "第 " + seq + " 行",
                List.of(new TimelineSource(VideoContext.Source.ASR, "T" + seq, null)));
    }

    private static VideoChapter chapter(int index, double start, double end) {
        return new VideoChapter(index, start, end, "第" + (index + 1) + "章", "摘要", List.of(), List.of());
    }
}
