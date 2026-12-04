package com.videotrace.parse;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.List;
import java.util.stream.IntStream;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api")
public class ParseController {
    record Frame(double timeSeconds, String url) {}
    record Timeline(double durationSeconds, boolean hasAudio, String transcriptSource,
                    List<Frame> frames, List<VideoParser.Segment> segments, VideoReport report, VideoContext context, int chapterCount) {}
    record TaskView(long taskId, String status, String error, Timeline timeline,
                    long generation, int attempts, Long queueMs, Long elapsedMs, boolean retryable, String pipeline,
                    String indexStatus, String indexError, boolean sourceAvailable, Instant sourceExpiresAt, Instant resultsExpireAt) {}

    private final TaskStore tasks;
    private final ObjectMapper json;
    private final VideoParser parser;
    private final DeepSeekSettings settings;
    private final ChapterStore chapters;

    private final TimelineStore timelineStore;
    private final RetrievalService retrieval;
    private final ConversationService conversations;
    private final IndexService indexes;
    private final boolean debug;

    ParseController(TaskStore tasks, ObjectMapper json, VideoParser parser,
                    DeepSeekSettings settings, ChapterStore chapters) {
        this(tasks, json, parser, settings, chapters, null, null, null, null, false);
    }

    @Autowired
    ParseController(TaskStore tasks, ObjectMapper json, VideoParser parser,
                    DeepSeekSettings settings, ChapterStore chapters, TimelineStore timelineStore, RetrievalService retrieval,
                    ConversationService conversations, IndexService indexes,
                    @Value("${videotrace.qa.debug:${VT_QA_DEBUG:false}}") boolean debug) {
        this.timelineStore = timelineStore;
        this.retrieval = retrieval;
        this.conversations = conversations;
        this.indexes = indexes;
        this.debug = debug;
        this.tasks = tasks;
        this.json = json;
        this.parser = parser;
        this.settings = settings;
        this.chapters = chapters;
    }

    record ParseConfig(String provider, boolean configured, String pipeline) {}

    @GetMapping("/parse-config")
    ParseConfig config() { return new ParseConfig(settings.provider(), settings.configured(), settings.pipeline()); }

    @PostMapping("/media/{mediaId}/parse")
    ResponseEntity<TaskStore.Receipt> submit(@PathVariable long mediaId) {
        if (!settings.configured()) {
            var existing = tasks.lookup(mediaId, settings.version());
            if (existing != null) return ResponseEntity.accepted().body(existing);
            tasks.requireSourceIfKnown(mediaId);
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "请在服务端配置 DEEPSEEK_API_KEY 并重启");
        }
        return ResponseEntity.accepted().body(tasks.submit(mediaId, settings.version(), true, settings.pipeline()));
    }

    @GetMapping("/media/{mediaId}/parse")
    ResponseEntity<TaskView> lookup(@PathVariable long mediaId) throws Exception {
        TaskStore.Receipt receipt = tasks.lookup(mediaId, settings.version());
        if (receipt != null) return ResponseEntity.ok(view(receipt.taskId()));
        tasks.requireSourceIfKnown(mediaId);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/parse-tasks/{taskId}/resume")
    ResponseEntity<TaskStore.Receipt> resume(@PathVariable long taskId) {
        return ResponseEntity.accepted().body(tasks.resumeOcr(taskId, settings.version(), settings.deepSeek() && settings.configured()));
    }

    @GetMapping("/parse-tasks/{taskId}")
    TaskView view(@PathVariable long taskId) throws JsonProcessingException {
        TaskStore.Task task = requireTask(taskId);
        Timeline timeline = null;
        if (task.timeline() != null) {
            VideoParser.Timeline result = json.readValue(task.timeline(), VideoParser.Timeline.class);
            List<Frame> frames = IntStream.range(0, result.frames().size()).mapToObj(index ->
                    new Frame(result.frames().get(index).timeSeconds(), "/api/parse-tasks/" + taskId + "/frames/" + index)).toList();
            VideoContext context = result.context();
            List<VideoParser.Segment> segments = result.segments();
            if (task.chapterCount() > 0) {
                context = chapters.context(taskId);
                segments = context.evidence().stream().filter(item -> item.source() == VideoContext.Source.ASR)
                        .map(item -> new VideoParser.Segment(item.startSeconds(), item.endSeconds(), item.text())).toList();
            }
            timeline = new Timeline(result.durationSeconds(), result.hasAudio(), result.transcriptSource(),
                    frames, segments, result.report(), context, task.chapterCount());
        }
        boolean retryable = task.sourceAvailable() && "FAILED".equals(task.status()) && settings.deepSeek() && settings.configured()
                && tasks.canResume(taskId, settings.version());
        IndexService.State state = "timeline".equals(task.pipeline()) && "SUCCEEDED".equals(task.status())
                ? indexes.status(taskId, task.generation()) : null;
        return new TaskView(task.id(), task.status(), task.error(), timeline, task.generation(), task.attempts(),
                task.queueMs(), task.elapsedMs(), retryable, task.pipeline(), state == null ? null : state.status(),
                state == null ? null : state.error(), task.sourceAvailable(), task.sourceExpiresAt(), task.resultsExpireAt());
    }

    record Question(String question, RetrievalService.Mode mode, Long conversationId) {}

    @GetMapping("/parse-tasks/{taskId}/timeline")
    List<TimelineEntry> timeline(@PathVariable long taskId) {
        var task = publishedTimeline(taskId);
        return timelineStore.all(taskId, task.generation());
    }

    @PostMapping("/parse-tasks/{taskId}/ask")
    ConversationService.Answer ask(@PathVariable long taskId, @RequestBody Question input) {
        String question = question(input);
        return conversations.ask(qaTask(taskId), input.conversationId(), question);
    }

    @PostMapping("/parse-tasks/{taskId}/ask-single")
    QaService.Answer askSingle(@PathVariable long taskId, @RequestBody Question input) {
        if (!debug) throw notFound();
        String question = question(input);
        return conversations.single(qaTask(taskId), question);
    }

    private TaskStore.Task qaTask(long id) {
        var task = publishedTimeline(id);
        if (!settings.deepSeek() || !settings.configured())
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "请在服务端配置问答模型");
        return task;
    }

    @GetMapping("/parse-tasks/{taskId}/conversation")
    ResponseEntity<ConversationService.History> conversation(@PathVariable long taskId) {
        var history = conversations.latest(publishedTimeline(taskId));
        return history == null ? ResponseEntity.noContent().build() : ResponseEntity.ok(history);
    }

    @GetMapping("/parse-tasks/{taskId}/conversations")
    List<ConversationStore.Session> sessions(@PathVariable long taskId) {
        return conversations.sessions(publishedTimeline(taskId));
    }

    @PostMapping("/parse-tasks/{taskId}/conversations")
    ConversationStore.Session createSession(@PathVariable long taskId) {
        return conversations.create(publishedTimeline(taskId));
    }

    @GetMapping("/parse-tasks/{taskId}/conversations/{conversationId}")
    ConversationService.History history(@PathVariable long taskId, @PathVariable long conversationId) {
        return conversations.history(publishedTimeline(taskId),conversationId);
    }

    @PostMapping("/parse-tasks/{taskId}/retrieve")
    RetrievalService.Result retrieve(@PathVariable long taskId, @RequestBody Question input) {
        if (!debug) throw notFound();
        String question = question(input);
        var mode = input.mode() == null ? RetrievalService.Mode.HYBRID_ROUTED : input.mode();
        return retrieval.retrieve(publishedTimeline(taskId), question, mode);
    }

    @GetMapping("/parse-tasks/{taskId}/index")
    IndexService.State indexStatus(@PathVariable long taskId) {
        var task = publishedTimeline(taskId);
        return indexes.status(taskId, task.generation());
    }

    @PostMapping("/parse-tasks/{taskId}/reindex")
    ResponseEntity<Void> reindex(@PathVariable long taskId) {
        var task = publishedTimeline(taskId);
        indexes.requestReindex(taskId, task.generation());
        return ResponseEntity.accepted().build();
    }

    private TaskStore.Task publishedTimeline(long id) {
        var task = tasks.taskMetadata(id);
        if (task == null) throw notFound();
        if (!"timeline".equals(task.pipeline()) || !"SUCCEEDED".equals(task.status()) || task.chapterCount() == 0)
            throw new ResponseStatusException(HttpStatus.CONFLICT, "请先完成时间轴解析");
        return task;
    }

    private static String question(Question input) {
        if (input == null || input.question() == null || input.question().isBlank() || input.question().length() > 500)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "问题不能为空且最多 500 字");
        return input.question().strip();
    }

    @GetMapping("/parse-tasks/{taskId}/chapters")
    List<ChapterStore.Heading> chapters(@PathVariable long taskId) {
        if (!tasks.exists(taskId)) throw notFound();
        return chapters.headings(taskId);
    }

    @GetMapping("/parse-tasks/{taskId}/chapters/{index}")
    VideoChapter chapter(@PathVariable long taskId, @PathVariable int index) {
        var chapter = chapters.chapter(taskId, index);
        if (chapter == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到该任务的章节");
        return chapter;
    }

    @GetMapping(value = "/parse-tasks/{taskId}/frames/{index}", produces = MediaType.IMAGE_JPEG_VALUE)
    ResponseEntity<InputStreamResource> frame(@PathVariable long taskId, @PathVariable int index) throws Exception {
        String key = tasks.frameObjectKey(taskId, index);
        if (key == null) throw notFound();
        return ResponseEntity.ok().contentType(MediaType.IMAGE_JPEG)
                .body(new InputStreamResource(parser.openFrame(key)));
    }

    private TaskStore.Task requireTask(long id) {
        var task = tasks.task(id);
        if (task == null) throw notFound();
        return task;
    }

    private static ResponseStatusException notFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到解析任务或画面");
    }
}
