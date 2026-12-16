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
    private final DeepSeekChat chat = mock(DeepSeekChat.class);
    private final RetrievalService retrieval = mock(RetrievalService.class);
    private final ChapterStore chapters = mock(ChapterStore.class);
    private final TaskStore tasks = mock(TaskStore.class);
    private final VideoParser parser = mock(VideoParser.class);
    private final ParseLimits limits = mock(ParseLimits.class);
    private final TaskStore.Task task = new TaskStore.Task(0,"SUCCEEDED",null,null,0,0,null,null,1,"timeline");
    private final QaService qa = new QaService(retrieval,chapters,chat,tasks,parser,limits,new ObjectMapper(),true,true);

    @Test void socialReplyUsesOnlyDialogueAndNeverRequestsVideoEvidence() throws Exception {
        when(chat.askOnce(anyString(), anyString(), anyList())).thenReturn(
                new DeepSeekCalls.Reply(200, "{\"answer\":\"下午好！咖啡喝得怎么样？\"}", "", 30, 8));
        var result = qa.chat("下午好", List.of(new QaMemory.Message("USER", "刚喝了杯咖啡")));
        assertEquals("下午好！咖啡喝得怎么样？", result.answer());
        assertTrue(result.citations().isEmpty());
        assertEquals("SMALL_TALK", result.trace().route());
        assertEquals(1, result.trace().providerCalls());
        assertEquals(30, result.trace().promptTokens());
        assertTrue(result.trace().citableLines().isEmpty());
        verify(chat).askOnce(contains("日常聊天"), contains("咖啡"), eq(List.of()));
        verifyNoInteractions(retrieval, chapters, tasks, parser);
    }

    @Test void openEndedSocialMessageIsAnsweredByTheSameCallThatRecognizesItsIntent() throws Exception {
        when(chat.askOnce(anyString(), anyString(), anyList())).thenReturn(
                new DeepSeekCalls.Reply(200, "{\"intent\":\"social\",\"answer\":\"它跟着你走了多久？\"}", ""));
        var result = qa.decideChat("回家路上遇见了一只小猫", List.of());
        assertTrue(result.social().answer().contains("多久"));
        assertEquals(1, result.social().trace().providerCalls());
        verify(chat).askOnce(contains("JSON"), contains("小猫"), eq(List.of()));
        verifyNoInteractions(retrieval, chapters, tasks, parser);
    }

    @Test void semanticDeferralIgnoresAnyUnverifiedTextAndCountsBothModelCalls() throws Exception {
        givenEvidence("气温七度");
        when(chat.askOnce(anyString(), anyString(), anyList())).thenReturn(
                new DeepSeekCalls.Reply(200, "{\"intent\":\"video\",\"answer\":\"九十九度\"}", "", 10, 5),
                new DeepSeekCalls.Reply(200, reply("七度 [#7]", "[7]", "[]").body(), "", 30, 9));
        var decision = qa.decideChat("具体多少度？", List.of());
        assertNull(decision.social());
        var answer = qa.askAfterRouting(task, "具体多少度？", "具体多少度？", QaMemory.EMPTY, decision);
        assertEquals("七度 [#7]", answer.answer());
        assertEquals(List.of(7), answer.citations().stream().map(QaService.Citation::seq).toList());
        assertEquals(2, answer.trace().providerCalls());
        assertEquals(40, answer.trace().promptTokens());
        verify(chat, times(2)).askOnce(anyString(), anyString(), anyList());
    }

    @Test void socialReplyCannotDisplayInventedVideoCitations() throws Exception {
        when(chat.askOnce(anyString(), anyString(), anyList())).thenReturn(reply("你好 [#7]", "[7]", "[]"));
        var error = assertThrows(ResponseStatusException.class, () -> qa.chat("你好", List.of()));
        assertEquals(502, error.getStatusCode().value());
        verifyNoInteractions(retrieval, chapters, tasks, parser);
    }

    private void givenEvidence(String text) {
        var row = new TimelineEntry(7,12,16,text,List.of(new TimelineSource(VideoContext.Source.FRAME,"F2",2)));
        var result = new RetrievalService.Result(RetrievalRoute.GLOBAL_FALLBACK, List.of(row),List.of(row),List.of(),null,false,false,true,false,
                0,0,List.of(),List.of(7));
        when(retrieval.retrieve(eq(task),anyString(),eq(RetrievalService.Mode.HYBRID_ROUTED),any())).thenReturn(result);
    }

    private static DeepSeekCalls.Reply reply(String text, String citations, String frames) {
        return new DeepSeekCalls.Reply(200,"{\"answer\":\"" + text + "\",\"citations\":" + citations
                + ",\"needsFrames\":" + frames + "}","");
    }

    @Test void overviewOfFrameOnlyClipOpensRepresentativeImagesBeforeTheFirstAnswer() throws Exception {
        var rows = new java.util.ArrayList<TimelineEntry>();
        for (int i = 0; i < 3; i++) {
            rows.add(new TimelineEntry(i, i * 5, (i + 1) * 5, "",
                    List.of(new TimelineSource(VideoContext.Source.FRAME, "F" + i, i))));
        }
        var result = new RetrievalService.Result(RetrievalRoute.GLOBAL_SUMMARY, List.of(), rows, List.of(),
                null, false, false, false, false, 0, 0, List.of(), List.of());
        when(retrieval.retrieve(eq(task), anyString(), eq(RetrievalService.Mode.HYBRID_ROUTED), any())).thenReturn(result);
        when(tasks.frameObjectKey(0, 0)).thenReturn("start");
        when(tasks.frameObjectKey(0, 2)).thenReturn("end");
        when(parser.openFrame(anyString())).thenAnswer(call -> new ByteArrayInputStream(new byte[]{1, 2}));
        when(chat.askOnce(anyString(), anyString(), anyList()))
                .thenReturn(reply("先出现蓝色方块 [#0]，随后是红色圆形 [#2]。", "[0,2]", "[]"));
        var response = qa.ask(task, "我的视频有啥内容");
        assertEquals(List.of(new QaService.Citation(0, 0, 5, "/api/parse-tasks/0/frames/0"),
                new QaService.Citation(2, 10, 15, "/api/parse-tasks/0/frames/2")), response.citations());
        assertEquals(List.of(0, 2), response.trace().citableLines());
        assertEquals(1, response.trace().providerCalls());
        verify(chat).askOnce(contains("抽取的画面"), contains("图1对应 [#0]。图2对应 [#2]。"), argThat(images -> images.size() == 2));
    }

    @Test void unreadableFrameOnlyOverviewExplainsTheTemporaryFailureWithoutInventingContent() throws Exception {
        var row = new TimelineEntry(3, 0, 5, "", List.of(new TimelineSource(VideoContext.Source.FRAME, "F0", 0)));
        var result = new RetrievalService.Result(RetrievalRoute.GLOBAL_SUMMARY, List.of(), List.of(row), List.of(),
                null, false, false, false, false, 0, 0, List.of(), List.of());
        when(retrieval.retrieve(eq(task), anyString(), eq(RetrievalService.Mode.HYBRID_ROUTED), any())).thenReturn(result);
        var error = assertThrows(ResponseStatusException.class, () -> qa.ask(task, "我上传的视频有啥"));
        assertEquals(503, error.getStatusCode().value());
        assertTrue(error.getReason().contains("视频画面"));
        verifyNoInteractions(chat);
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
        assertEquals(List.of(7),response.trace().citableLines());
        verify(chat).askOnce(argThat(system -> !system.contains("本轮已附上原始视频画面")), anyString(), argThat(List::isEmpty));
        verify(chat).askOnce(argThat(system -> system.contains("本轮已附上原始视频画面") && system.endsWith("needsFrames 填空数组。")),
                contains("图1对应 [#7]"), argThat(images -> images.size() == 1));
        verify(limits,times(2)).qaWaitMillis();
    }

    @Test void unseenFrameIsListedForLookupButIsNeverCitableInTheAcceptedDraft() throws Exception {
        givenEvidence("");
        when(chat.askOnce(anyString(),anyString(),anyList()))
                .thenReturn(reply("红色 [#7]","[7]","[]"),reply("材料不足","[]","[]"));
        var answer = qa.ask(task,"颜色？");
        assertTrue(answer.citations().isEmpty());
        assertEquals(List.of(7),answer.trace().lines());
        assertTrue(answer.trace().citableLines().isEmpty());
        assertEquals(0,answer.trace().framesFetched());
        assertEquals(2,answer.trace().providerCalls());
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

    @Test void missingInlineMarkersGetActionableFeedbackAndMustBeRepairedByTheModel() throws Exception {
        givenEvidence("数字是七");
        var systems = new java.util.ArrayList<String>();
        var contexts = new java.util.ArrayList<String>();
        when(chat.askOnce(anyString(),anyString(),anyList())).thenAnswer(invocation -> {
            systems.add(invocation.getArgument(0));
            contexts.add(invocation.getArgument(1));
            return systems.size() == 1 ? reply("数字是七。","[7]","[]") : reply("数字是七 [#7]。","[7]","[]");
        });
        var answer = qa.ask(task,"是多少？");
        assertEquals(2,answer.trace().providerCalls());
        assertEquals("数字是七 [#7]。",answer.answer());
        assertTrue(systems.getLast().contains("上一次输出未通过格式校验"));
        assertTrue(systems.getLast().contains("与 citations 数组不一致"));
        assertEquals(contexts.getFirst(),contexts.getLast());
    }

    @Test void twoResponsesWithOnlyAnArrayStillFailWithoutAttachingUnverifiedCitations() throws Exception {
        givenEvidence("数字是七");
        when(chat.askOnce(anyString(),anyString(),anyList())).thenReturn(reply("数字是七。","[7]","[]"));
        assertEquals(502,assertThrows(ResponseStatusException.class,() -> qa.ask(task,"是多少？")).getStatusCode().value());
        verify(chat,times(2)).askOnce(anyString(),anyString(),anyList());
    }

    @Test void unsupportedAssertionIsReplacedWithAbstention() throws Exception {
        givenEvidence("红色");
        when(chat.askOnce(anyString(),anyString(),anyList())).thenReturn(reply("一共九个","[]","[]"));
        assertEquals("现有材料不足以回答。",qa.ask(task,"数量？").answer());
    }

    @Test void outlineAblationOnlyChangesTheContextAndNeverAuthorizesChapterNumbers() throws Exception {
        givenEvidence("原始证据");
        when(chapters.outline(0)).thenReturn(List.of(new VideoChapter(8,0,20,"测试章名","摘要",List.of())));
        var prompts = new java.util.ArrayList<String>();
        when(chat.askOnce(anyString(),anyString(),anyList())).thenAnswer(invocation -> {
            prompts.add(invocation.getArgument(1));
            var response = prompts.size() == 1 ? reply("只有章节 [#8]","[8]","[]") : reply("原始证据 [#7]","[7]","[]");
            return new DeepSeekCalls.Reply(200,response.body(),"",100,12);
        });
        var answer = qa.ask(task,"问什么？");
        assertEquals(List.of(7),answer.trace().lines());
        assertEquals(1,answer.trace().evidenceRows());
        assertEquals(0, answer.trace().historyChars());
        assertEquals(0, answer.trace().summaryChars());
        assertEquals(0, answer.trace().previousRows());
        assertEquals(List.of(), answer.trace().previousLines());
        assertEquals(List.of(7), answer.trace().currentLines());
        assertEquals(prompts.getFirst().length(),answer.trace().contextChars());
        assertTrue(answer.trace().contextTokens() > 0);
        assertTrue(prompts.getFirst().contains("测试章名"));
        assertTrue(answer.trace().outlineChars() > 0);
        assertEquals(200,answer.trace().promptTokens());
        assertEquals(24,answer.trace().completionTokens());
        var baseline = new QaService(retrieval,chapters,chat,tasks,parser,limits,new ObjectMapper(),true,false)
                .ask(task,"问什么？");
        assertEquals(0,baseline.trace().outlineChars());
        assertEquals(answer.citations(),baseline.citations());
        assertEquals(answer.trace().lines(),baseline.trace().lines());
        assertFalse(prompts.getLast().contains("测试章名"));
    }

    @Test void unreportedUsageOnOneAttemptMakesTheRequestTotalUnknown() throws Exception {
        givenEvidence("数字");
        var valid = reply("数字 [#7]","[7]","[]");
        when(chat.askOnce(anyString(),anyString(),anyList())).thenReturn(
                new DeepSeekCalls.Reply(503,"",""), new DeepSeekCalls.Reply(200,valid.body(),"",20,5));
        var trace = qa.ask(task,"数字是什么？").trace();
        assertEquals(2,trace.providerCalls());
        assertNull(trace.promptTokens());
        assertNull(trace.completionTokens());
    }

    @Test void cannotCiteFrameOnlyEvidenceBeforeViewingTheFrame() throws Exception {
        givenEvidence("");
        when(chat.askOnce(anyString(),anyString(),anyList())).thenReturn(
                reply("红色 [#7]","[7]","[]"),reply("不知道","[]","[]"));
        var answer = qa.ask(task,"介绍一下");
        assertEquals("现有材料不足以回答。",answer.answer());
        assertTrue(answer.citations().isEmpty());
        verifyNoInteractions(parser);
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

    @Test void previousEvidenceCanBeCitedButThePreviousAnswerCannot() throws Exception {
        givenEvidence("本次检索到的字幕");
        var old = new TimelineEntry(3, 9, 11, "上一轮引用的录音", List.of(new TimelineSource(VideoContext.Source.ASR, "T1", null)));
        var memory = new QaMemory("摘要", List.of(new QaMemory.Message("ASSISTANT", "历史回答 [#998]")), List.of(old));
        when(chat.askOnce(anyString(), anyString(), anyList())).thenReturn(
                reply("历史回答 [#998]", "[998]", "[]"), reply("上一轮引用的录音 [#3]", "[3]", "[]"));
        var answer = qa.ask(task, "它说了什么？", "先前的问题 它说了什么？", memory);
        verify(retrieval).retrieve(eq(task), eq("先前的问题 它说了什么？"), eq(RetrievalService.Mode.HYBRID_ROUTED), any());
        verify(chat, times(2)).askOnce(anyString(), argThat(prompt -> prompt.endsWith("[问题]\n它说了什么？")
                && !prompt.contains("[#998]")), anyList());
        assertEquals(List.of(new QaService.Citation(3, 9, 11, null)), answer.citations());
        assertEquals(List.of(3, 7), answer.trace().lines());
        assertEquals(List.of(3), answer.trace().previousLines());
        assertEquals(List.of(7), answer.trace().currentLines());
        assertTrue(answer.trace().historyChars() > 0);
        assertEquals(2, answer.trace().summaryChars());
        assertEquals(1, answer.trace().previousRows());
    }

    @Test void recalledFrameCanBeOpenedEvenWhenNewRetrievalReturnsNoEvidence() throws Exception {
        var empty = new RetrievalService.Result(RetrievalRoute.GLOBAL_FALLBACK, List.of(), List.of(), List.of(), null,
                true, false, false, false, 0, 0, List.of(), List.of());
        when(retrieval.retrieve(eq(task), anyString(), eq(RetrievalService.Mode.HYBRID_ROUTED), any())).thenReturn(empty);
        var row = new TimelineEntry(3, 9, 11, "", List.of(new TimelineSource(VideoContext.Source.FRAME, "F3", 8)));
        when(tasks.frameObjectKey(0, 8)).thenReturn("old-frame");
        when(parser.openFrame("old-frame")).thenReturn(new ByteArrayInputStream(new byte[]{1, 2}));
        when(chat.askOnce(anyString(), anyString(), anyList())).thenReturn(reply("证据不足", "[]", "[3]"),
                reply("画面上是一辆车 [#3]", "[3]", "[]"));
        var memory = new QaMemory("", List.of(), List.of(row));
        var answer = qa.ask(task, "画面上是什么？", "上次的问题 画面上是什么？", memory);
        assertEquals(1, answer.trace().framesFetched());
        assertEquals(List.of(3), answer.trace().previousLines());
        assertTrue(answer.trace().currentLines().isEmpty());
        assertEquals(List.of(new QaService.Citation(3, 9, 11, "/api/parse-tasks/0/frames/8")), answer.citations());

        assertEquals(503, assertThrows(ResponseStatusException.class, () -> qa.ask(task, "另一个问题")).getStatusCode().value());
    }
}
