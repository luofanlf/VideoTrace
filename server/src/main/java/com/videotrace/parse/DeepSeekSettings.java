package com.videotrace.parse;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
class DeepSeekSettings {
    private final String provider;
    private final String key;
    private final URI base;
    private final String version;

    private final String pipeline;
    final double timelineWindow;
    final double batchSeconds;
    final int batchChars;

    DeepSeekSettings(String provider, String key, URI base, String version, double windowSeconds,
                     int framesPerWindow, double sceneThreshold, double minInterval) {
        this(provider,key,base,version,windowSeconds,framesPerWindow,sceneThreshold,minInterval,"legacy",10,300,6000);
    }

    @org.springframework.beans.factory.annotation.Autowired
    DeepSeekSettings(@Value("${VT_PARSE_PROVIDER:deepseek}") String provider,
                     @Value("${DEEPSEEK_API_KEY:}") String key,
                     @Value("${videotrace.deepseek-base-url:https://api.deepseek.com}") URI base,
                     @Value("${videotrace.parse.version:}") String configuredVersion,
                     @Value("${VT_PARSE_WINDOW_SECONDS:120}") double windowSeconds,
                     @Value("${VT_PARSE_FRAMES_PER_WINDOW:${VT_PARSE_MAX_FRAMES:12}}") int framesPerWindow,
                     @Value("${VT_PARSE_SCENE_THRESHOLD:0.4}") double sceneThreshold,
                     @Value("${VT_PARSE_FRAME_INTERVAL_SECONDS:2}") double minInterval,
                     @Value("${videotrace.parse.pipeline:${VT_PARSE_PIPELINE:legacy}}") String pipeline,
                     @Value("${videotrace.parse.timeline-window-seconds:${VT_TIMELINE_WINDOW_SECONDS:10}}") double timelineWindow,
                     @Value("${videotrace.parse.outline-batch-seconds:${VT_OUTLINE_BATCH_SECONDS:300}}") double batchSeconds,
                     @Value("${videotrace.parse.outline-batch-chars:${VT_OUTLINE_BATCH_CHARS:6000}}") int batchChars) {
        if (!Set.of("legacy","timeline").contains(pipeline) || ("timeline".equals(pipeline) && !"deepseek".equals(provider)))
            throw new IllegalArgumentException("timeline 流水线需要 DeepSeek 解析服务");
        if (!Double.isFinite(timelineWindow) || timelineWindow <= 0 || !Double.isFinite(batchSeconds)
                || batchSeconds <= 0 || batchChars < 256 || batchChars > 6000)
            throw new IllegalArgumentException("时间轴或大纲批次配置无效");
        this.pipeline = pipeline;
        this.timelineWindow = timelineWindow;
        this.batchSeconds = batchSeconds;
        this.batchChars = batchChars;
        if (!Set.of("deepseek", "mock").contains(provider)) throw new IllegalArgumentException("VT_PARSE_PROVIDER 应为 deepseek 或 mock");
        this.provider = provider;
        this.key = key.strip();
        this.base = base;
        // Permit a loopback HTTP provider for contract tests; API keys normally go only to DeepSeek.
        if (!("https://api.deepseek.com".equals(base.toString()) ||
                ("http".equals(base.getScheme()) && "127.0.0.1".equals(base.getHost()) && base.getUserInfo() == null))) {
            throw new IllegalArgumentException("无效的 DeepSeek 服务地址");
        }
        String revision = configuredVersion.isBlank() ? (deepSeek() ? "scene-v1" : "scene-v1-mock") : configuredVersion;
        String baseVersion = deepSeek() ? "ds-" + revision : revision;
        if (!baseVersion.matches("[a-zA-Z0-9._-]{1,55}") || (!deepSeek() && (baseVersion.startsWith("ds-") || baseVersion.startsWith("tl-")))) {
            throw new IllegalArgumentException("无效的解析版本名，ds- 前缀保留给 DeepSeek");
        }
        if ("timeline".equals(pipeline)) {
            String layout = baseVersion + "|" + windowSeconds + "|" + framesPerWindow + "|" + sceneThreshold
                    + "|" + minInterval + "|" + timelineWindow + "|" + batchSeconds + "|" + batchChars;
            this.version = "tl-v1-" + UUID.nameUUIDFromBytes(layout.getBytes(StandardCharsets.UTF_8));
        } else if (!deepSeek()) {
            this.version = baseVersion;
        } else if (windowSeconds == 120 && framesPerWindow == 12 && sceneThreshold == 0.4 && minInterval == 2) {
            this.version = baseVersion + "-chap3";
        } else {
            // A saved ASR clip, OCR batch or draft is valid only for the same window and sampling plan.
            String plan = baseVersion + "|" + windowSeconds + "|" + framesPerWindow + "|" + sceneThreshold + "|" + minInterval;
            this.version = "ds-chap3-" + UUID.nameUUIDFromBytes(plan.getBytes(StandardCharsets.UTF_8));
        }
    }

    String pipeline() { return pipeline; }
    String provider() { return provider; }
    boolean deepSeek() { return "deepseek".equals(provider); }
    boolean configured() { return !deepSeek() || !key.isBlank(); }
    String version() { return version; }
    String apiKey() { return key; }
    URI endpoint(String path) { return base.resolve(path); }
}
