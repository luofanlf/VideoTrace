package com.videotrace.parse;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "VT_PARSE_FIXTURES", matches = ".+")
class MediaExtractorTest {
    @TempDir Path scratch;

    private MediaExtractor extractor(AtomicInteger starts) {
        return new MediaExtractor(new ObjectMapper(), System.getenv().getOrDefault("VT_FFMPEG", "ffmpeg"),
                System.getenv().getOrDefault("VT_FFPROBE", "ffprobe"), Duration.ofSeconds(30),
                starts::incrementAndGet, 0.4, 2, 120);
    }

    private void input(String filename) throws Exception {
        Files.copy(Path.of(System.getenv("VT_PARSE_FIXTURES"), filename), scratch.resolve("input"));
    }

    @Test void resolvesSceneTimesAndExtractsRealAudio() throws Exception {
        input("cuts-audio.mp4");
        var starts = new AtomicInteger();
        var extractor = extractor(starts);
        var tracks = extractor.probe(scratch);
        var frames = extractor.extractFrames(scratch, tracks);
        var wav = extractor.extractAudio(scratch, tracks);
        assertEquals(9, tracks.durationSeconds(), 0.1);
        assertEquals(List.of(0.0, 3.0, 6.0), frames.stream().map(MediaExtractor.Still::timeSeconds).toList());
        for (var frame : frames) {
            var bytes = Files.readAllBytes(frame.path());
            assertTrue(bytes.length > 100);
            assertEquals((byte) 0xff, bytes[0]);
            assertEquals((byte) 0xd8, bytes[1]);
        }
        assertTrue(Files.size(wav) >= 9 * 16_000 * 2);
        assertEquals(2, starts.get());
    }

    @Test void keepsFirstFrameForStillAndSkipsAudioProcess() throws Exception {
        input("still-silent.mp4");
        var starts = new AtomicInteger();
        var extractor = extractor(starts);
        var tracks = extractor.probe(scratch);
        var frames = extractor.extractFrames(scratch, tracks);
        var wav = extractor.extractAudio(scratch, tracks);
        assertEquals(List.of(0.0), frames.stream().map(MediaExtractor.Still::timeSeconds).toList());
        assertNull(wav);
        assertEquals(1, starts.get());
    }

    @Test void invalidInputFailsWithReadableMessage() throws Exception {
        input("invalid.txt");
        var starts = new AtomicInteger();
        var error = assertThrows(VideoParser.InvalidMediaException.class, () -> extractor(starts).probe(scratch));
        assertTrue(error.getMessage().contains("视频"));
        assertEquals(0, starts.get());
    }
}
