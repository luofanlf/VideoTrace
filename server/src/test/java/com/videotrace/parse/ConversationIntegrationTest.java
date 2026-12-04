package com.videotrace.parse;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.videotrace.parse.agent.AgentOrchestrator;
import com.videotrace.parse.agent.AgentOutcome;
import com.videotrace.parse.agent.AgentRunStore;
import com.videotrace.parse.agent.AgentSettings;
import com.videotrace.parse.agent.AgentStatus;
import com.videotrace.parse.agent.AgentStep;
import com.videotrace.parse.agent.AgentTrace;
import com.videotrace.parse.agent.EvidenceRef;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.server.ResponseStatusException;

@EnabledIfEnvironmentVariable(named="VT_TEST_MYSQL_PORT", matches="[0-9]+")
class ConversationIntegrationTest {
    private static AnnotationConfigApplicationContext app;
    private static JdbcTemplate db;
    private static ConversationService service;
    private static QaService qa;
    private final List<Long> mediaIds = new ArrayList<>();
    private static final QaService.Citation CITATION = new QaService.Citation(7,12,16,null);
    private static final QaService.Answer ANSWER = new QaService.Answer("数量为七 [#7]。",List.of(CITATION),null);
    private static final QaService.ChatDecision VIDEO_DECISION = new QaService.ChatDecision(null,
            new DeepSeekCalls.Reply(200,"{\"intent\":\"video\"}",""),0L);
    private TaskStore.Task task;

    @BeforeAll static void configure() {
        var source = new DriverManagerDataSource("jdbc:mysql://127.0.0.1:"+System.getenv("VT_TEST_MYSQL_PORT")
                +"/videotrace?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC",
                "videotrace",System.getenv("VT_TEST_DB_PASSWORD"));
        Flyway.configure().dataSource(source).load().migrate();
        app = new AnnotationConfigApplicationContext();
        app.registerBean(DataSource.class,() -> source);
        app.registerBean(DataSourceTransactionManager.class,() -> new DataSourceTransactionManager(source));
        app.registerBean(JdbcTemplate.class,() -> new JdbcTemplate(source));
        app.registerBean(ObjectMapper.class,() -> new ObjectMapper());
        app.registerBean(QaService.class,() -> mock(QaService.class));
        app.registerBean(ConversationStore.class,() -> spy(new ConversationStore(new JdbcTemplate(source),new ObjectMapper())));
        app.registerBean(AgentSettings.class,() -> new AgentSettings(false,3,3,2,20));
        app.registerBean(AgentOrchestrator.class,() -> mock(AgentOrchestrator.class));
        app.registerBean(AgentRunStore.class,() -> new AgentRunStore(new JdbcTemplate(source),new ObjectMapper()));
        app.register(ChapterStorageIntegrationTest.Transactions.class,TimelineStore.class,
                ConversationSummary.class,ConversationService.class);
        app.refresh();
        db = app.getBean(JdbcTemplate.class);
        service = app.getBean(ConversationService.class);
        qa = app.getBean(QaService.class);
    }

    private TaskStore.Task createTask() {
        String digest = UUID.randomUUID().toString().replace("-","");
        db.update("INSERT INTO media_file(identifier,filename,total_size,object_key) VALUES(?,'memory-test',1,?)",digest,digest);
        long media = db.queryForObject("SELECT id FROM media_file WHERE identifier=?",Long.class,digest);
        mediaIds.add(media);
        db.update("""
                INSERT INTO parse_task(media_id,identifier,parse_version,status,pipeline,chapter_count,generation)
                VALUES(?,?,'memory-test','SUCCEEDED','timeline',1,1)
                """,media,digest);
        long id = db.queryForObject("SELECT id FROM parse_task WHERE media_id=?",Long.class,media);
        db.update("""
                INSERT INTO parse_timeline(task_id,generation,seq,start_seconds,end_seconds,text,src)
                VALUES(?,1,7,12,16,'数据库中的七',JSON_ARRAY(JSON_OBJECT('type','ASR','id','T7','frameIndex',NULL)))
                """,id);
        return new TaskStore.Task(id,"SUCCEEDED",null,null,1,0,null,null,1,"timeline");
    }

    @BeforeEach void setUp() {
        reset(qa);
        task = createTask();
        when(qa.ask(any(),anyString(),anyString(),any(QaMemory.class))).thenReturn(ANSWER);
        when(qa.decideChat(anyString(),anyList())).thenReturn(VIDEO_DECISION);
        when(qa.askAfterRouting(any(),anyString(),anyString(),any(),any())).thenReturn(ANSWER);
    }

    @AfterEach void cleanUp() {
        for (long id : mediaIds) {
            db.update("DELETE FROM parse_task WHERE media_id=?",id);
            db.update("DELETE FROM media_file WHERE id=?",id);
        }
    }

    @AfterAll static void close() { if (app != null) app.close(); }

    @Test void enabledAgentAnswerIsSavedWithTraceAndSkipsOneShot() {
        var store = app.getBean(ConversationStore.class);
        var agent = app.getBean(AgentOrchestrator.class);
        var evidence = new EvidenceRef(7, 12, 16, "数据库中的七",
                Set.of(VideoContext.Source.ASR), null);
        var trace = new AgentTrace(AgentStatus.SUCCEEDED, 1, 0, 12,
                List.of(AgentStep.plan(0, "直接使用已返回的证据", 1, 10, 2)));
        when(agent.ask(eq(task), eq("视频里的数字是多少？"), anyString(), any())).thenReturn(
                AgentOutcome.succeeded("数据库中的七 [#7]。", List.of(evidence), List.of(), trace));
        var service = new ConversationService(store, app.getBean(TimelineStore.class), qa,
                app.getBean(ConversationSummary.class), app.getBean(DataSourceTransactionManager.class),
                new AgentSettings(true, 3, 3, 2, 20), agent, app.getBean(AgentRunStore.class), true, true, true);

        var answer = service.ask(task, null, "视频里的数字是多少？");

        assertEquals("数据库中的七 [#7]。", answer.answer());
        assertEquals(List.of(CITATION), answer.citations());
        assertEquals(AgentStatus.SUCCEEDED, answer.agent().status());
        assertEquals(1, answer.agent().steps().size());
        assertEquals(List.of(CITATION), service.latest(task).messages().getLast().citations());
        assertEquals(AgentStatus.SUCCEEDED, service.latest(task).messages().getLast().agent().status());
        var run = db.queryForMap("SELECT status,iterations,tool_calls,message_id FROM qa_agent_run WHERE message_id=?",
                answer.messageId());
        assertEquals("SUCCEEDED", run.get("status"));
        assertEquals(1, ((Number) run.get("iterations")).intValue());
        assertEquals(answer.messageId(), ((Number) run.get("message_id")).longValue());
        verify(qa, never()).ask(any(), anyString(), anyString(), any());
        verify(qa, never()).askAfterRouting(any(), anyString(), anyString(), any(), any());
    }

    @Test void sidebarListsLegacyAndNamedSessionsWithoutMixingHistoryOrSummaries() {
        var first = service.create(task);
        var second = service.create(task);
        assertEquals("新对话",first.title());
        assertNull(service.latest(task));
        assertEquals(List.of(second,first),service.sessions(task));
        assertTrue(service.history(task,first.conversationId()).messages().isEmpty());

        long legacy = service.ask(task,null,"之前的视频主题").conversationId();
        long id = second.conversationId();
        String title = "这段视频展示了哪项指标？";
        service.ask(task,id,title);
        for (int n=2; n<=7; n++) service.ask(task,id,"继续解释这个指标"+n);
        var store = app.getBean(ConversationStore.class);
        assertEquals(5,store.find(task,id).summaryThroughTurn());
        assertEquals(0,store.find(task,legacy).summaryThroughTurn());
        assertTrue(service.history(task,first.conversationId()).messages().isEmpty());
        assertEquals(List.of(title,"之前的视频主题","新对话"),
                service.sessions(task).stream().map(ConversationStore.Session::title).toList());

        String follow = "刚才那个数字是什么？";
        service.ask(task,null,follow);
        verify(qa).ask(eq(task),eq(follow),startsWith("之前的视频主题"),argThat(m ->
                m.recentMessages().stream().noneMatch(message -> message.content().equals(title))));
        assertEquals(legacy,service.sessions(task).getFirst().conversationId());
        assertEquals(legacy,service.latest(task).conversationId());
    }

    @Test void selectedHistoryIncludesEveryTurnAndCannotCrossTaskOrGeneration() {
        var other = createTask();
        long id = service.ask(task,null,"视频简介是什么？").conversationId();
        var store = app.getBean(ConversationStore.class);
        for (int turn=2; turn<=27; turn++) store.append(id,turn,null,null,"问题"+turn,ANSWER);
        var history = service.history(task,id).messages();
        assertEquals(54,history.size());
        assertEquals(1,history.getFirst().turnNo());
        assertEquals("USER",history.getFirst().role());
        assertEquals(List.of(CITATION),history.getLast().citations());
        assertEquals(history.subList(4,54),service.latest(task).messages());
        assertTrue(service.sessions(other).isEmpty());
        assertEquals(404,assertThrows(ResponseStatusException.class,() -> service.history(other,id)).getStatusCode().value());
        db.update("UPDATE parse_task SET generation=2 WHERE id=?",task.id());
        var newer = new TaskStore.Task(task.id(),"SUCCEEDED",null,null,2,0,null,null,1,"timeline");
        assertTrue(service.sessions(newer).isEmpty());
        assertEquals(404,assertThrows(ResponseStatusException.class,() -> service.history(newer,id)).getStatusCode().value());
        assertEquals(409,assertThrows(ResponseStatusException.class,() -> service.create(task)).getStatusCode().value());
    }

    @Test void distinctSessionsOfOneTaskCanAnswerConcurrently() throws Exception {
        long first = service.create(task).conversationId();
        long second = service.create(task).conversationId();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(qa.ask(eq(task),eq("视频里的慢问题"),anyString(),any())).thenAnswer(invocation -> {
            entered.countDown();
            assertTrue(release.await(10,TimeUnit.SECONDS));
            return ANSWER;
        });
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var slow = executor.submit(() -> service.ask(task,first,"视频里的慢问题"));
            assertTrue(entered.await(5,TimeUnit.SECONDS));
            try {
                var fast = executor.submit(() -> service.ask(task,second,"片头讲了什么？"));
                assertEquals(second,fast.get(3,TimeUnit.SECONDS).conversationId());
            } finally { release.countDown(); }
            assertEquals(first,slow.get(5,TimeUnit.SECONDS).conversationId());
        }
    }

    @Test void restoresBothMessagesAndLoadsOnlyFollowUpEvidenceFromThisGeneration() {
        assertNull(service.latest(task));
        var first = service.ask(task,null,"讲者给出的数量是多少？");
        var second = service.ask(task,first.conversationId(),"刚才那个数字呢？");
        assertEquals(first.conversationId(),second.conversationId());
        var memory = org.mockito.ArgumentCaptor.forClass(QaMemory.class);
        verify(qa).ask(eq(task),eq("刚才那个数字呢？"),contains("讲者给出的数量是多少"),memory.capture());
        assertEquals("数据库中的七",memory.getValue().previousEvidence().getFirst().text());
        assertEquals(List.of("USER","ASSISTANT"),memory.getValue().recentMessages().stream().map(QaMemory.Message::role).toList());
        var latest = service.latest(task);
        assertEquals(List.of(1,1,2,2),latest.messages().stream().map(ConversationStore.Message::turnNo).toList());
        assertEquals(List.of(CITATION),latest.messages().getLast().citations());
        assertEquals(second.messageId(),latest.messages().getLast().id());
        String unrelated = "课程结尾讲了哪种编码技术？";
        service.ask(task,first.conversationId(),unrelated);
        verify(qa).ask(task,unrelated,unrelated,QaMemory.EMPTY);
        service.ask(task,first.conversationId(),"能展开说说吗？");
        verify(qa).ask(eq(task),eq("能展开说说吗？"),contains(unrelated),
                argThat(m -> m.recentMessages().stream().map(QaMemory.Message::content).toList()
                        .equals(List.of(unrelated,ANSWER.answer()))));
    }

    @Test void socialAndVideoMemoryStaySeparateAcrossRefreshAndInterveningSocialTurns() {
        var greeting = new QaService.Answer("很高兴见到你！", List.of(), null);
        when(qa.chat(anyString(),anyList())).thenReturn(greeting);
        var first = service.ask(task,null,"你好");
        long id = first.conversationId();
        verify(qa).chat("你好",List.of());
        verify(qa,never()).decideChat(anyString(),anyList());
        verify(qa,never()).ask(any(),anyString(),anyString(),any());
        String video = "你好，这个视频讲了什么？";
        service.ask(task,id,video);
        verify(qa).ask(task,video,video,QaMemory.EMPTY);
        verify(qa,never()).decideChat(eq(video),anyList());
        service.ask(task,id,"谢谢");
        verify(qa).chat("谢谢",List.of());
        service.ask(task,id,"晚安");
        verify(qa).chat("晚安",List.of(new QaMemory.Message("USER","谢谢"),
                new QaMemory.Message("ASSISTANT",greeting.answer())));
        service.ask(task,id,"早上好");
        String follow = "那刚才的数字呢？";
        service.ask(task,id,follow);
        verify(qa).ask(eq(task),eq(follow),startsWith(video),argThat(m ->
                m.previousEvidence().stream().map(TimelineEntry::seq).toList().equals(List.of(7))
                        && m.recentMessages().stream().map(QaMemory.Message::content).toList()
                        .equals(List.of(video, ANSWER.answer()))));
        var history = service.latest(task);
        assertEquals(List.of("你好",video,"谢谢","晚安","早上好",follow),history.messages().stream()
                .filter(m -> m.role().equals("USER")).map(ConversationStore.Message::content).toList());
        assertTrue(history.messages().getFirst().citations().isEmpty());
        assertTrue(history.messages().get(1).citations().isEmpty());
        assertEquals(6,history.messages().getLast().turnNo());
        assertEquals(2,history.messages().getLast().videoTurnNo());
    }

    @Test void aQuestionAboutTheLastStatusLeavesTheVideoTopicAndHistoryIntact() {
        String first = "这个视频讲了什么？";
        when(qa.ask(task,first,first,QaMemory.EMPTY)).thenReturn(new QaService.Answer(QaNotice.NO_SEGMENTS.message,List.of(),null));
        when(qa.explainNotice(any())).thenCallRealMethod();
        long id = service.ask(task,null,first).conversationId();
        String clarify = "未找到相关片段是啥意思";
        var explanation = service.ask(task,id,clarify);
        assertEquals(QaNotice.NO_SEGMENTS.explanation,explanation.answer());
        assertTrue(explanation.citations().isEmpty());
        verify(qa).explainNotice(QaNotice.NO_SEGMENTS);
        verify(qa,never()).ask(any(),eq(clarify),anyString(),any());
        verify(qa,never()).decideChat(eq(clarify),anyList());
        String next = "刚才那个数字是多少？";
        service.ask(task,id,next);
        verify(qa).ask(eq(task),eq(next),startsWith(first),argThat(m -> m.recentMessages().stream()
                .map(QaMemory.Message::content).toList().equals(List.of(first,QaNotice.NO_SEGMENTS.message))));
        var latest = service.latest(task).messages();
        assertNull(latest.get(3).videoTurnNo());
        assertEquals(2,latest.getLast().videoTurnNo());
    }

    @Test void ambiguousMessagesUseTheRoutedAnswerAndKeepTheirHistoriesSeparate() {
        var greeting = new QaService.Answer("下午好！",List.of(),null);
        when(qa.chat("你好",List.of())).thenReturn(greeting);
        long id = service.ask(task,null,"你好").conversationId();
        var recent = List.of(new QaMemory.Message("USER","你好"),new QaMemory.Message("ASSISTANT",greeting.answer()));
        String first = "我家窗台上的薄荷终于发芽了！";
        var casual = new QaService.Answer("等长出几片真叶就能闻到薄荷香了。",List.of(),null);
        var socialDecision = new QaService.ChatDecision(casual,new DeepSeekCalls.Reply(200,"{}",""),0L);
        when(qa.decideChat(first,recent)).thenReturn(socialDecision);
        assertEquals(casual.answer(),service.ask(task,id,first).answer());
        verify(qa).decideChat(first,recent);
        verify(qa,never()).askAfterRouting(any(),eq(first),anyString(),any(),any());

        String ambiguous = "我想弄明白两边怎么拼起来的";

        assertEquals(List.of(CITATION),service.ask(task,id,ambiguous).citations());
        verify(qa).askAfterRouting(task,ambiguous,ambiguous,QaMemory.EMPTY,VIDEO_DECISION);
        var history = service.latest(task).messages();
        assertNull(history.get(3).videoTurnNo());
        assertEquals(1,history.getLast().videoTurnNo());
    }

    @Test void summaryAndFirstVideoQuestionSkipEarlierSocialTurns() {
        var casual = new QaService.Answer("周末愉快！",List.of(),null);
        when(qa.chat(anyString(),anyList())).thenReturn(casual);
        long id = service.ask(task,null,"早上好").conversationId();
        String firstVideo = "报告里提到多少小时？";
        service.ask(task,id,firstVideo);
        for (int i=2;i<=6;i++) service.ask(task,id,"继续讨论素材"+i);
        var store = app.getBean(ConversationStore.class);
        assertEquals(0,store.latest(task).summaryThroughTurn());
        service.ask(task,id,"谢谢");
        assertEquals(0,store.latest(task).summaryThroughTurn());
        service.ask(task,id,"继续讨论视频中的素材");
        assertEquals(5,store.latest(task).summaryThroughTurn());
        assertTrue(store.latest(task).summary().contains(firstVideo));
        assertFalse(store.latest(task).summary().contains(casual.answer()));
        String revisit = "回到我们第一轮聊的那个数字，是多少？";
        service.ask(task,id,revisit);
        verify(qa).ask(eq(task),eq(revisit),startsWith(firstVideo),argThat(m -> m.summary().contains(firstVideo)));
    }

    @Test void debugSingleTurnCannotSeeOrMutatePersistedConversation() {
        String followUp = "刚才那个数字呢？";
        service.single(task,followUp);
        assertNull(service.latest(task));
        service.ask(task,null,"仓库里有多少？");
        var before = service.latest(task);
        service.single(task,followUp);
        assertEquals(before,service.latest(task));
        verify(qa,times(2)).ask(task,followUp,followUp,QaMemory.EMPTY);
    }

    @Test void modelFailureRollsBackConversationAndConsumesNoTurnNumber() {
        when(qa.ask(any(),eq("视频里的失败问题"),anyString(),any())).thenThrow(new IllegalStateException("model unavailable"));
        assertThrows(IllegalStateException.class,() -> service.ask(task,null,"视频里的失败问题"));
        assertNull(service.latest(task));
        var first = service.ask(task,null,"有效问题");
        assertThrows(IllegalStateException.class,() -> service.ask(task,first.conversationId(),"视频里的失败问题"));
        service.ask(task,first.conversationId(),"另一个有效问题");
        assertEquals(List.of(1,1,2,2),service.latest(task).messages().stream().map(ConversationStore.Message::turnNo).toList());
    }

    @Test void wrongTaskOrGenerationReturnsConflictWithoutInvokingTheModel() {
        var first = service.ask(task,null,"视频里的初始提问");
        var other = createTask();
        assertEquals(409,assertThrows(ResponseStatusException.class,
                () -> service.ask(other,first.conversationId(),"别的视频")).getStatusCode().value());
        assertNull(service.latest(other));
        db.update("UPDATE parse_task SET generation=2 WHERE id=?",task.id());
        var republished = new TaskStore.Task(task.id(),"SUCCEEDED",null,null,2,0,null,null,1,"timeline");
        assertEquals(409,assertThrows(ResponseStatusException.class,
                () -> service.ask(republished,first.conversationId(),"旧会话")).getStatusCode().value());
        assertEquals(409,assertThrows(ResponseStatusException.class,() -> service.latest(task)).getStatusCode().value());
        assertNull(service.latest(republished));
        verify(qa,times(1)).ask(any(),anyString(),anyString(),any());
    }

    @Test void republishingWhileModelIsInFlightCannotAppendToTheOldConversation() throws Exception {
        var first = service.ask(task,null,"开始");
        var entered = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        when(qa.ask(any(),eq("视频里的慢问题"),anyString(),any())).thenAnswer(invocation -> {
            entered.countDown();
            assertTrue(finish.await(10,TimeUnit.SECONDS));
            return ANSWER;
        });
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var pending = executor.submit(() -> service.ask(task,first.conversationId(),"视频里的慢问题"));
            try {
                assertTrue(entered.await(5,TimeUnit.SECONDS));
                db.update("UPDATE parse_task SET generation=2 WHERE id=?",task.id());
            } finally { finish.countDown(); }
            var error = assertThrows(java.util.concurrent.ExecutionException.class,() -> pending.get(5,TimeUnit.SECONDS));
            assertEquals(409,assertInstanceOf(ResponseStatusException.class,error.getCause()).getStatusCode().value());
        }
        assertEquals(2,db.queryForObject("SELECT COUNT(*) FROM qa_message WHERE conversation_id=?",Integer.class,first.conversationId()));
    }

    @Test void simultaneousFirstSubmissionsCommitConsecutiveTurnsAndSeeThePrecedingTurn() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(qa.ask(any(),eq("视频里第一问数量多少？"),anyString(),any())).thenAnswer(invocation -> {
            entered.countDown();
            assertTrue(release.await(10,TimeUnit.SECONDS));
            return ANSWER;
        });
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = executor.submit(() -> service.ask(task,null,"视频里第一问数量多少？"));
            assertTrue(entered.await(5,TimeUnit.SECONDS));
            var second = executor.submit(() -> service.ask(task,null,"刚才那个数字呢？"));
            try {
                assertThrows(TimeoutException.class,() -> second.get(200,TimeUnit.MILLISECONDS));
            } finally { release.countDown(); }
            assertEquals(first.get(5,TimeUnit.SECONDS).conversationId(),second.get(5,TimeUnit.SECONDS).conversationId());
        }
        verify(qa).ask(eq(task),eq("刚才那个数字呢？"),contains("第一问数量多少"),argThat(memory -> memory.recentMessages().size()==2));
        assertEquals(List.of(1,1,2,2),service.latest(task).messages().stream().map(ConversationStore.Message::turnNo).toList());
    }

    @Test void oneSlowConversationDoesNotBlockAnotherVideosFirstTurn() throws Exception {
        var other = createTask();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(qa.ask(eq(task),anyString(),anyString(),any())).thenAnswer(invocation -> {
            entered.countDown();
            assertTrue(release.await(10,TimeUnit.SECONDS));
            return ANSWER;
        });
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var slow = executor.submit(() -> service.ask(task,null,"第一段视频"));
            assertTrue(entered.await(5,TimeUnit.SECONDS));
            long independent;
            try {
                independent = executor.submit(() -> service.ask(other,null,"第二段视频")).get(3,TimeUnit.SECONDS).conversationId();
            } finally { release.countDown(); }
            assertNotEquals(independent,slow.get(5,TimeUnit.SECONDS).conversationId());
        }
        assertEquals(2,service.latest(task).messages().size());
        assertEquals(2,service.latest(other).messages().size());
    }

    @Test void rollingSummaryKeepsTheFirstQuestionButRestrictsOrdinaryFollowUpsToTheirTopic() {
        var store = app.getBean(ConversationStore.class);
        String first = "讲者举的仓库数字例子是什么？";
        var reply = service.ask(task,null,first);
        long id = reply.conversationId();
        for (int t=2; t<=6; t++) service.ask(task,id,"继续讨论仓库"+t);
        assertEquals(0,store.latest(task).summaryThroughTurn());
        service.ask(task,id,"继续讨论仓库7");
        assertEquals(5,store.latest(task).summaryThroughTurn());
        assertTrue(store.latest(task).summary().contains(first));
        assertFalse(store.latest(task).summary().contains("仓库6"));
        service.ask(task,id,"继续讨论仓库8");
        verify(qa).ask(eq(task),eq("继续讨论仓库8"),anyString(),argThat(m -> m.summary().contains(first)));
        service.ask(task,id,"换个话题，说说课程结尾的翻译模型");
        service.ask(task,id,"那它叫什么？");
        verify(qa).ask(eq(task),eq("那它叫什么？"),anyString(),argThat(m -> m.summary().isEmpty()));
        assertEquals(8,store.latest(task).summaryThroughTurn());
        service.ask(task,id,"继续讲翻译模型");
        service.ask(task,id,"回到我们第一轮聊的那个数字，讲者举的是什么例子？");
        verify(qa).ask(eq(task),contains("回到我们第一轮"),startsWith(first),argThat(m ->
                m.summary().contains(first) && !m.summary().contains("翻译模型") && m.previousEvidence().isEmpty()));
        assertEquals(24,service.latest(task).messages().size());
    }

    @Test void failedCompactionKeepsCommittedAnswerAndPriorSummaryThenRetries() {
        long id = service.ask(task,null,"最初的主题是销售").conversationId();
        for (int t=2; t<=9; t++) service.ask(task,id,"继续"+t);
        var store = app.getBean(ConversationStore.class);
        var old = store.latest(task);
        assertEquals(5,old.summaryThroughTurn());
        doAnswer(invocation -> {
            invocation.callRealMethod(); // The real SQL ran, so the summary transaction must roll it back.
            throw new IllegalStateException("simulated compaction failure");
        }).doCallRealMethod().when(store).saveSummary(eq(task),eq(id),eq(5),eq(8),anyString());
        service.ask(task,id,"继续10");
        assertEquals(20,service.latest(task).messages().size());
        assertEquals(old.summary(),store.latest(task).summary());
        assertEquals(5,store.latest(task).summaryThroughTurn());
        service.ask(task,id,"继续11");
        assertEquals(9,store.latest(task).summaryThroughTurn());
        store.saveSummary(task,id,5,8,"旧的慢请求");
        assertEquals(9,store.latest(task).summaryThroughTurn());
        db.update("UPDATE parse_task SET generation=2 WHERE id=?",task.id());
        app.getBean(ConversationSummary.class).refresh(task,id);
        assertEquals(9,store.latest(task).summaryThroughTurn());
    }

    @Test void summaryAblationStillRetrievesTheFirstOriginalQuestionAndDoesNotAdvanceTheCursor() {
        var store = app.getBean(ConversationStore.class);
        var without = new ConversationService(store,app.getBean(TimelineStore.class),qa,app.getBean(ConversationSummary.class),
                app.getBean(DataSourceTransactionManager.class),app.getBean(AgentSettings.class),
                app.getBean(AgentOrchestrator.class),app.getBean(AgentRunStore.class),true,true,false);
        String first = "最初提到的仓库有多少件货？";
        long id = without.ask(task,null,first).conversationId();
        for (int t=2; t<=8; t++) without.ask(task,id,"继续"+t);
        assertEquals(0,store.latest(task).summaryThroughTurn());
        without.ask(task,id,"第一轮我问的那个数值是多少？");
        verify(qa).ask(eq(task),contains("第一轮我问"),startsWith(first),argThat(m -> m.summary().isEmpty()));
        assertEquals(0,store.latest(task).summaryThroughTurn());
    }

    @Test void summaryWorkerSkipsAnInFlightTurnAndTheNextEligibleTurnCatchesUp() throws Exception {
        var store = app.getBean(ConversationStore.class);
        String first = "报告里列出了哪些指标？";
        long id = service.ask(task,null,first).conversationId();
        for (int t=2; t<=9; t++) service.ask(task,id,"继续"+t);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(qa.ask(eq(task),eq("继续第十轮"),anyString(),any())).thenAnswer(invocation -> {
            entered.countDown();
            assertTrue(release.await(10,TimeUnit.SECONDS));
            return ANSWER;
        });
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var busy = executor.submit(() -> service.ask(task,id,"继续第十轮"));
            assertTrue(entered.await(5,TimeUnit.SECONDS));
            try {
                executor.submit(() -> app.getBean(ConversationSummary.class).refresh(task,id)).get(2,TimeUnit.SECONDS);
                assertEquals(5,store.latest(task).summaryThroughTurn());
            } finally { release.countDown(); }
            busy.get(5,TimeUnit.SECONDS);
            assertEquals(8,store.latest(task).summaryThroughTurn());
        }
    }

    @Test void migratedV6ConversationRestoresTheMostRecentTopicBeforeUsingItsSummary() {
        long id = service.ask(task,null,"最开始的独立主题").conversationId();
        for (int t=2; t<=7; t++) service.ask(task,id,"继续"+t);
        service.ask(task,id,"另一个问题，片尾的模型叫什么？");
        db.update("UPDATE qa_conversation SET topic_start_turn=NULL WHERE id=?",id);
        service.ask(task,id,"它适用于什么？");
        assertEquals(8,app.getBean(ConversationStore.class).latest(task).topicStartTurn());
        verify(qa).ask(eq(task),eq("它适用于什么？"),anyString(),argThat(m -> m.summary().isEmpty()
                && m.recentMessages().stream().noneMatch(msg -> msg.content().contains("独立主题"))));
    }
}
