package com.videotrace.parse;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import javax.sound.sampled.AudioFileFormat;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DeepSeekAsrTest {
    @TempDir Path dir;
    private final DeepSeekCalls calls = mock(DeepSeekCalls.class);
    private final DeepSeekSettings settings = mock(DeepSeekSettings.class);
    private final DeepSeekAsr client = new DeepSeekAsr(calls, settings);
    private final ObjectMapper json = new ObjectMapper();

    @Test void sendsLongWavAsIndependentChunksAndRetainsExactOffsetsAcrossSilence() throws Exception {
        int rate = 16_000;
        int totalSamples = rate * 124 + 1;
        byte[] source = new byte[totalSamples * 2];
        new Random(32).nextBytes(source);
        Path wav = writeWav(source, rate);
        URI endpoint = URI.create("https://api.deepseek.com/v1/tools/asr");
        when(settings.endpoint("/v1/tools/asr")).thenReturn(endpoint);
        when(settings.apiKey()).thenReturn("unit-test-token");
        List<Integer> lengths = new ArrayList<>();
        when(calls.request(eq(7L), eq(2L), anyString(), any())).thenAnswer(invocation -> {
            int index = lengths.size();
            assertEquals("asr-w0-" + index, invocation.getArgument(2));
            Supplier<HttpRequest> supplier = invocation.getArgument(3);
            HttpRequest req = supplier.get();
            assertEquals(endpoint, req.uri());
            assertEquals("POST", req.method());
            assertEquals("Bearer unit-test-token", req.headers().firstValue("Authorization").orElseThrow());
            byte[] bytes = readBody(req);
            assertEquals(bytes.length, req.bodyPublisher().orElseThrow().contentLength());
            String contentType = req.headers().firstValue("Content-Type").orElseThrow();
            String boundary = contentType.substring("multipart/form-data; boundary=".length());
            String header = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"audio.wav\""
                    + "\r\nContent-Type: audio/wav\r\n\r\n";
            String tail = "\r\n--" + boundary + "--\r\n";
            assertEquals(header, new String(bytes, 0, header.length(), StandardCharsets.US_ASCII));
            assertEquals(tail, new String(bytes, bytes.length - tail.length(), tail.length(), StandardCharsets.US_ASCII));
            var packet = new ByteArrayInputStream(bytes, header.length(), bytes.length - header.length() - tail.length());
            try (var audio = AudioSystem.getAudioInputStream(packet)) {
                int frames = Math.toIntExact(audio.getFrameLength());
                lengths.add(frames);
                int start = 2 * 30 * rate * index;
                assertArrayEquals(Arrays.copyOfRange(source, start, start + 2 * frames), audio.readAllBytes());
            }
            return json.createObjectNode().put("text", index == 1 ? " " : "片段" + index);
        });
        var segments = client.transcribe(7, 2, 0, wav);
        assertEquals(List.of(480000, 480000, 480000, 480000, 64001), lengths);
        assertEquals(List.of(new VideoParser.Segment(0, 30, "片段0"),
                new VideoParser.Segment(60, 90, "片段2"), new VideoParser.Segment(90, 120, "片段3"),
                new VideoParser.Segment(120, totalSamples / (double) rate, "片段4")), segments);
    }

    @Test void rejectsUnexpectedFormatBeforeSendingAudio() throws Exception {
        Path wav = writeWav(new byte[1600], 8000);
        assertThrows(VideoParser.InvalidMediaException.class, () -> client.transcribe(1, 1, 0, wav));
        verifyNoInteractions(calls);
    }

    @Test void scopesChunkCheckpointToWindowWhenProcessingLongVideos() throws Exception {
        Path wav = writeWav(new byte[1600], 16_000);
        when(calls.request(eq(1L), eq(1L), anyString(), any())).thenReturn(json.createObjectNode().put("text", "测试"));
        client.transcribe(1, 1, 0, wav);
        client.transcribe(1, 1, 1, wav);
        verify(calls).request(eq(1L), eq(1L), eq("asr-w0-0"), any());
        verify(calls).request(eq(1L), eq(1L), eq("asr-w1-0"), any());
    }

    @Test void rejectsMissingTranscriptField() throws Exception {
        when(calls.request(eq(1L), eq(1L), eq("asr-w0-0"), any())).thenReturn(json.createObjectNode());
        Path wav = writeWav(new byte[3200], 16000);
        assertThrows(DeepSeekCalls.Rejected.class, () -> client.transcribe(1, 1, 0, wav));
    }

    private Path writeWav(byte[] source, int rate) throws Exception {
        Path wav = dir.resolve("input.wav");
        var format = new AudioFormat(rate, 16, 1, true, false);
        try (var audio = new AudioInputStream(new ByteArrayInputStream(source), format, source.length / 2)) {
            AudioSystem.write(audio, AudioFileFormat.Type.WAVE, wav.toFile());
        }
        return wav;
    }

    private static byte[] readBody(HttpRequest request) throws Exception {
        var output = new ByteArrayOutputStream();
        var complete = new CompletableFuture<Void>();
        request.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<>() {
            public void onSubscribe(Flow.Subscription sub) { sub.request(Long.MAX_VALUE); }
            public void onNext(ByteBuffer data) {
                byte[] bytes = new byte[data.remaining()];
                data.get(bytes);
                output.writeBytes(bytes);
            }
            public void onError(Throwable error) { complete.completeExceptionally(error); }
            public void onComplete() { complete.complete(null); }
        });
        complete.get(5, TimeUnit.SECONDS);
        return output.toByteArray();
    }
}
