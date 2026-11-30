package com.videotrace.parse;

import java.io.IOException;
import java.util.*;
import org.junit.jupiter.api.Test;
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
        assertEquals(2820, hit.explicitTime());
        assertEquals(List.of(row(94)), hit.rows());
        var gap = retrieval.retrieve(task, "01:02:03 的画面呢？", RetrievalService.Mode.HYBRID_ROUTED);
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
        assertFalse(result.outlineMiss());
        assertEquals(List.of(row(2)), result.ranked());
        verify(indexes,times(1)).embedQuery(q);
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
