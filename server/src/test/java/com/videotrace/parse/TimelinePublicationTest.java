package com.videotrace.parse;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TimelinePublicationTest {
    private static DeepSeekSettings settings() {
        return new DeepSeekSettings("fake",URI.create("https://api.deepseek.com"),"",120,12,0.4,2);
    }

    @Test void preservesThirtySecondSpeechAndAssignsBoundaryFramesOnlyOnce() {
        var frames = List.of(new VideoParser.Frame(2,"f0"),new VideoParser.Frame(9,"f1"),
                new VideoParser.Frame(30,"f2"),new VideoParser.Frame(65,"f3"));
        var context = VideoContext.from(frames,List.of(new VideoParser.Segment(0,30,"第一段"),
                new VideoParser.Segment(30,60,"第二段")));
        var rows = TimelineAssembler.assemble(70,context,10);
        assertEquals(3,rows.size());
        assertEquals("第一段",rows.get(0).text());
        assertEquals(List.of("T0","F0","F1"),rows.get(0).src().stream().map(TimelineSource::id).toList());
        assertEquals("第二段",rows.get(1).text());
        assertEquals(List.of("T1","F2"),rows.get(1).src().stream().map(TimelineSource::id).toList());
        assertEquals(30,rows.get(1).startSeconds());
        assertEquals(60,rows.get(2).startSeconds());
        assertEquals(70,rows.get(2).endSeconds());
        assertEquals("",rows.get(2).text());
        assertEquals(List.of("F3"),rows.get(2).src().stream().map(TimelineSource::id).toList());
    }

    @Test void batchesPreserveFullDurationAndBoundThePrompt() {
        var rows = new java.util.ArrayList<TimelineEntry>();
        var source = List.of(new TimelineSource(VideoContext.Source.ASR,"T0",null));
        for(int i=0;i<240;i++) rows.add(new TimelineEntry(i,i*30,(i+1)*30,"某段台词",source));
        var batches = OutlineGenerator.batches(rows,7200,300,6000);
        assertEquals(24,batches.size());
        assertEquals(0,batches.getFirst().start());
        assertEquals(7200,batches.getLast().end());
        for(int i=1;i<batches.size();i++) assertEquals(batches.get(i-1).end(),batches.get(i).start());
    }

    @Test void silentVideoNeedsNoModelAndRepairsUseIndependentCheckpoints() throws Exception {
        var json = new ObjectMapper();
        var chat = mock(DeepSeekChat.class);
        var outline = new OutlineGenerator(chat,json,settings());
        assertEquals(9,outline.generate(1,1,9,List.of()).getFirst().endSeconds());
        verifyNoInteractions(chat);
        var row = new TimelineEntry(0,0,9,"讲解图表",List.of(new TimelineSource(VideoContext.Source.ASR,"T0",null)));
        when(chat.ask(anyLong(),anyLong(),anyString(),anyString(),anyString(),anyList())).thenReturn(json.createObjectNode());
        var chapters = outline.generate(1,1,9,List.of(row));
        assertEquals(1,chapters.size());
        assertTrue(chapters.getFirst().title().contains("自动分段"));
        verify(chat).ask(eq(1L),eq(1L),eq("outline-b-0-repair"),anyString(),anyString(),anyList());
        verify(chat).ask(eq(1L),eq(1L),eq("outline-r-0-repair"),anyString(),anyString(),anyList());
    }

    @Test void usableModelOutlineHasValidatedCoverageAndKeywords() throws Exception {
        var json = new ObjectMapper();
        var chat = mock(DeepSeekChat.class);
        var map = json.readTree("""
                {"summary":"比较两年增长","keywords":["收入","季度","增长"]}
                """);
        var reduce = json.readTree("""
                {"chapters":[{"firstBatch":0,"lastBatch":0,"title":"季度增长","summary":"比较两年增长","keywords":["收入","季度","增长"]}]}
                """);
        when(chat.ask(eq(3L),eq(2L),eq("outline-b-0"),anyString(),anyString(),anyList())).thenReturn(map);
        when(chat.ask(eq(3L),eq(2L),eq("outline-r-0"),anyString(),anyString(),anyList())).thenReturn(reduce);
        var row = new TimelineEntry(0,3,8,"比较两年增长",List.of(new TimelineSource(VideoContext.Source.ASR,"T0",null)));
        var chapter = new OutlineGenerator(chat,json,settings()).generate(3,2,10,List.of(row)).getFirst();
        assertEquals("季度增长",chapter.title());
        assertEquals(0,chapter.startSeconds());
        assertEquals(10,chapter.endSeconds());
        assertEquals(List.of("收入","季度","增长"),chapter.keywords());
    }

    @Test void versionsSeparateSamplingPlans() {
        assertTrue(settings().version().startsWith("tl-v1-"));
        var changed = new DeepSeekSettings("fake",URI.create("https://api.deepseek.com"),"",3,1,0.4,2);
        assertNotEquals(settings().version(), changed.version());
    }
}
