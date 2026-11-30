package com.videotrace.parse;

import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/** Local acceptance endpoints, enabled only for an isolated benchmark instance. */
@RestController
@ConditionalOnProperty(name = "videotrace.parse.benchmark", havingValue = "true")
@RequestMapping("/api/parse-benchmark")
class ParseBenchmarkController {
    record SyncResult(long taskId, String status, String error, Long queueMs, Long elapsedMs) {}
    private final TaskStore tasks;
    private final ParseWorker worker;
    private final ParseQueue queue;
    private final VideoParser parser;
    private final String version;

    ParseBenchmarkController(TaskStore tasks, ParseWorker worker, ParseQueue queue, VideoParser parser,
                             DeepSeekSettings settings) {
        this.tasks = tasks;
        this.worker = worker;
        this.queue = queue;
        this.parser = parser;
        // ':' is excluded from public version names, keeping the synchronous baseline separate.
        if (settings.deepSeek()) throw new IllegalArgumentException("本地基准需要 VT_PARSE_PROVIDER=mock");
        this.version = settings.version() + ":sync";
    }

    @PostMapping("/media/{mediaId}/sync")
    SyncResult synchronous(@PathVariable long mediaId) throws Exception {
        var receipt = tasks.submit(mediaId, version, false);
        worker.execute(receipt.taskId());
        var task = tasks.task(receipt.taskId());
        if (task.elapsedMs() == null) throw new ResponseStatusException(HttpStatus.CONFLICT, "该同步基准任务正在执行");
        return new SyncResult(task.id(), task.status(), task.error(), task.queueMs(), task.elapsedMs());
    }

    @PostMapping("/tasks/{taskId}/redeliver")
    void redeliver(@PathVariable long taskId) throws Exception {
        queue.send(taskId);
    }

    @GetMapping("/metrics")
    Map<String, Long> metrics() {
        return Map.of("ffmpegStarts", parser.ffmpegStarts(), "skippedTerminal", worker.skippedTerminal());
    }
}
