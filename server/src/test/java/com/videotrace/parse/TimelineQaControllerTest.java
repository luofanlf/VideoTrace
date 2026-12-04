package com.videotrace.parse;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.videotrace.parse.agent.AgentStatus;
import com.videotrace.parse.agent.AgentStep;
import com.videotrace.parse.agent.AgentTrace;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TimelineQaControllerTest {
    private final TaskStore tasks = mock(TaskStore.class);
    private final DeepSeekSettings settings = mock(DeepSeekSettings.class);
    private final RetrievalService retrieval = mock(RetrievalService.class);
    private final ConversationService conversations = mock(ConversationService.class);
    private final IndexService indexes = mock(IndexService.class);

    private ParseController api(boolean debug) {
        return new ParseController(tasks, new ObjectMapper(), mock(VideoParser.class), settings,
                mock(ChapterStore.class), mock(TimelineStore.class), retrieval, conversations, indexes, debug);
    }

    private TaskStore.Task task(String status, String pipeline) {
        return new TaskStore.Task(4,status,null,null,3,0,null,null,1,pipeline);
    }

    @Test void routesOnlyPublishedTimelineAndRejectsBlankQuestions() {
        var api = api(false);
        var question = new ParseController.Question("发生了什么？", null,null);
        assertEquals(400, assertThrows(ResponseStatusException.class,
                () -> api.ask(4,new ParseController.Question(" ", null,null))).getStatusCode().value());
        assertEquals(404, assertThrows(ResponseStatusException.class,() -> api.ask(4,question)).getStatusCode().value());
        when(tasks.taskMetadata(4)).thenReturn(task("SUCCEEDED","legacy"),task("RUNNING","timeline"),task("SUCCEEDED","timeline"));
        assertEquals(409, assertThrows(ResponseStatusException.class,() -> api.ask(4,question)).getStatusCode().value());
        assertEquals(409, assertThrows(ResponseStatusException.class,() -> api.ask(4,question)).getStatusCode().value());
        assertEquals(503, assertThrows(ResponseStatusException.class,() -> api.ask(4,question)).getStatusCode().value());
        verifyNoInteractions(conversations);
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
        api.ask(4,new ParseController.Question("  数字？ ",null,null));
        verify(conversations).ask(published,null,"数字？");
        assertEquals(202,api.reindex(4).getStatusCode().value());
        verify(indexes).requestReindex(4,3);
        verify(tasks,never()).task(4);
    }

    @Test void rawRankingModeOnlyAvailableWithDebugEnabled() {
        var question = new ParseController.Question("增长",RetrievalService.Mode.DENSE_ONLY,null);
        assertEquals(404,assertThrows(ResponseStatusException.class,() -> api(false).retrieve(4, question)).getStatusCode().value());
        var published = task("SUCCEEDED","timeline");
        when(tasks.taskMetadata(4)).thenReturn(published);
        api(true).retrieve(4, question);
        verify(retrieval).retrieve(published,"增长",RetrievalService.Mode.DENSE_ONLY);
    }

    @Test void historyUses204ForNoConversationAndAskAcceptsBothBodyVersions() throws Exception {
        var published = task("SUCCEEDED","timeline");
        when(tasks.taskMetadata(4)).thenReturn(published);
        when(settings.configured()).thenReturn(true);
        when(settings.deepSeek()).thenReturn(true);
        var api = api(false);
        var json = new ObjectMapper();
        assertEquals(204,api.conversation(4).getStatusCode().value());
        api.ask(4,json.readValue("{\"question\":\"首问\"}",ParseController.Question.class));
        api.ask(4,json.readValue("{\"question\":\"继续\",\"conversationId\":19}",ParseController.Question.class));
        verify(conversations).ask(published,null,"首问");
        verify(conversations).ask(published,19L,"继续");
        var history = new ConversationService.History(19,java.util.List.of());
        when(conversations.latest(published)).thenReturn(history);
        assertEquals(history,api.conversation(4).getBody());
    }

    @Test void askReturnsTheAgentTraceAndOmitsItWhenAbsent() throws Exception {
        var published = task("SUCCEEDED","timeline");
        when(tasks.taskMetadata(4)).thenReturn(published);
        when(settings.configured()).thenReturn(true);
        when(settings.deepSeek()).thenReturn(true);
        var trace = new AgentTrace(AgentStatus.SUCCEEDED, 2, 1, 1800,
                List.of(AgentStep.plan(0,"先检索",1,10,2), AgentStep.completed(1,"回答完成",0,null,null)));
        var answer = new ConversationService.Answer(7,123,"答案 [#7]。",List.of(),null,trace);
        when(conversations.ask(published,null,"视频里讲了几项？")).thenReturn(answer);

        var response = api(false).ask(4,new ParseController.Question("视频里讲了几项？",null,null));
        assertSame(answer,response);
        var body = new ObjectMapper().writeValueAsString(response);
        assertTrue(body.contains("\"agent\""));
        assertTrue(body.contains("\"status\":\"SUCCEEDED\""));
        assertTrue(body.contains("\"iterations\":2"));

        var oneShot = new ConversationService.Answer(7,124,"答案 [#7]。",List.of(),null,null);
        when(conversations.ask(published,null,"只走 one-shot")).thenReturn(oneShot);
        var without = new ObjectMapper().writeValueAsString(
                api(false).ask(4,new ParseController.Question("只走 one-shot",null,null)));
        assertFalse(without.contains("\"agent\""));
    }

    @Test void debugSingleTurnUsesTheSameReadinessChecksAndSkipsTheConversationPath() {
        var input = new ParseController.Question("  追问  ",null,99L);
        assertEquals(404,assertThrows(ResponseStatusException.class,() -> api(false).askSingle(4,input)).getStatusCode().value());
        assertEquals(400,assertThrows(ResponseStatusException.class,() -> api(true).askSingle(4,null)).getStatusCode().value());
        when(tasks.taskMetadata(4)).thenReturn(task("RUNNING","timeline"),task("SUCCEEDED","timeline"));
        assertEquals(409,assertThrows(ResponseStatusException.class,() -> api(true).askSingle(4,input)).getStatusCode().value());
        assertEquals(503,assertThrows(ResponseStatusException.class,() -> api(true).askSingle(4,input)).getStatusCode().value());
        when(settings.configured()).thenReturn(true);
        when(settings.deepSeek()).thenReturn(true);
        api(true).askSingle(4,input);
        verify(conversations).single(task("SUCCEEDED","timeline"),"追问");
        verifyNoMoreInteractions(conversations);
    }
}
