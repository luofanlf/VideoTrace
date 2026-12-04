package com.videotrace.parse;

import java.io.IOException;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RetrievalServiceTest {
    private final TimelineStore timeline = mock(TimelineStore.class);
    private final ChapterStore chapters = mock(ChapterStore.class);
    private final IndexService indexes = mock(IndexService.class);
    private final TaskStore.Task task = new TaskStore.Task(0,"SUCCEEDED",null,null,0,0,null,null,1,"timeline");
    private final RetrievalService retrieval = new RetrievalService(timeline, chapters, indexes);

    @Test void timestampBypassesBothIndexesAndPreservesGaps() {
        when(timeline.at(0, 0, 2820)).thenReturn(List.of(row(94)));
        var hit = retrieval.retrieve(task, "第 47 分钟讲了什么？", RetrievalService.Mode.HYBRID_ROUTED);
        assertEquals(RetrievalRoute.EXPLICIT_TIME, hit.route());
        assertEquals(2820, hit.explicitTime());
        assertEquals(List.of(row(94)), hit.rows());
        var gap = retrieval.retrieve(task, "01:02:03 时老师如何总结全片？", RetrievalService.Mode.HYBRID_ROUTED);
        assertEquals(3723, gap.explicitTime());
        assertTrue(gap.rows().isEmpty());
        verifyNoInteractions(indexes, chapters);
    }

    @Test void durationsInOrdinaryQuestionsDoNotMasqueradeAsTimestamps() throws Exception {
        when(indexes.status(0,0)).thenReturn(new IndexService.State("FAILED", "暂时不可用"));
        var query = "为什么只给客服5分钟来挽留客户？";
        var result = retrieval.retrieve(task, query, RetrievalService.Mode.HYBRID_ROUTED);
        assertNull(result.explicitTime());
        verify(indexes).bm25(0,0,query,List.of(),12);
    }

    @Test void unavailableEmbeddingUsesLexicalRouteAndEmptyScopeMeansWholeVideo() throws Exception {
        when(indexes.status(0,0)).thenReturn(new IndexService.State("READY", null));
        when(indexes.embedQuery("某个专名")).thenThrow(new IOException());
        when(indexes.bm25(0,0,"某个专名",List.of(),12)).thenReturn(List.of(3));
        when(timeline.bySeq(eq(0L),eq(0L),anyCollection())).thenReturn(List.of(row(3)));
        var result = retrieval.retrieve(task, "某个专名", RetrievalService.Mode.HYBRID_ROUTED);
        assertTrue(result.outlineMiss());
        assertEquals(RetrievalRoute.GLOBAL_FALLBACK, result.route());
        assertFalse(result.dense());
        assertTrue(result.bm25());
        assertEquals(List.of(3), result.bm25Seqs());
        assertEquals(List.of(row(3)), result.rows());
    }

    @Test void ordinaryQuestionRoutesOnlyToMatchingChaptersThenUsesOriginalRows() throws Exception {
        var vector = List.of(0.1);
        var q = "营收为何上涨？";
        when(indexes.status(0,0)).thenReturn(new IndexService.State("READY", null));
        when(indexes.embedQuery(q)).thenReturn(vector);
        when(chapters.outline(0)).thenReturn(List.of(
                new VideoChapter(0,0,30,"团队规模","组织",List.of(),List.of("团队")),
                new VideoChapter(1,30,90,"季度营收","用户留存改善",List.of(),List.of("营收"))));
        when(indexes.dense(0,0,vector,"chapter",List.of(),3)).thenReturn(List.of(1));
        when(indexes.dense(0,0,vector,"timeline",List.of(1),12)).thenReturn(List.of(2));
        when(indexes.bm25(0,0,q,List.of(1),12)).thenReturn(List.of(2));
        when(timeline.bySeq(eq(0L),eq(0L),anyCollection())).thenReturn(List.of(row(2)));
        var result = retrieval.retrieve(task,q,RetrievalService.Mode.HYBRID_ROUTED);
        assertEquals(List.of(1), result.chapters());
        assertEquals(RetrievalRoute.CHAPTERS, result.route());
        assertFalse(result.outlineMiss());
        assertEquals(List.of(row(2)), result.ranked());
        verify(indexes,times(1)).embedQuery(q);
    }

    @ParameterizedTest
    @CsvSource({
            "简要概括整场会议的核心观点,GLOBAL_SUMMARY",
            "开场的设想和结尾的验证有什么联系？,CROSS_CHAPTER"
    })
    void broadIntentsUseBothFullVideoChannels(String query, RetrievalRoute expected) throws Exception {
        var vector = List.of(0.25);
        when(indexes.status(0, 0)).thenReturn(new IndexService.State("READY", null));
        when(indexes.embedQuery(query)).thenReturn(vector);
        when(indexes.bm25(0, 0, query, List.of(), 12)).thenReturn(List.of(2, 4));
        when(indexes.dense(0, 0, vector, "timeline", List.of(), 12)).thenReturn(List.of(3, 4));
        when(timeline.bySeq(eq(0L), eq(0L), anyCollection())).thenReturn(List.of(row(2), row(3), row(4)));

        var routed = retrieval.retrieve(task, query, RetrievalService.Mode.HYBRID_ROUTED);
        var global = retrieval.retrieve(task, query, RetrievalService.Mode.HYBRID_GLOBAL);
        assertEquals(expected, routed.route());
        assertEquals(RetrievalRoute.GLOBAL_BASELINE, global.route());
        assertFalse(routed.outlineMiss());
        assertTrue(routed.chapters().isEmpty());
        assertEquals(List.of(3, 4), routed.denseSeqs());
        assertEquals(List.of(2, 4), routed.bm25Seqs());
        assertEquals(List.of(row(4), row(2), row(3)), routed.ranked());
        assertEquals(global.ranked(), routed.ranked());
        assertEquals(global.rows(), routed.rows());
        verify(chapters, times(expected == RetrievalRoute.GLOBAL_SUMMARY ? 1 : 0)).outline(0);
        verifyNoMoreInteractions(chapters);
        verify(indexes, never()).dense(0, 0, vector, "chapter", List.of(), 3);

        var lexical = retrieval.retrieve(task, query, RetrievalService.Mode.BM25_ONLY);
        var dense = retrieval.retrieve(task, query, RetrievalService.Mode.DENSE_ONLY);
        assertEquals(RetrievalRoute.GLOBAL_BASELINE, lexical.route());
        assertEquals(RetrievalRoute.GLOBAL_BASELINE, dense.route());
        assertTrue(lexical.bm25() && !lexical.dense());
        assertTrue(dense.dense() && !dense.bm25());
        verifyNoMoreInteractions(chapters);
    }

    @Test void summaryReservesOneRealSourcePerChapterBeforeAddingOtherRelevantHits() throws Exception {
        var query = "总结全片";
        var outline = List.of(chapter(0, 0, 90), chapter(1, 90, 120), chapter(2, 120, 180));
        when(indexes.status(0, 0)).thenReturn(new IndexService.State("FAILED", null));
        when(chapters.outline(0)).thenReturn(outline);
        when(indexes.bm25(0, 0, query, List.of(), 12)).thenReturn(List.of(1, 0, 2));
        when(timeline.bySeq(eq(0L), eq(0L), anyCollection())).thenReturn(List.of(row(0), row(1), row(2), row(3)));
        when(timeline.representative(0, 0, 120, 180)).thenReturn(row(5));
        var summary = retrieval.retrieve(task, query, RetrievalService.Mode.HYBRID_ROUTED);
        assertEquals(RetrievalRoute.GLOBAL_SUMMARY, summary.route());
        assertEquals(List.of(row(1), row(0), row(2)), summary.ranked());
        assertEquals(List.of(row(0), row(1), row(3), row(5)), summary.rows());
        verify(timeline).representative(0, 0, 120, 180);
        verify(timeline, times(1)).representative(anyLong(), anyLong(), anyDouble(), anyDouble());
        assertEquals(ContextBuilder.build(task, summary, outline, query, false).evidenceRows(),
                ContextBuilder.build(task, summary, outline, query, true).evidenceRows());
    }

    @Test void longSummarySamplesBothEndsAndBoundsDatabaseReadsEvenWhenSearchReturnsNothing() throws Exception {
        var outline = new ArrayList<VideoChapter>();
        for (int i = 0; i < 40; i++) outline.add(chapter(i, i * 30, (i + 1) * 30));
        when(indexes.status(0, 0)).thenReturn(new IndexService.State("FAILED", null));
        when(chapters.outline(0)).thenReturn(outline);
        when(timeline.representative(eq(0L), eq(0L), anyDouble(), anyDouble())).thenAnswer(inv ->
                row((int) (inv.<Double>getArgument(2) / 30)));
        var summary = retrieval.retrieve(task, "概括整部视频的主要内容", RetrievalService.Mode.HYBRID_ROUTED);
        assertEquals(RetrievalRoute.GLOBAL_SUMMARY, summary.route());
        var selected = summary.rows().stream().map(TimelineEntry::seq).toList();
        assertEquals(12, selected.size());
        assertEquals(0, selected.getFirst());
        assertEquals(39, selected.getLast());
        for (int i = 1; i < selected.size(); i++) assertTrue(Set.of(3, 4).contains(selected.get(i) - selected.get(i - 1)));
        verify(timeline, times(12)).representative(anyLong(), anyLong(), anyDouble(), anyDouble());
    }

    @Test void noSourceRowMeansNoSummaryEvidenceEvenIfTheOutlineContainsDetailedClaims() throws Exception {
        when(indexes.status(0, 0)).thenReturn(new IndexService.State("MISSING", null));
        when(chapters.outline(0)).thenReturn(List.of(chapter(0, 0, 30)));
        var summary = retrieval.retrieve(task, "请概括全片", RetrievalService.Mode.HYBRID_ROUTED);
        assertTrue(summary.ranked().isEmpty());
        assertTrue(summary.rows().isEmpty());
        verify(timeline).representative(0, 0, 0, 30);
    }

    @ParameterizedTest
    @ValueSource(strings = {"我的视频有啥内容", "分析一下这段视频"})
    void visualOverviewFindsBothScenesInOneChapterEvenWithBothSearchChannelsDown(String query) throws Exception {
        var opening = new TimelineEntry(0, 0, 5, "", List.of(new TimelineSource(VideoContext.Source.FRAME, "F0", 0)));
        var closing = new TimelineEntry(1, 5, 10, "", List.of(new TimelineSource(VideoContext.Source.FRAME, "F2", 2)));
        when(chapters.outline(0)).thenReturn(List.of(chapter(0, 0, 10)));
        when(indexes.status(0, 0)).thenReturn(new IndexService.State("FAILED", null));
        when(indexes.bm25(0, 0, query, List.of(), 12)).thenThrow(new IOException());
        when(timeline.representative(0, 0, 0, 10)).thenReturn(opening);
        when(timeline.sample(0, 0, 11)).thenReturn(List.of(opening, closing));
        var result = retrieval.retrieve(task, query, RetrievalService.Mode.HYBRID_ROUTED);
        assertEquals(RetrievalRoute.GLOBAL_SUMMARY, result.route());
        assertFalse(result.bm25() || result.dense());
        assertEquals(List.of(opening, closing), result.rows());
    }

    @Test void videoWithoutOutlineStillProvidesCitableOverviewSources() {
        when(indexes.status(0, 0)).thenReturn(new IndexService.State("MISSING", null));
        when(timeline.sample(0, 0, 12)).thenReturn(List.of(row(0), row(28)));
        assertEquals(List.of(row(0), row(28)), retrieval.retrieve(task, "我上传的视频有啥",
                RetrievalService.Mode.HYBRID_ROUTED).rows());
    }

    private static VideoChapter chapter(int index, double start, double end) {
        return new VideoChapter(index, start, end, "章节" + index, "只有大纲里出现的观点", List.of());
    }

    @Test void highRankedLateRowsSurviveNeighborBudgetAndChannelRanksAreTraceable() throws Exception {
        var vector = List.of(0.3,0.4);
        var dense = List.of(90, 80, 70, 60, 50, 40, 30, 20, 10, 5, 4, 3);
        when(indexes.status(0,0)).thenReturn(new IndexService.State("READY", null));
        when(indexes.embedQuery("转折")).thenReturn(vector);
        when(indexes.dense(0,0,vector,"timeline",List.of(),12)).thenReturn(dense);
        when(indexes.bm25(0,0,"转折",List.of(),12)).thenReturn(dense);
        when(timeline.bySeq(eq(0L), eq(0L), anyCollection())).thenAnswer(inv -> {
            Collection<Integer> ids = inv.getArgument(2);
            return ids.stream().map(RetrievalServiceTest::row).toList();
        });
        var result = retrieval.retrieve(task, "转折", RetrievalService.Mode.HYBRID_GLOBAL);
        assertEquals(dense, result.ranked().stream().map(TimelineEntry::seq).toList());
        assertEquals(dense, result.denseSeqs());
        var shown = result.rows().stream().map(TimelineEntry::seq).toList();
        assertEquals(12, shown.size());
        assertTrue(shown.containsAll(dense.subList(0,8)));
        assertEquals(shown.stream().sorted().toList(), shown);
        verifyNoInteractions(chapters);
        verify(indexes).embedQuery("转折");
    }

    @Test void rrfRewardsSharedHitsWithoutUsingRawScores() {
        assertEquals(List.of(8, 2, 9), RetrievalService.fuse(List.of(2,8),List.of(8,9)));
    }

    static TimelineEntry row(int seq) {
        return new TimelineEntry(seq, seq * 30, (seq + 1) * 30, "证据" + seq,
                List.of(new TimelineSource(VideoContext.Source.ASR, "T" + seq, null)));
    }
}
