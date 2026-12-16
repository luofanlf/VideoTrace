package com.videotrace.parse;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
class DeepSeekSettings {
    private final String key;
    private final URI base;
    private final String version;
    final double timelineWindow;
    final double batchSeconds;
    final int batchChars;

    DeepSeekSettings(String key, URI base, String version, double windowSeconds, int framesPerWindow,
                     double sceneThreshold, double minInterval) {
        this(key, base, version, windowSeconds, framesPerWindow, sceneThreshold, minInterval, 10, 300, 6000);
    }

    @org.springframework.beans.factory.annotation.Autowired
    DeepSeekSettings(@Value("${DEEPSEEK_API_KEY:}") String key,
                     @Value("${videotrace.deepseek-base-url:https://api.deepseek.com}") URI base,
                     @Value("${videotrace.parse.version:}") String configuredVersion,
                     @Value("${VT_PARSE_WINDOW_SECONDS:120}") double windowSeconds,
                     @Value("${VT_PARSE_FRAMES_PER_WINDOW:${VT_PARSE_MAX_FRAMES:12}}") int framesPerWindow,
                     @Value("${VT_PARSE_SCENE_THRESHOLD:0.4}") double sceneThreshold,
                     @Value("${VT_PARSE_FRAME_INTERVAL_SECONDS:2}") double minInterval,
                     @Value("${videotrace.parse.timeline-window-seconds:${VT_TIMELINE_WINDOW_SECONDS:10}}") double timelineWindow,
                     @Value("${videotrace.parse.outline-batch-seconds:${VT_OUTLINE_BATCH_SECONDS:300}}") double batchSeconds,
                     @Value("${videotrace.parse.outline-batch-chars:${VT_OUTLINE_BATCH_CHARS:6000}}") int batchChars) {
        if (!Double.isFinite(timelineWindow) || timelineWindow <= 0 || !Double.isFinite(batchSeconds)
                || batchSeconds <= 0 || batchChars < 256 || batchChars > 6000)
            throw new IllegalArgumentException("时间轴或大纲批次配置无效");
        this.timelineWindow = timelineWindow;
        this.batchSeconds = batchSeconds;
        this.batchChars = batchChars;
        this.key = key.strip();
        this.base = base;
        // Permit a loopback HTTP provider for contract tests; API keys normally go only to DeepSeek.
        if (!("https://api.deepseek.com".equals(base.toString()) ||
                ("http".equals(base.getScheme()) && "127.0.0.1".equals(base.getHost()) && base.getUserInfo() == null))) {
            throw new IllegalArgumentException("无效的 DeepSeek 服务地址");
        }
        String revision = configuredVersion.isBlank() ? "scene-v1" : configuredVersion;
        String baseVersion = "ds-" + revision;
        if (!baseVersion.matches("[a-zA-Z0-9._-]{1,55}"))
            throw new IllegalArgumentException("无效的解析版本名，ds- 前缀保留给 DeepSeek");
        String layout = baseVersion + "|" + windowSeconds + "|" + framesPerWindow + "|" + sceneThreshold
                + "|" + minInterval + "|" + timelineWindow + "|" + batchSeconds + "|" + batchChars;
        this.version = "tl-v1-" + UUID.nameUUIDFromBytes(layout.getBytes(StandardCharsets.UTF_8));
    }

    boolean configured() { return !key.isBlank(); }
    String version() { return version; }
    String apiKey() { return key; }
    URI endpoint(String path) { return base.resolve(path); }
}
