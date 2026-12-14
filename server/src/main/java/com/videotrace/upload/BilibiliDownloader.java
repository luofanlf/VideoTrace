package com.videotrace.upload;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import okhttp3.HttpUrl;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
class BilibiliDownloader {
    private static final Set<String> HOSTS = Set.of("www.bilibili.com", "bilibili.com", "m.bilibili.com");
    private static final Pattern VIDEO = Pattern.compile("/video/(BV[0-9A-Za-z]{10}|av[0-9]{1,19})/?");
    private static final Duration TIMEOUT = Duration.ofMinutes(15);
    private final String executable;
    private final String ffmpeg;

    BilibiliDownloader(@Value("${VT_YT_DLP:}") String executable, @Value("${VT_FFMPEG:ffmpeg}") String ffmpeg) {
        Path local = Path.of(".local/bili-env/bin/yt-dlp");
        if (executable.isBlank()) executable = Files.isExecutable(local) ? local.toString() : "yt-dlp";
        this.executable = resolveCommand(executable);
        this.ffmpeg = resolveCommand(ffmpeg);
    }

    private static String resolveCommand(String command) {
        Path path = Path.of(command);
        return path.getParent() == null ? command : path.toAbsolutePath().toString();
    }

    // Only a canonical single-video URL reaches the extractor. Strip tracking and playlist parameters.
    static String videoPage(HttpUrl url) {
        if (!HOSTS.contains(url.host())) return null;
        var match = VIDEO.matcher(url.encodedPath());
        if (!match.matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请粘贴 B 站普通视频的 BV 或 av 播放页链接");
        }
        String part = url.queryParameter("p");
        if (part != null && !part.matches("[1-9][0-9]{0,4}")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "B 站分 P 编号无效");
        }
        return "https://www.bilibili.com/video/" + match.group(1) + "/" + (part == null ? "" : "?p=" + part);
    }

    String download(String page, Path input) throws IOException, InterruptedException {
        Path directory = input.getParent();
        var builder = new ProcessBuilder(executable, "--ignore-config", "--no-plugin-dirs", "--no-cache-dir",
                "--use-extractors", "^BiliBili$", "--no-playlist", "--no-simulate", "--no-progress",
                "--socket-timeout", "20", "--retries", "2", "--extractor-retries", "1",
                "--max-filesize", Long.toString(UploadService.MAX_BYTES),
                "-S", "res:720,vcodec:h264", "-f", "bv[ext=mp4]+ba[ext=m4a]/b[ext=mp4]/bv[ext=mp4]",
                "--merge-output-format", "mp4", "--print-to-file", "after_move:%(title)s", "title.txt",
                "-o", "video.%(ext)s");
        if (!ffmpeg.equals("ffmpeg")) builder.command().addAll(List.of("--ffmpeg-location", ffmpeg));
        builder.command().addAll(List.of("--", page));
        builder.environment().keySet().retainAll(Set.of("PATH", "LANG", "LC_ALL", "HOME", "TMPDIR", "SystemRoot"));
        builder.directory(directory.toFile()).redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD);
        Process process;
        try {
            process = builder.start();
        } catch (IOException unavailable) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "请安装 yt-dlp 或设置 VT_YT_DLP 后重启服务");
        }
        try {
            process.getOutputStream().close();
            long start = System.nanoTime();
            while (!process.waitFor(500, TimeUnit.MILLISECONDS)) {
                if (System.nanoTime() - start > TIMEOUT.toNanos()) {
                    throw new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "B 站视频下载超时，请稍后重试");
                }
                checkTrackSizes(directory);
            }
            Path video = directory.resolve("video.mp4");
            if (process.exitValue() != 0 || !Files.isRegularFile(video) || Files.size(video) == 0) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                        "B 站下载失败，请确认分 P 存在、视频可免登录播放且大小符合限制，或稍后重试");
            }
            if (Files.size(video) > UploadService.MAX_BYTES) throw VideoLinkImporter.tooLarge();
            Files.move(video, input);
            String title = Files.readString(directory.resolve("title.txt")).strip()
                    .replace('/', '／').replace('\\', '＼').replaceAll("\\p{Cntrl}", " ");
            return title + ".mp4";
        } finally {
            if (process.isAlive()) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
                process.waitFor();
            }
        }
    }

    private static void checkTrackSizes(Path directory) throws IOException {
        // Count the source tracks together, excluding FFmpeg's second copy during muxing.
        long bytes = 0;
        try (var files = Files.newDirectoryStream(directory, "video.*")) {
            for (Path file : files) {
                String name = file.getFileName().toString();
                if (name.equals("video.temp.mp4") || name.equals("video.mp4")) continue;
                bytes += file.toFile().length();
                if (bytes > UploadService.MAX_BYTES) throw VideoLinkImporter.tooLarge();
            }
        }
    }
}
