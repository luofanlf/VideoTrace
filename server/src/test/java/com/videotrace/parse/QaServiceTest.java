package com.videotrace.parse;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayInputStream;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class QaServiceTest {
    private final ReportChat chat = mock(ReportChat.class);
    private final RetrievalService retrieval = mock(RetrievalService.class);
    private final TaskStore tasks = mock(TaskStore.class);
    private final VideoParser parser = mock(VideoParser.class);
    private final ParseLimits limits = mock(ParseLimits.class);
    private final TaskStore.Task task = new TaskStore.Task(0,"SUCCEEDED",null,null,0,0,null,null,1,"timeline");
    private final QaService qa = new QaService(retrieval,chat,tasks,parser,limits,new ObjectMapper(),true);

    private void givenEvidence(String text) {
        var row = new TimelineEntry(7,12,16,text,List.of(new TimelineSource(VideoContext.Source.FRAME,"F2",2)));
        var result = new RetrievalService.Result(List.of(row),List.of(row),List.of(),null,false,false,true,false,
                0,0,List.of(),List.of(7));
        when(retrieval.retrieve(eq(task),anyString(),any())).thenReturn(result);
    }

    private static DeepSeekCalls.Reply reply(String text, String citations, String frames) {
        return new DeepSeekCalls.Reply(200,"{\"answer\":\"" + text + "\",\"citations\":" + citations
                + ",\"needsFrames\":" + frames + "}","");
    }

    @Test void canRequestFrameWithoutHavingAnAnswerOrATextCitation() throws Exception {
        givenEvidence("");
        when(tasks.frameObjectKey(0,2)).thenReturn("frame");
        when(parser.openFrame("frame")).thenReturn(new ByteArrayInputStream(new byte[]{1,2}));
        when(chat.askOnce(anyString(),anyString(),anyList()))
                .thenReturn(reply("材料不足","[]","[7]"),reply("红色 [#7]","[7]","[]"));
        var response = qa.ask(task,"哪种颜色？");
        assertEquals("红色 [#7]",response.answer());
        assertEquals(List.of(new QaService.Citation(7,12,16,"/api/parse-tasks/0/frames/2")),response.citations());
        assertEquals(2,response.trace().providerCalls());
        assertEquals(1,response.trace().framesFetched());
        verify(limits,times(2)).qaWaitMillis();
    }

    @Test void invalidInlineCitationConsumesTheOnlyRetry() throws Exception {
        givenEvidence("红色");
        when(chat.askOnce(anyString(),anyString(),anyList()))
                .thenReturn(reply("红色 [#999]","[7]","[]"),reply("红色 [#7]","[7]","[7]"));
        var response = qa.ask(task,"颜色？");
        assertEquals(2,response.trace().providerCalls());
        assertEquals(0,response.trace().framesFetched());
        verifyNoInteractions(parser);
    }

    @Test void unsupportedAssertionIsReplacedWithAbstention() throws Exception {
        givenEvidence("红色");
        when(chat.askOnce(anyString(),anyString(),anyList())).thenReturn(reply("一共九个","[]","[]"));
        assertEquals("现有材料不足以回答。",qa.ask(task,"数量？").answer());
    }

    @Test void rateLimitPreventsAnyModelRequest() {
        givenEvidence("证据");
        when(limits.qaWaitMillis()).thenReturn(4000L);
        assertEquals(429,assertThrows(ResponseStatusException.class,() -> qa.ask(task,"内容？")).getStatusCode().value());
        verifyNoInteractions(chat);
    }

    @Test void exhaustedMalformedResponsesFailWithoutInventingReferences() throws Exception {
        givenEvidence("证据");
        when(chat.askOnce(anyString(),anyString(),anyList())).thenReturn(new DeepSeekCalls.Reply(200,"broken",""));
        assertEquals(502,assertThrows(ResponseStatusException.class,() -> qa.ask(task,"内容？")).getStatusCode().value());
        verify(chat,times(2)).askOnce(anyString(),anyString(),anyList());
    }
}
