package com.videotrace.parse;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import javax.sound.sampled.AudioFileFormat;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.UnsupportedAudioFileException;
import org.springframework.stereotype.Component;

@Component
class DeepSeekAsr {
    private static final int SAMPLE_RATE = 16_000;
    private static final int BYTES_PER_SAMPLE = 2;
    private static final int CHUNK_BYTES = 30 * SAMPLE_RATE * BYTES_PER_SAMPLE;
    private final DeepSeekCalls calls;
    private final DeepSeekSettings settings;

    DeepSeekAsr(DeepSeekCalls calls, DeepSeekSettings settings) {
        this.calls = calls;
        this.settings = settings;
    }

    public List<VideoParser.Segment> transcribe(long taskId, long generation, Path wav) throws Exception {
        return transcribe(taskId, generation, "asr-", wav);
    }

    List<VideoParser.Segment> transcribe(long taskId, long generation, int window, Path wav) throws Exception {
        return transcribe(taskId, generation, "asr-w" + window + "-", wav);
    }

    private List<VideoParser.Segment> transcribe(long taskId, long generation, String stepPrefix, Path wav) throws Exception {
        List<VideoParser.Segment> segments = new ArrayList<>();
        try (AudioInputStream audio = AudioSystem.getAudioInputStream(wav.toFile())) {
            AudioFormat format = audio.getFormat();
            if (!format.matches(new AudioFormat(SAMPLE_RATE, 16, 1, true, false))) {
                throw new VideoParser.InvalidMediaException("转写需要 16 kHz、16 位单声道 PCM 音轨");
            }
            long offset = 0;
            for (int index = 0; ; index++) {
                byte[] pcm = audio.readNBytes(CHUNK_BYTES);
                if (pcm.length == 0) break;
                int samples = pcm.length / BYTES_PER_SAMPLE;
                byte[] payload = encodeWav(format, pcm, samples);
                JsonNode reply = calls.request(taskId, generation, stepPrefix + index, () -> multipart(payload));
                if (reply == null || !reply.path("text").isTextual()) {
                    throw new TranscriptionClient.Rejected("DeepSeek 语音识别响应缺少 text 字段");
                }
                String text = reply.get("text").textValue().strip();
                // ASR returns one text per request. These times identify the source chunk.
                if (!text.isEmpty()) {
                    segments.add(new VideoParser.Segment((double) offset / SAMPLE_RATE,
                            (double) (offset + samples) / SAMPLE_RATE, text));
                }
                offset += samples;
            }
            if (audio.getFrameLength() != AudioSystem.NOT_SPECIFIED && offset != audio.getFrameLength()) {
                throw new VideoParser.InvalidMediaException("提取的 WAV 音轨不完整");
            }
        } catch (UnsupportedAudioFileException unsupported) {
            throw new VideoParser.InvalidMediaException("无法读取用于转写的 WAV 音轨", unsupported);
        }
        return List.copyOf(segments);
    }

    private static byte[] encodeWav(AudioFormat format, byte[] pcm, int samples) throws IOException {
        var output = new ByteArrayOutputStream(pcm.length + 44);
        try (var chunk = new AudioInputStream(new ByteArrayInputStream(pcm), format, samples)) {
            AudioSystem.write(chunk, AudioFileFormat.Type.WAVE, output);
        }
        return output.toByteArray();
    }

    private HttpRequest multipart(byte[] wav) {
        String boundary = "videotrace-" + UUID.randomUUID();
        String header = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"audio.wav\""
                + "\r\nContent-Type: audio/wav\r\n\r\n";
        var body = HttpRequest.BodyPublishers.concat(
                HttpRequest.BodyPublishers.ofString(header, StandardCharsets.US_ASCII),
                HttpRequest.BodyPublishers.ofByteArray(wav),
                HttpRequest.BodyPublishers.ofString("\r\n--" + boundary + "--\r\n", StandardCharsets.US_ASCII));
        return HttpRequest.newBuilder(settings.endpoint("/v1/tools/asr")).timeout(Duration.ofSeconds(90))
                .header("Authorization", "Bearer " + settings.apiKey())
                .header("Content-Type", "multipart/form-data; boundary=" + boundary).POST(body).build();
    }
}
