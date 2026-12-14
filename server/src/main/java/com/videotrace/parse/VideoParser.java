package com.videotrace.parse;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.minio.GetObjectArgs;
import io.minio.MinioClient;
import io.minio.RemoveObjectArgs;
import io.minio.UploadObjectArgs;
import io.minio.errors.ErrorResponseException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class VideoParser {
    public record Frame(double timeSeconds, String objectKey) {}
    public record Segment(double startSeconds, double endSeconds, String text) {}
    public record Timeline(double durationSeconds, boolean hasAudio, List<Frame> frames,
                           List<Segment> segments, String transcriptSource, VideoReport report, VideoContext context) {
        public Timeline(double durationSeconds, boolean hasAudio, List<Frame> frames, List<Segment> segments,
                        String transcriptSource, VideoReport report) {
            this(durationSeconds, hasAudio, frames, segments, transcriptSource, report, null);
        }
        public Timeline(double durationSeconds, boolean hasAudio, List<Frame> frames, List<Segment> segments, String transcriptSource) {
            this(durationSeconds, hasAudio, frames, segments, transcriptSource, null);
        }
    }

    @FunctionalInterface
    public interface Transcriber {
        List<Segment> transcribe(Path wav, double durationSeconds) throws Exception;
    }

    @FunctionalInterface
    interface WindowTranscriber {
        List<Segment> transcribe(Path wav, double durationSeconds, int windowIndex) throws Exception;
    }

    @FunctionalInterface
    interface Ocr {
        List<VideoContext.ScreenText> recognize(List<MediaExtractor.Still> frames) throws Exception;
    }

    public static class InvalidMediaException extends IOException {
        public InvalidMediaException(String message) { super(message); }
        public InvalidMediaException(String message, Throwable cause) { super(message, cause); }
    }

    private static final Logger log = LoggerFactory.getLogger(VideoParser.class);
    private final MinioClient storage;
    private final String bucket;
    private final MediaExtractor extractor;
    private final ParseBranches branches;
    private final AtomicLong ffmpegStarts = new AtomicLong();

    private final int framesPerWindow;
    private final double windowSeconds;

    public VideoParser(MinioClient storage, String bucket, ObjectMapper json, String ffmpeg, String ffprobe,
                       int timeoutSeconds, double sceneThreshold, double minFrameInterval, int maxFrames, ParseBranches branches) {
        this(storage, bucket, json, ffmpeg, ffprobe, timeoutSeconds, sceneThreshold, minFrameInterval, maxFrames,
                branches, 120, Math.min(12, maxFrames));
    }

    @Autowired
    public VideoParser(MinioClient storage, @Value("${videotrace.bucket}") String bucket, ObjectMapper json,
                       @Value("${VT_FFMPEG:ffmpeg}") String ffmpeg, @Value("${VT_FFPROBE:ffprobe}") String ffprobe,
                       @Value("${VT_PARSE_TOOL_TIMEOUT_SECONDS:900}") int timeoutSeconds,
                       @Value("${VT_PARSE_SCENE_THRESHOLD:0.4}") double sceneThreshold,
                       @Value("${VT_PARSE_FRAME_INTERVAL_SECONDS:2}") double minFrameInterval,
                       @Value("${VT_PARSE_MAX_FRAMES:120}") int maxFrames, ParseBranches branches,
                       @Value("${VT_PARSE_WINDOW_SECONDS:120}") double windowSeconds,
                       @Value("${VT_PARSE_FRAMES_PER_WINDOW:${VT_PARSE_MAX_FRAMES:12}}") int framesPerWindow) {
        if (!Double.isFinite(windowSeconds) || windowSeconds <= 0 || framesPerWindow < 1 || framesPerWindow > 120)
            throw new IllegalArgumentException("窗口长度必须为正数，每个窗口的抽帧名额须在 1 到 120 之间");
        this.framesPerWindow = framesPerWindow;
        this.windowSeconds = windowSeconds;
        this.branches = branches;
        this.storage = storage;
        this.bucket = bucket;
        this.extractor = new MediaExtractor(json, ffmpeg, ffprobe, Duration.ofSeconds(timeoutSeconds),
                ffmpegStarts::incrementAndGet, sceneThreshold, minFrameInterval, maxFrames);
    }

    public long ffmpegStarts() { return ffmpegStarts.get(); }

    /** Probe the staged "input" file with the same restrictions as a parse task. */
    public void validateInput(Path directory) throws IOException, InterruptedException {
        extractor.probe(directory);
    }

    List<VideoWindow> windows(double duration) { return VideoWindow.plan(duration, windowSeconds); }

    public Timeline parse(long taskId, long generation, String objectKey, Transcriber transcriber) throws Exception {
        return parse(taskId, generation, objectKey, (wav, duration, index) -> transcriber.transcribe(wav, duration),
                stills -> List.of(), false);
    }

    Timeline parse(long taskId, long generation, String objectKey, Transcriber transcriber, Ocr ocr) throws Exception {
        return parse(taskId, generation, objectKey, (wav, duration, index) -> transcriber.transcribe(wav, duration), ocr);
    }

    Timeline parse(long taskId, long generation, String objectKey, WindowTranscriber transcriber, Ocr ocr) throws Exception {
        return parse(taskId, generation, objectKey, transcriber, ocr, true);
    }

    private Timeline parse(long taskId, long generation, String objectKey, WindowTranscriber transcriber,
                           Ocr ocr, boolean useWindows) throws Exception {
        Path directory = Files.createTempDirectory("videotrace-parse-");
        List<Frame> frames = new ArrayList<>();
        try {
            try (InputStream input = storage.getObject(GetObjectArgs.builder().bucket(bucket).object(objectKey).build())) {
                Files.copy(input, directory.resolve("input"));
            } catch (ErrorResponseException error) {
                if ("NoSuchKey".equals(error.errorResponse().code()))
                    throw new InvalidMediaException("存储中缺少已上传的源视频，请先恢复视频对象", error);
                throw error;
            }
            var tracks = extractor.probe(directory);
            var plan = useWindows ? windows(tracks.durationSeconds()) : List.of(new VideoWindow(0, 0, tracks.durationSeconds()));
            String transcriptSource = useWindows ? "DeepSeek ASR" : "模拟";
            return branches.combine(
                    () -> recognizeAudio(directory, tracks, plan, transcriber),
                    () -> {
                        List<MediaExtractor.Still> stills;
                        if (useWindows) {
                            stills = new ArrayList<>();
                            for (var window : plan) stills.addAll(extractor.extractFrames(directory, tracks, window, framesPerWindow));
                        } else {
                            stills = extractor.extractFrames(directory, tracks);
                        }
                        if (stills.isEmpty()) throw new InvalidMediaException("没有可解码的视频画面");
                        var screenText = ocr.recognize(stills);
                        uploadFrames(taskId, generation, stills, frames);
                        return screenText;
                    },
                    (segments, screenText) -> new Timeline(tracks.durationSeconds(), tracks.hasAudio(), frames, segments,
                            tracks.hasAudio() ? transcriptSource : "无音轨", null,
                            VideoContext.from(frames, segments, screenText)));
        } catch (Exception e) {
            removeFrames(frames);
            throw e;
        } finally {
            try (var paths = Files.newDirectoryStream(directory)) {
                for (Path path : paths) Files.deleteIfExists(path);
            } catch (IOException cleanup) {
                log.warn("Failed to clean parser scratch files for task {}", taskId, cleanup);
            }
            try {
                Files.deleteIfExists(directory);
            } catch (IOException cleanup) {
                log.warn("Failed to clean parser scratch directory for task {}", taskId, cleanup);
            }
        }
    }

    private List<Segment> recognizeAudio(Path directory, MediaExtractor.Tracks tracks, List<VideoWindow> plan,
                                         WindowTranscriber transcriber) throws Exception {
        if (!tracks.hasAudio()) return List.of();
        List<Segment> segments = new ArrayList<>();
        for (var window : plan) {
            Path wav = extractor.extractAudio(directory, tracks, window);
            if (wav == null) continue;
            double start = Math.max(window.startSeconds(), tracks.audioStart());
            for (var segment : transcriber.transcribe(wav, window.endSeconds() - start, window.index())) {
                double from = segment.startSeconds();
                double to = segment.endSeconds();
                if (!Double.isFinite(from) || !Double.isFinite(to) || from < 0 || to < from ||
                        segment.text() == null || segment.text().isBlank()) {
                    throw new IOException("转写服务返回无效时间轴");
                }
                from = Math.min(window.endSeconds(), from + start);
                to = Math.min(window.endSeconds(), to + start);
                segments.add(new Segment(from, to, segment.text()));
            }
            Files.delete(wav);
        }
        return segments;
    }

    private void uploadFrames(long taskId, long generation, List<MediaExtractor.Still> stills, List<Frame> frames)
            throws Exception {
        for (var still : stills) {
            String key = "parse-frames/" + taskId + "/" + generation + "/" + frames.size() + ".jpg";
            frames.add(new Frame(still.timeSeconds(), key));
            storage.uploadObject(UploadObjectArgs.builder().bucket(bucket).object(key)
                    .filename(still.path().toString()).contentType("image/jpeg").build());
        }
    }

    public InputStream openFrame(String objectKey) throws Exception {
        return storage.getObject(GetObjectArgs.builder().bucket(bucket).object(objectKey).build());
    }

    public void discard(Timeline unpublished) {
        removeFrames(unpublished.frames());
    }

    private void removeFrames(List<Frame> frames) {
        for (Frame frame : frames) {
            try {
                storage.removeObject(RemoveObjectArgs.builder().bucket(bucket).object(frame.objectKey()).build());
            } catch (Exception cleanup) {
                log.warn("Failed to clean unpublished frame {}", frame.objectKey(), cleanup);
            }
        }
    }
}
