package com.videotrace.parse;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TimelineQaControllerTest {
    private final TaskStore tasks = mock(TaskStore.class);
    private final DeepSeekSettings settings = mock(DeepSeekSettings.class);
    private final RetrievalService retrieval = mock(RetrievalService.class);
    private final QaService qa = mock(QaService.class);
    private final IndexService indexes = mock(IndexService.class);

    private ParseController api(boolean debug) {
        return new ParseController(tasks, new ObjectMapper(), mock(VideoParser.class), settings,
                mock(ChapterStore.class), mock(TimelineStore.class), retrieval, qa, indexes, debug);
    }

    private TaskStore.Task task(String status, String pipeline) {
        return new TaskStore.Task(4,status,null,null,3,0,null,null,1,pipeline);
    }

    @Test void routesOnlyPublishedTimelineAndRejectsBlankQuestions() {
        var api = api(false);
        var question = new ParseController.Question("发生了什么？", null);
        assertEquals(400, assertThrows(ResponseStatusException.class,
                () -> api.ask(4,new ParseController.Question(" ", null))).getStatusCode().value());
        assertEquals(404, assertThrows(ResponseStatusException.class,() -> api.ask(4,question)).getStatusCode().value());
        when(tasks.taskMetadata(4)).thenReturn(task("SUCCEEDED","legacy"),task("RUNNING","timeline"),task("SUCCEEDED","timeline"));
        assertEquals(409, assertThrows(ResponseStatusException.class,() -> api.ask(4,question)).getStatusCode().value());
        assertEquals(409, assertThrows(ResponseStatusException.class,() -> api.ask(4,question)).getStatusCode().value());
        assertEquals(503, assertThrows(ResponseStatusException.class,() -> api.ask(4,question)).getStatusCode().value());
        verifyNoInteractions(qa);
    }

    @Test void completedTaskCanQueryWithFailedDenseIndex() {
        var published = task("SUCCEEDED","timeline");
        when(tasks.taskMetadata(4)).thenReturn(published);
        when(settings.configured()).thenReturn(true);
        when(settings.deepSeek()).thenReturn(true);
        var api = api(false);
        var expected = new IndexService.State("FAILED","索引服务暂不可用");
        when(indexes.status(4,3)).thenReturn(expected);
        assertEquals(expected,api.indexStatus(4));
        api.ask(4,new ParseController.Question("  数字？ ",null));
        verify(qa).ask(published,"数字？");
        assertEquals(202,api.reindex(4).getStatusCode().value());
        verify(indexes).requestReindex(4,3);
        verify(tasks,never()).task(4);
    }

    @Test void rawRankingModeOnlyAvailableWithDebugEnabled() {
        var question = new ParseController.Question("增长",RetrievalService.Mode.DENSE_ONLY);
        assertEquals(404,assertThrows(ResponseStatusException.class,() -> api(false).retrieve(4, question)).getStatusCode().value());
        var published = task("SUCCEEDED","timeline");
        when(tasks.taskMetadata(4)).thenReturn(published);
        api(true).retrieve(4, question);
        verify(retrieval).retrieve(published,"增长",RetrievalService.Mode.DENSE_ONLY);
    }
}
