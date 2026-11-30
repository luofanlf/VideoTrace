package com.videotrace.parse;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

final class MediaExtractor {
    record Still(double timeSeconds, Path path) {}
    record Tracks(double durationSeconds, int videoIndex, double videoStart, int audioIndex, double audioStart) {
        boolean hasAudio() { return audioIndex >= 0; }
    }
    private static final Pattern FRAME_MICROS = Pattern.compile("\\bpts:(-?\\d+)");
    // Only container demuxers that read a single local file are needed here.
    private static final List<String> INPUT_OPTIONS = List.of("-protocol_whitelist", "file",
            "-format_whitelist", "mov,matroska,webm,avi,mpegts,mpeg,flv,ogg,asf");
    private final ObjectMapper json;
    private final String ffmpeg;
    private final String ffprobe;
    private final Duration timeout;
    private final Runnable onFfmpegStart;
    private final double sceneThreshold;
    private final double minFrameInterval;
    private final int maxFrames;

    MediaExtractor(ObjectMapper json, String ffmpeg, String ffprobe, Duration timeout, Runnable onFfmpegStart,
                   double sceneThreshold, double minFrameInterval, int maxFrames) {
        this.json = json;
        this.ffmpeg = ffmpeg;
        this.ffprobe = ffprobe;
        this.timeout = timeout;
        this.onFfmpegStart = onFfmpegStart;
        if (!(sceneThreshold >= 0 && sceneThreshold <= 1) || !Double.isFinite(minFrameInterval)
                || minFrameInterval < 0 || maxFrames < 1 || maxFrames > 120 || !timeout.isPositive()) {
            throw new IllegalArgumentException("Invalid scene threshold, frame interval, frame limit or tool timeout");
        }
        this.sceneThreshold = sceneThreshold;
        this.minFrameInterval = minFrameInterval;
        this.maxFrames = maxFrames;
    }

    Tracks probe(Path directory) throws IOException, InterruptedException {
        Path probeOutput = directory.resolve("probe.json");
        List<String> probe = new ArrayList<>(List.of(ffprobe, "-v", "error"));
        probe.addAll(INPUT_OPTIONS);
        probe.addAll(List.of("-show_entries",
                "format=duration,start_time:stream=index,codec_type,start_time,duration:stream_disposition=attached_pic",
                "-of", "json", "input"));
        run(directory, probe, probeOutput, false, "无法读取视频容器，请确认文件格式受支持且内容完整");
        if (Files.size(probeOutput) > 1_048_576) throw invalid("媒体轨道信息过大");
        JsonNode info = json.readTree(probeOutput.toFile());
        JsonNode video = null;
        JsonNode audio = null;
        for (JsonNode stream : info.path("streams")) {
            String type = stream.path("codec_type").asText();
            if (type.equals("video") && video == null && stream.path("disposition").path("attached_pic").asInt() == 0)
                video = stream;
            if (type.equals("audio") && audio == null) audio = stream;
        }
        if (video == null) throw invalid("文件中没有可解析的视频轨道");
        double duration = info.path("format").path("duration").asDouble(video.path("duration").asDouble());
        if (!Double.isFinite(duration) || duration <= 0) throw invalid("无法确定视频时长");
        double start = info.path("format").path("start_time").asDouble();
        double videoStart = Math.max(0, video.path("start_time").asDouble(start) - start);

        int audioIndex = audio == null ? -1 : audio.path("index").asInt();
        double audioStart = audio == null ? 0 : Math.max(0, audio.path("start_time").asDouble(start) - start);
        return new Tracks(duration, video.path("index").asInt(), videoStart, audioIndex, audioStart);
    }

    List<Still> extractFrames(Path directory, Tracks tracks) throws IOException, InterruptedException {
        return extractFrames(directory, tracks, new VideoWindow(0, 0, tracks.durationSeconds()), maxFrames);
    }

    List<Still> extractFrames(Path directory, Tracks tracks, VideoWindow window, int quota) throws IOException, InterruptedException {
        if (window.endSeconds() <= tracks.videoStart()) return List.of();
        String prefix = window.index() == 0 ? "" : "w" + window.index() + "-";
        List<String> frames = inputCommand(window.startSeconds(), window.endSeconds());
        // Preserve the original PTS: the first frame after a seek may occur after the window boundary.
        String trim = "settb=AVTB,trim=start=" + seconds(window.startSeconds()) + ":end=" + seconds(window.endSeconds());
        frames.addAll(List.of("-map", "0:" + tracks.videoIndex(), "-an", "-filter_threads", "1",
                "-vf", trim + ",select='eq(n,0)+gt(scene," + sceneThreshold
                        + ")*gte(t-prev_selected_t," + minFrameInterval + ")',"
                        + "metadata=mode=print:key=lavfi.scene_score:file=" + prefix + "frames.meta,"
                        + "scale=640:360:force_original_aspect_ratio=decrease:force_divisible_by=2",
                "-fps_mode", "vfr", "-frames:v", Integer.toString(quota), "-threads", "1", prefix + "frame-%03d.jpg"));
        run(directory, frames, null, true, "视频画面解码失败");
        List<Still> stills = new ArrayList<>();
        Path metadata = directory.resolve(prefix + "frames.meta");
        if (Files.exists(metadata)) {
            for (String line : Files.readAllLines(metadata)) {
                var matcher = FRAME_MICROS.matcher(line);
                if (!matcher.find() || stills.size() == quota) continue;
                Path image = directory.resolve(prefix + "frame-%03d.jpg".formatted(stills.size() + 1));
                if (!Files.isRegularFile(image)) throw invalid("抽帧时间戳与图片数量不符");
                stills.add(new Still(Long.parseLong(matcher.group(1)) / 1_000_000d, image));
            }
        }
        return stills;
    }

    Path extractAudio(Path directory, Tracks tracks) throws IOException, InterruptedException {
        return extractAudio(directory, tracks, new VideoWindow(0, 0, tracks.durationSeconds()));
    }

    Path extractAudio(Path directory, Tracks tracks, VideoWindow window) throws IOException, InterruptedException {
        double start = Math.max(window.startSeconds(), tracks.audioStart());
        if (!tracks.hasAudio() || window.endSeconds() <= start) return null;
        Path wav = directory.resolve("audio-" + window.index() + ".wav");
        List<String> extractAudio = inputCommand(start, window.endSeconds());
        String trim = "atrim=start=" + seconds(start) + ":end=" + seconds(window.endSeconds())
                + ",asetpts=PTS-" + seconds(start) + "/TB,aresample=16000:async=1:first_pts=0";
        extractAudio.addAll(List.of("-map", "0:" + tracks.audioIndex(), "-vn", "-c:a", "pcm_s16le",
                "-af", trim, "-ac", "1", "-ar", "16000", "-fs", "2147483648", wav.getFileName().toString()));
        run(directory, extractAudio, null, true, "音轨解码失败");
        if (Files.size(wav) >= 2_147_483_648L) throw invalid("提取音轨超过 2 GiB 上限");
        return wav;
    }

    private List<String> inputCommand(double start, double end) {
        List<String> command = new ArrayList<>(List.of(ffmpeg, "-nostdin", "-hide_banner", "-loglevel", "error", "-xerror",
                "-copyts", "-start_at_zero"));
        command.addAll(INPUT_OPTIONS);
        if (start > 0) command.addAll(List.of("-ss", seconds(start)));
        command.addAll(List.of("-t", seconds(end - start), "-threads", "2", "-i", "input"));
        return command;
    }

    // FFmpeg duration options accept decimal seconds but reject Java's scientific notation.
    private static String seconds(double time) { return BigDecimal.valueOf(time).toPlainString(); }

    private void run(Path directory, List<String> command, Path output, boolean countsAsFfmpeg,
                     String failure) throws IOException, InterruptedException {
        var builder = new ProcessBuilder(command).directory(directory.toFile())
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .redirectOutput(output == null ? ProcessBuilder.Redirect.DISCARD : ProcessBuilder.Redirect.to(output.toFile()));
        Process process;
        try {
            process = builder.start();
        } catch (IOException unavailable) {
            String tool = countsAsFfmpeg ? "FFmpeg（VT_FFMPEG）" : "ffprobe（VT_FFPROBE）";
            throw new VideoParser.InvalidMediaException("无法启动 " + tool + "，请检查可执行文件路径和权限", unavailable);
        }
        try {
            process.getOutputStream().close();
            if (countsAsFfmpeg) onFfmpegStart.run();
            if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) throw invalid("媒体处理超时");
            if (process.exitValue() != 0) throw invalid(failure);
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                process.waitFor();
            }
        }
    }

    private static VideoParser.InvalidMediaException invalid(String message) {
        return new VideoParser.InvalidMediaException(message);
    }
}
