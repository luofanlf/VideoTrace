package com.videotrace.parse;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.Flow;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DeepSeekOcrTest {
    private final ObjectMapper json = new ObjectMapper();
    private final DeepSeekCalls calls = mock(DeepSeekCalls.class);
    private final DeepSeekSettings settings = mock(DeepSeekSettings.class);
    private final DeepSeekOcr ocr = new DeepSeekOcr(calls, settings, json);
    private final ArrayDeque<JsonNode> replies = new ArrayDeque<>();
    private final List<String> steps = new ArrayList<>();
    private final List<JsonNode> requests = new ArrayList<>();
    @TempDir Path directory;

    @BeforeEach void setProvider() throws Exception {
        when(settings.apiKey()).thenReturn("test-only");
        when(settings.endpoint("/chat/completions")).thenReturn(URI.create("http://127.0.0.1/chat/completions"));
        when(calls.request(eq(3L), eq(7L), anyString(), any())).thenAnswer(invocation -> {
            steps.add(invocation.getArgument(2));
            Supplier<HttpRequest> supplier = invocation.getArgument(3);
            var request = supplier.get();
            assertEquals("Bearer test-only", request.headers().firstValue("Authorization").orElseThrow());
            var bytes = HttpResponse.BodySubscribers.ofByteArray();
            request.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<>() {
                public void onSubscribe(Flow.Subscription subscription) { bytes.onSubscribe(subscription); }
                public void onNext(ByteBuffer next) { bytes.onNext(List.of(next)); }
                public void onError(Throwable error) { bytes.onError(error); }
                public void onComplete() { bytes.onComplete(); }
            });
            requests.add(json.readTree(bytes.getBody().toCompletableFuture().get()));
            return replies.remove();
        });
    }

    @Test void sendsEachKeyframeInBoundedBatchesAndAnchorsRecognizedTextToItsActualTime() throws Exception {
        var frames = frames(5);
        replies.add(response("stop", """
                {"frames":[{"frameId":"F3","text":" "},{"frameId":"F1","text":"+56K","timeSeconds":9999},
                           {"frameId":"F2","text":""},{"frameId":"F0","text":"发布日"}]}
                """));
        replies.add(response("stop", """
                {"frameId":"F4","text":"  Done  "}
                """));
        var evidence = ocr.recognize(3, 7, frames);
        assertEquals(List.of("ocr-0", "ocr-4"), steps);
        assertEquals(List.of(new VideoContext.ScreenText(0, "发布日"), new VideoContext.ScreenText(11.85, "+56K"),
                new VideoContext.ScreenText(47.4, "Done")), evidence);
        for (int i = 0; i < frames.size(); i++) {
            var payload = requests.get(i / 4);
            assertEquals("deepseek-flash", payload.path("model").asText());
            assertEquals("json_object", payload.path("response_format").path("type").asText());
            var parts = payload.path("messages").get(1).path("content");
            assertEquals(i < 4 ? 8 : 2, parts.size());
            assertEquals("frameId: F" + i, parts.get((i % 4) * 2).path("text").asText());
            String encoded = Base64.getEncoder().encodeToString(Files.readAllBytes(frames.get(i).path()));
            assertEquals("data:image/jpeg;base64," + encoded, parts.get((i % 4) * 2 + 1).path("image_url").path("url").asText());
        }
    }

    @Test void acceptsBlankSingleFrameWithoutInventingText() throws Exception {
        var frame = frames(1);
        var blank = "{\"frameId\":\"F0\",\"text\":\"   \"}";
        for (String content : List.of(blank, "{\"frames\":[" + blank + "]}")) {
            replies.add(response("stop", content));
            assertTrue(ocr.recognize(3, 7, frame).isEmpty());
        }
    }

    @Test void bareFrameRequiresOneInputItsExactIdAndACompleteReply() throws Exception {
        var two = frames(2);
        var one = two.subList(0, 1);
        String good = "{\"frameId\":\"F0\",\"text\":\"private content\"}";
        replies.add(response("stop", good));
        assertTrue(assertThrows(TranscriptionClient.Rejected.class, () -> ocr.recognize(3, 7, two))
                .getMessage().contains("frames 数组"));
        replies.add(response("stop", "{\"frameId\":\"F9\",\"text\":\"private content\"}"));
        String reason = assertThrows(TranscriptionClient.Rejected.class, () -> ocr.recognize(3, 7, one)).getMessage();
        assertTrue(reason.contains("F0"));
        assertFalse(reason.contains("private content"));
        replies.add(response("length", good));
        assertTrue(assertThrows(TranscriptionClient.Rejected.class, () -> ocr.recognize(3, 7, one))
                .getMessage().contains("未完整输出"));
    }

    @Test void legacyRecoveryOnlyAcceptsPreviouslyRejectedValidSingleFrameShape() {
        String item = "{\"frameId\":\"F4\",\"text\":\"发布日\"}";
        String valid = response("stop", item).toString();
        assertTrue(DeepSeekOcr.isLegacySingleFrameCheckpoint(json, valid, 4));
        assertFalse(DeepSeekOcr.isLegacySingleFrameCheckpoint(json, valid, 0));
        for (String invalid : List.of("", "nonsense", "{}", response("length", item).toString(),
                response("stop", "{\"frames\":[" + item + "]}").toString(),
                response("stop", item.replace("发布日", "字".repeat(1001))).toString(),
                response("stop", item.replace("\"发布日\"", "null")).toString())) {
            assertFalse(DeepSeekOcr.isLegacySingleFrameCheckpoint(json, invalid, 4));
        }
    }

    @Test void rejectsMissingDuplicateUnknownAndIncompleteFrameOutput() throws Exception {
        var frames = frames(2);
        var good = "{\"frameId\":\"F0\",\"text\":\"\"}";
        for (String malformed : List.of("nonsense", "[]", "{\"frames\":[" + good + "]}",
                "{\"frames\":[" + good + "," + good + "]}",
                "{\"frames\":[" + good + ",{\"frameId\":\"F3\",\"text\":\"foo\"}]}",
                "{\"frames\":[" + good + ",{\"frameId\":\"F1\"}]}")) {
            replies.add(response("stop", malformed));
            assertThrows(TranscriptionClient.Rejected.class, () -> ocr.recognize(3, 7, frames));
        }
        replies.add(response("length", "{\"frames\":[{\"frameId\":\"F0\",\"text\":\"abc\"}]}"));
        assertThrows(TranscriptionClient.Rejected.class, () -> ocr.recognize(3, 7, frames.subList(0, 1)));
    }

    @Test void skipsEmptyFramesListAndRejectsOversizedImagesBeforeSending() throws Exception {
        assertTrue(ocr.recognize(3, 7, List.of()).isEmpty());
        var frames = frames(1);
        Files.write(frames.getFirst().path(), new byte[512 * 1024 + 1]);
        assertThrows(TranscriptionClient.Rejected.class, () -> ocr.recognize(3, 7, frames));
        verifyNoInteractions(calls);
    }

    private List<MediaExtractor.Still> frames(int count) throws Exception {
        List<MediaExtractor.Still> result = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            Path image = Files.write(directory.resolve(i + ".jpg"), new byte[]{(byte) 0xff, (byte) 0xd8, (byte) i});
            result.add(new MediaExtractor.Still(i * 11.85, image));
        }
        return result;
    }

    private JsonNode response(String reason, String content) {
        var envelope = json.createObjectNode();
        envelope.putArray("choices").addObject().put("finish_reason", reason).putObject("message").put("content", content);
        return envelope;
    }
}
