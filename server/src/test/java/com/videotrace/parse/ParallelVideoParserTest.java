package com.videotrace.parse;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.minio.GetObjectArgs;
import io.minio.GetObjectResponse;
import io.minio.MinioClient;
import io.minio.RemoveObjectArgs;
import io.minio.UploadObjectArgs;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.ArrayList;
import javax.sound.sampled.AudioSystem;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named = "VT_PARSE_FIXTURES", matches = ".+")
class ParallelVideoParserTest {
    final ParseBranches branches = new ParseBranches(1);
    final MinioClient storage = mock(MinioClient.class);

    private VideoParser parser(String sample) throws Exception {
        return parser(sample, System.getenv().getOrDefault("VT_FFMPEG", "ffmpeg"));
    }

    private VideoParser parser(String sample, String ffmpeg) throws Exception {
        var file = Path.of(System.getenv("VT_PARSE_FIXTURES"), sample);
        when(storage.getObject(any(GetObjectArgs.class))).thenAnswer(ignored ->
                new GetObjectResponse(null, "test-bucket", "", "source", Files.newInputStream(file)));
        return new VideoParser(storage, "test-bucket", new ObjectMapper(), ffmpeg,
                System.getenv().getOrDefault("VT_FFPROBE", "ffprobe"), 30, .4, 2, 120, branches);
    }

    @AfterEach void shutdown() { branches.shutdown(); }

    @Test void startsAsrEvenWhenFfmpegHasNotProducedAnyFrame(@TempDir Path tools) throws Exception {
        // Gate the real video FFmpeg command on the ASR callback. A shared extraction barrier would time out.
        var wrapper = tools.resolve("gated-ffmpeg");
        Files.writeString(wrapper, """
                #!/bin/sh
                for output do :; done
                if [ "$output" = "frame-%03d.jpg" ]; then
                  i=0
                  while [ ! -f asr-started ] && [ "$i" -lt 100 ]; do
                    sleep 0.05
                    i=$((i + 1))
                  done
                  [ -f asr-started ] || exit 1
                fi
                exec "${VT_FFMPEG:-ffmpeg}" "$@"
                """);
        assertTrue(wrapper.toFile().setExecutable(true));
        var parser = parser("cuts-audio.mp4", wrapper.toAbsolutePath().toString());
        var result = parser.parse(7, 1, "source", (wav, duration) -> {
            assertFalse(Files.exists(wav.resolveSibling("frame-001.jpg")));
            Files.createFile(wav.resolveSibling("asr-started"));
            return List.of();
        }, frames -> List.of());
        assertEquals(3, result.frames().size());
    }

    @Test void audioAndOcrOverlapOnTheSameVideo() throws Exception {
        var bothRecognizers = new CyclicBarrier(2);
        var parser = parser("cuts-audio.mp4");
        var result = parser.parse(7, 1, "source", (wav, duration) -> {
            assertTrue(Files.size(wav) > 100);
            bothRecognizers.await(5, TimeUnit.SECONDS);
            return List.of(new VideoParser.Segment(1, 2, "语音"));
        }, stills -> {
            assertEquals(List.of(0.0, 3.0, 6.0), stills.stream().map(MediaExtractor.Still::timeSeconds).toList());
            bothRecognizers.await(5, TimeUnit.SECONDS);
            return List.of(new VideoContext.ScreenText(3, "标题"));
        });
        assertTrue(result.hasAudio());
        assertEquals("DeepSeek ASR", result.transcriptSource());
        assertEquals(1, result.segments().size());
        assertEquals(3, result.frames().size());
        assertEquals(List.of(VideoContext.Source.FRAME, VideoContext.Source.ASR, VideoContext.Source.FRAME,
                        VideoContext.Source.OCR, VideoContext.Source.FRAME),
                result.context().evidence().stream().map(VideoContext.Evidence::source).toList());
        assertEquals(2, parser.ffmpegStarts());
    }

    @Test void apportionsFramesAcrossWindowsAndRestoresAbsoluteAudioTimes() throws Exception {
        // Reuse the 9-second fixture. The non-frame-aligned boundaries exercise real PTS after an accurate seek.
        var file = Path.of(System.getenv("VT_PARSE_FIXTURES"), "cuts-audio.mp4");
        when(storage.getObject(any(GetObjectArgs.class))).thenAnswer(ignored ->
                new GetObjectResponse(null, "test-bucket", "", "source", Files.newInputStream(file)));
        var parser = new VideoParser(storage, "test-bucket", new ObjectMapper(),
                System.getenv().getOrDefault("VT_FFMPEG", "ffmpeg"), System.getenv().getOrDefault("VT_FFPROBE", "ffprobe"),
                30, .4, 2, 120, branches, 3.013, 1);
        var indices = new ArrayList<Integer>();
        var result = parser.parse(7, 1, "source", (wav, seconds, window) -> {
            indices.add(window);
            try (var audio = AudioSystem.getAudioInputStream(wav.toFile())) {
                assertEquals(seconds, audio.getFrameLength() / 16000d, .001);
            }
            return List.of(new VideoParser.Segment(0, seconds, "语音" + window));
        }, frames -> frames.stream().map(frame -> new VideoContext.ScreenText(frame.timeSeconds(), "读图")).toList());
        assertEquals(List.of(0, 1, 2), indices);
        assertEquals(List.of(0d, 3.1, 6.1), result.frames().stream().map(VideoParser.Frame::timeSeconds).toList());
        var plan = parser.windows(result.durationSeconds());
        assertEquals(3, plan.size());
        for (var window : plan) {
            var speech = result.segments().get(window.index());
            assertEquals(window.startSeconds(), speech.startSeconds(), .000001);
            assertEquals(window.endSeconds(), speech.endSeconds(), .000001);
        }
        assertEquals(result.durationSeconds(), result.segments().getLast().endSeconds());
        assertTrue(result.context().evidence().stream().anyMatch(e -> e.id().equals("O2") && e.startSeconds() == 6.1));
        assertEquals(6, parser.ffmpegStarts());
    }

    @Test void silentVideoStillRunsOcr() throws Exception {
        var parser = parser("still-silent.mp4");
        var result = parser.parse(7, 1, "source", (wav, duration) -> fail("静音视频不应请求 ASR"),
                frames -> List.of(new VideoContext.ScreenText(frames.getFirst().timeSeconds(), "片头")));
        assertFalse(result.hasAudio());
        assertEquals("无音轨", result.transcriptSource());
        assertTrue(result.segments().isEmpty());
        assertEquals(1, result.frames().size());
        assertEquals("片头", result.context().evidence().getLast().text());
        assertEquals(1, parser.ffmpegStarts());
    }

    @Test void failureWaitsForSiblingBeforeCleaningScratchAndUnpublishedObjects() throws Exception {
        var start = new CountDownLatch(2);
        var releaseOcr = new CountDownLatch(1);
        var failedAsr = new IOException("transient request failure");
        var firstImage = new AtomicReference<Path>();
        var parser = parser("cuts-audio.mp4");
        try (var caller = Executors.newSingleThreadExecutor()) {
            var task = caller.submit(() -> parser.parse(7, 2, "source", (wav, duration) -> {
                start.countDown();
                throw failedAsr;
            }, stills -> {
                firstImage.set(stills.getFirst().path());
                start.countDown();
                assertTrue(releaseOcr.await(5, TimeUnit.SECONDS));
                assertTrue(Files.isRegularFile(firstImage.get()));
                return List.of();
            }));
            try {
                assertTrue(start.await(5, TimeUnit.SECONDS));
                assertThrows(TimeoutException.class, () -> task.get(100, TimeUnit.MILLISECONDS));
                assertTrue(Files.isRegularFile(firstImage.get()));
            } finally {
                releaseOcr.countDown();
            }
            assertSame(failedAsr, assertThrows(ExecutionException.class, () -> task.get(5, TimeUnit.SECONDS)).getCause());
            assertFalse(Files.exists(firstImage.get().getParent()));
            verify(storage, times(3)).uploadObject(any(UploadObjectArgs.class));
            verify(storage, times(3)).removeObject(any(RemoveObjectArgs.class));
        }
    }
}
