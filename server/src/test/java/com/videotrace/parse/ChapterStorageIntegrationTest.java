package com.videotrace.parse;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.web.server.ResponseStatusException;

@EnabledIfEnvironmentVariable(named = "VT_TEST_MYSQL_PORT", matches = "[0-9]+")
class ChapterStorageIntegrationTest {
    @Configuration(proxyBeanMethods = false)
    @EnableTransactionManagement
    static class Transactions {}

    private static AnnotationConfigApplicationContext app;
    private static TaskStore tasks;
    private static JdbcTemplate db;
    private static ChapterStore chapters;
    private static ParseController controller;
    private long taskId;
    private long mediaId;
    private long generation;

    private final String timeline = """
            {"durationSeconds":10,"hasAudio":true,"transcriptSource":"DeepSeek ASR",
             "frames":[{"timeSeconds":7,"objectKey":"test/tail.jpg"}],
             "report":{"summary":"概览","sections":[]},"segments":[]}
            """;
    private final VideoContext context = VideoContext.from(List.of(new VideoParser.Frame(7, "test/tail.jpg")),
            List.of(new VideoParser.Segment(3, 8, "跨窗口语音")), List.of(new VideoContext.ScreenText(7, "尾章文字")));
    private List<VideoChapter> approved(String endCitation) {
        return List.of(new VideoChapter(0, 0, 5, "第一章", "概述", List.of()),
                new VideoChapter(1, 5, 10, "第二章", "片尾说明", List.of(
                        new VideoReport.Section(7, 7, "画面出现文字", endCitation),
                        new VideoReport.Section(3, 8, "语音跨越章节边界", "T0"))));
    }

    @BeforeAll static void configure() {
        var source = new DriverManagerDataSource("jdbc:mysql://127.0.0.1:" + System.getenv("VT_TEST_MYSQL_PORT")
                + "/videotrace?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC", "videotrace",
                System.getenv("VT_TEST_DB_PASSWORD"));
        Flyway.configure().dataSource(source).load().migrate();
        app = new AnnotationConfigApplicationContext();
        app.registerBean(DataSource.class, () -> source);
        app.registerBean(DataSourceTransactionManager.class, () -> new DataSourceTransactionManager(source));
        app.registerBean(JdbcTemplate.class, () -> new JdbcTemplate(source));
        app.registerBean(ObjectMapper.class, () -> new ObjectMapper());
        app.registerBean(ParseLimits.class, () -> mock(ParseLimits.class));
        app.register(Transactions.class, TaskStore.class, ChapterStore.class, TimelineStore.class);
        app.refresh();
        db = app.getBean(JdbcTemplate.class);
        tasks = app.getBean(TaskStore.class);
        chapters = app.getBean(ChapterStore.class);
        controller = new ParseController(tasks, new ObjectMapper(), mock(VideoParser.class), mock(DeepSeekSettings.class), chapters);
    }

    @BeforeEach void createTask() {
        String md5 = UUID.randomUUID().toString().replace("-", "");
        db.update("INSERT INTO media_file(identifier,filename,total_size,object_key) VALUES(?,?,?,?)", md5, "storage-test", 1, "test/" + md5);
        mediaId = db.queryForObject("SELECT id FROM media_file WHERE identifier=?", Long.class, md5);
        taskId = tasks.submit(mediaId, "chapter-storage-test", false).taskId();
        generation = tasks.begin(taskId);
    }

    @AfterEach void removeTestRecords() {
        db.update("DELETE FROM parse_outbox WHERE task_id=?", taskId);
        db.update("DELETE FROM parse_task WHERE media_id=?", mediaId);
        db.update("DELETE FROM media_file WHERE id=?", mediaId);
    }

    @AfterAll static void stop() {
        if (app != null) app.close();
    }

    @Test void publishesOnlyOnceAndRebuildsPublicTimelineFromSourceRows() throws Exception {
        long takeover = tasks.begin(taskId);
        assertFalse(tasks.succeedWithChapters(taskId, generation, timeline, context, approved("O0")));
        assertTrue(controller.chapters(taskId).isEmpty());
        assertTrue(tasks.succeedWithChapters(taskId, takeover, timeline, context, approved("O0")));
        assertFalse(tasks.succeedWithChapters(taskId, takeover, timeline, context, approved("O0")));
        assertEquals(2, controller.chapters(taskId).size());
        assertEquals(approved("O0").getFirst(), controller.chapter(taskId, 0));
        assertEquals(approved("O0").getLast(), controller.chapter(taskId, 1));
        assertNull(chapters.chapter(taskId, 2));
        assertEquals("test/tail.jpg", tasks.frameObjectKey(taskId, 0));
        assertNull(tasks.frameObjectKey(taskId, 1));
        var exposed = controller.view(taskId).timeline();
        assertEquals(2, exposed.chapterCount());
        assertEquals(context, exposed.context());
        assertEquals(List.of(new VideoParser.Segment(3, 8, "跨窗口语音")), exposed.segments());
        assertFalse(tasks.task(taskId).timeline().contains("segments"));
    }

    @Test void invalidCitationRollsBackTaskAndEveryChildRowThenSameGenerationCanRecover() {
        assertThrows(DataIntegrityViolationException.class, () ->
                tasks.succeedWithChapters(taskId, generation, timeline, context, approved("O999")));
        var state = tasks.task(taskId);
        assertNull(state.timeline());
        assertEquals("RUNNING", state.status());
        assertNull(state.sourceExpiresAt());
        assertNull(state.resultsExpireAt());
        assertEquals(0, state.chapterCount());
        assertTrue(chapters.context(taskId).evidence().isEmpty());
        assertTrue(chapters.headings(taskId).isEmpty());
        assertTrue(tasks.succeedWithChapters(taskId, generation, timeline, context, approved("O0")));
    }

    @Test void deadlinesStartOnSuccessAndExpiredSourceDoesNotHideRetainedResults() throws Exception {
        assertNull(tasks.task(taskId).sourceExpiresAt());
        assertNull(tasks.task(taskId).resultsExpireAt());
        assertTrue(tasks.succeedWithChapters(taskId, generation, timeline, context, approved("O0")));
        var published = controller.view(taskId);
        assertTrue(published.sourceAvailable());
        assertEquals(java.time.Duration.ofDays(29), java.time.Duration.between(published.sourceExpiresAt(), published.resultsExpireAt()));
        assertEquals(86400L, db.queryForObject("""
                SELECT TIMESTAMPDIFF(SECOND,t.finished_at,m.source_expires_at) FROM parse_task t
                JOIN media_file m ON m.id=t.media_id WHERE t.id=?
                """, Long.class, taskId));
        db.update("UPDATE media_file SET source_expires_at=NOW(6)-INTERVAL 1 SECOND WHERE id=?",mediaId);
        assertFalse(controller.view(taskId).sourceAvailable());
        assertEquals(2,controller.chapters(taskId).size());
        assertEquals("test/tail.jpg",tasks.frameObjectKey(taskId,0));
        assertEquals(taskId,tasks.submit(mediaId,"chapter-storage-test",false).taskId());
        assertEquals(410,assertThrows(ResponseStatusException.class,() -> tasks.submit(mediaId,"another-version",false)).getStatusCode().value());

        db.update("UPDATE parse_task SET results_expires_at=NOW(6) WHERE id=?",taskId);
        assertEquals(410,assertThrows(ResponseStatusException.class,() -> controller.view(taskId)).getStatusCode().value());
        assertNull(tasks.frameObjectKey(taskId,0));
        assertNull(tasks.lookup(mediaId,"chapter-storage-test"));
        var settings = mock(DeepSeekSettings.class);
        when(settings.version()).thenReturn("chapter-storage-test");
        var api = new ParseController(tasks, new ObjectMapper(), mock(VideoParser.class),settings,chapters);
        assertEquals(410,assertThrows(ResponseStatusException.class,() -> api.lookup(mediaId)).getStatusCode().value());
        db.update("UPDATE media_file SET source_expires_at=NOW(6)+INTERVAL 1 DAY WHERE id=?",mediaId);
        assertEquals(204,api.lookup(mediaId).getStatusCode().value());
        var replacement = tasks.submit(mediaId,"chapter-storage-test",false);
        assertNotEquals(taskId,replacement.taskId());
        assertEquals("QUEUED",replacement.status());
        assertEquals(1,db.update("DELETE FROM parse_result_cleanup WHERE task_id=?",taskId));
    }

    @Test void refusesToPublishGapsOrMissingTail() {
        var good = approved("O0");
        assertThrows(IllegalArgumentException.class, () ->
                tasks.succeedWithChapters(taskId, generation, timeline, context, List.of(good.getFirst())));
        var gap = new VideoChapter(1, 6, 10, "缺少一秒", "结尾", List.of());
        assertThrows(IllegalArgumentException.class, () ->
                tasks.succeedWithChapters(taskId, generation, timeline, context, List.of(good.getFirst(), gap)));
        assertEquals("RUNNING", tasks.task(taskId).status());
        assertTrue(chapters.headings(taskId).isEmpty());
    }

    @Test void timelinePublicationFencesAndRollsBackRowsAndIndexJobTogether() {
        db.update("UPDATE parse_task SET pipeline='timeline' WHERE id=?",taskId);
        var rows = TimelineAssembler.assemble(10,context,java.util.Map.of(),10);
        var checked = app.getBean(TimelineStore.class);
        var bad = new TimelineEntry(42,0,1,"错误行序",rows.getFirst().src());
        assertThrows(IllegalArgumentException.class,() -> tasks.succeedWithTimeline(taskId,generation,timeline,
                context,approved("O0"),List.of(bad),"test-index"));
        assertEquals("RUNNING",tasks.task(taskId).status());
        assertTrue(chapters.headings(taskId).isEmpty());
        assertTrue(tasks.succeedWithTimeline(taskId,generation,timeline,context,approved("O0"),rows,"test-index"));
        assertFalse(tasks.succeedWithTimeline(taskId,generation,timeline,context,approved("O0"),rows,"test-index"));
        assertEquals(rows,checked.all(taskId,generation));
        assertTrue(checked.all(taskId,generation+1).isEmpty());
        assertEquals(rows,checked.between(taskId,generation,6,7));
        var saved = rows.getFirst();
        assertEquals(saved, checked.representative(taskId, generation, 6, 7));
        assertNull(checked.representative(taskId, generation + 1, 6, 7));
        assertNull(checked.representative(taskId, generation, saved.endSeconds(), saved.endSeconds() + 1));
        assertEquals(rows, checked.at(taskId, generation, saved.startSeconds()));
        assertTrue(checked.at(taskId, generation, saved.endSeconds()).isEmpty());
        assertTrue(checked.at(taskId, generation, Math.nextDown(saved.startSeconds())).isEmpty());
        assertEquals(rows,checked.bySeq(taskId,generation,List.of(0)));
        assertEquals("PENDING",db.queryForObject("SELECT status FROM parse_index_job WHERE task_id=?",String.class,taskId));
    }

    @Test void previousCitationsReadAtMostThreeRealRowsFromTheSameTaskAndGeneration() {
        var store = app.getBean(TimelineStore.class);
        var rows = java.util.stream.IntStream.range(0, 5).mapToObj(i -> new TimelineEntry(i, i, i + 1,
                "原文 " + i, List.of(new TimelineSource(VideoContext.Source.ASR, "T" + i, null)))).toList();
        store.save(taskId, generation, rows);
        assertEquals(List.of(rows.get(0), rows.get(2), rows.get(3)), store.evidenceBySeq(taskId, generation,
                java.util.Arrays.asList(null, -1, 3, 3, 2, 0, 4)));
        assertTrue(store.evidenceBySeq(taskId, generation + 1, List.of(0)).isEmpty());
        assertTrue(store.evidenceBySeq(-1, generation, List.of(0)).isEmpty());
        assertTrue(store.evidenceBySeq(taskId, generation, List.of(99)).isEmpty());
    }

    @Test void overviewSampleIncludesOpeningAndClosingFramesAndPrefersTextInMixedBuckets() {
        var store = app.getBean(TimelineStore.class);
        var rows = java.util.stream.IntStream.range(0, 15).mapToObj(i -> new TimelineEntry(i, i, i + 1,
                i == 7 ? "中段字幕" : "", List.of(new TimelineSource(VideoContext.Source.FRAME, "F" + i, i)))).toList();
        store.save(taskId, generation, rows);
        assertEquals(List.of(rows.get(0), rows.get(7), rows.get(14)), store.sample(taskId, generation, 3));
        assertTrue(store.sample(taskId, generation + 1, 3).isEmpty());
    }

    @Test void timelineResumeRenewsOnlyFailedStepsAndKeepsLifetimeAttempts() {
        db.update("UPDATE parse_task SET pipeline='timeline' WHERE id=?",taskId);
        assertEquals(1,tasks.reserveCall(taskId,generation,"asr-w0-0"));
        assertTrue(tasks.completeCall(taskId,generation,"asr-w0-0","{\"text\":\"已完成\"}"));
        for(int i=1;i<=3;i++) assertEquals(i,tasks.reserveCall(taskId,generation,"asr-w0-1"));
        assertTrue(tasks.fail(taskId,generation,"临时故障"));
        assertEquals("QUEUED",tasks.resumeOcr(taskId,"chapter-storage-test",true).status());
        long next = tasks.begin(taskId);
        assertNotNull(tasks.cachedCall(taskId,"asr-w0-0"));
        assertEquals(1,tasks.reserveCall(taskId,next,"asr-w0-1"));
        assertEquals(5,tasks.task(taskId).attempts());
    }

    @Test void oldSnapshotsStillExposeTheirReportAndFramesWithoutChapters() throws Exception {
        assertTrue(tasks.succeed(taskId, generation, timeline));
        var result = controller.view(taskId).timeline();
        assertEquals("概览", result.report().summary());
        assertEquals(0, result.chapterCount());
        assertTrue(controller.chapters(taskId).isEmpty());
        assertNull(chapters.chapter(taskId, 0));
        assertEquals("test/tail.jpg", tasks.frameObjectKey(taskId, 0));
    }

    private void checkpoint(String step, String id) throws Exception {
        var json = app.getBean(ObjectMapper.class);
        var envelope = json.createObjectNode();
        var choice = envelope.putArray("choices").addObject();
        choice.put("finish_reason", "stop").putObject("message").put("content",
                json.createObjectNode().put("frameId", id).put("text", "画面文字").toString());
        assertEquals(1, tasks.reserveCall(taskId, generation, step));
        assertTrue(tasks.completeCall(taskId, generation, step, json.writeValueAsString(envelope)));
    }

    @Test void explicitResumeRequeuesOriginalTaskOnceAndPreservesCheckpointsAndBudgets() throws Exception {
        String version = "chapter-storage-test";
        var settings = mock(DeepSeekSettings.class);
        when(settings.deepSeek()).thenReturn(true);
        when(settings.pipeline()).thenReturn("legacy");
        when(settings.configured()).thenReturn(true);
        when(settings.version()).thenReturn(version);
        var api = new ParseController(tasks, app.getBean(ObjectMapper.class), mock(VideoParser.class), settings, chapters);
        db.update("INSERT INTO parse_outbox(task_id,sent_at) VALUES(?,NOW(6))", taskId);
        checkpoint("ocr-4", "F4");
        String originalResponse = tasks.cachedCall(taskId, "ocr-4");
        assertTrue(tasks.fail(taskId, generation, TaskStore.LEGACY_OCR_ERROR));
        assertTrue(api.lookup(mediaId).getBody().retryable());
        assertEquals("FAILED", api.submit(mediaId).getBody().status());
        assertFalse(tasks.pendingDispatch(version).contains(taskId));

        when(settings.configured()).thenReturn(false);
        assertFalse(api.view(taskId).retryable());
        assertEquals(503, assertThrows(ResponseStatusException.class, () -> api.resume(taskId)).getStatusCode().value());
        when(settings.configured()).thenReturn(true);
        when(settings.version()).thenReturn("other-version");
        assertFalse(api.view(taskId).retryable());
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> api.resume(taskId)).getStatusCode().value());
        when(settings.version()).thenReturn(version);

        var expected = new TaskStore.Receipt(taskId, "QUEUED");
        var resumed = api.resume(taskId);
        assertEquals(202, resumed.getStatusCode().value());
        assertEquals(expected, resumed.getBody());
        assertTrue(tasks.pendingDispatch(version).contains(taskId));
        tasks.dispatched(taskId);
        assertEquals(expected, api.resume(taskId).getBody());
        assertFalse(tasks.pendingDispatch(version).contains(taskId));
        assertEquals(originalResponse, tasks.cachedCall(taskId, "ocr-4"));
        assertEquals(1, tasks.task(taskId).attempts());
        assertEquals(generation, tasks.task(taskId).generation());
        assertNull(tasks.task(taskId).error());
        assertNull(tasks.task(taskId).elapsedMs());
        long next = tasks.begin(taskId);
        assertEquals(generation + 1, next);
        assertFalse(tasks.succeed(taskId, generation, timeline));
        assertTrue(tasks.succeed(taskId, next, timeline));
        assertEquals("SUCCEEDED", api.resume(taskId).getBody().status());
        assertFalse(api.view(taskId).retryable());
    }

    @Test void ignoresEarlierCandidateIfTheLastOcrBatchHasTheWrongFrameId() throws Exception {
        checkpoint("ocr-4", "F4");
        checkpoint("ocr-12", "F0");
        assertTrue(tasks.fail(taskId, generation, TaskStore.LEGACY_OCR_ERROR));
        assertFalse(tasks.canResumeOcr(taskId, "chapter-storage-test"));
        assertEquals(409, assertThrows(ResponseStatusException.class,
                () -> tasks.resumeOcr(taskId, "chapter-storage-test", true)).getStatusCode().value());
        assertEquals("FAILED", tasks.task(taskId).status());
    }

    @Test void newSpecificFailureCannotBeRequeuedEvenWithALegacyCheckpoint() throws Exception {
        checkpoint("ocr-0", "F0");
        assertTrue(tasks.fail(taskId, generation, "DeepSeek OCR 响应无效，缺少有效的 frames 数组"));
        assertFalse(tasks.canResumeOcr(taskId, "chapter-storage-test"));
        assertEquals(409, assertThrows(ResponseStatusException.class,
                () -> tasks.resumeOcr(taskId, "chapter-storage-test", true)).getStatusCode().value());
    }
}
