package com.videotrace.parse;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.minio.GetObjectArgs;
import io.minio.MinioClient;
import io.minio.errors.ErrorResponseException;
import io.minio.messages.ErrorResponse;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class ParserFailureTest {
    @TempDir Path scratch;

    @Test void cannotStartProbeIsTerminalAndNamesTheConfiguration() throws Exception {
        Files.writeString(scratch.resolve("input"), "irrelevant");
        var extractor = new MediaExtractor(new ObjectMapper(), "ffmpeg", scratch.resolve("missing-probe").toString(),
                Duration.ofSeconds(1), () -> {}, .4, 2, 120);
        var error = assertThrows(VideoParser.InvalidMediaException.class, () -> extractor.probe(scratch));
        assertTrue(error.getMessage().contains("VT_FFPROBE"));
    }

    private VideoParser parser(MinioClient storage) {
        return new VideoParser(storage, "test-bucket", new ObjectMapper(), "ffmpeg", "ffprobe", 60, .4, 2, 120, new ParseBranches(1));
    }

    @Test void absentSourceIsTerminal() throws Exception {
        var storage = mock(MinioClient.class);
        var missing = new ErrorResponse("NoSuchKey", "missing", "test-bucket", "videos/source", "", "", "");
        when(storage.getObject(any(GetObjectArgs.class))).thenThrow(new ErrorResponseException(missing, null, ""));
        var error = assertThrows(VideoParser.InvalidMediaException.class,
                () -> parser(storage).parse(1, 1, "videos/source", (wav, duration, window) -> fail()));
        assertTrue(error.getMessage().contains("源视频"));
    }

    @Test void transientStorageReadFailureCanBeRedelivered() throws Exception {
        var storage = mock(MinioClient.class);
        var temporary = new IOException("connection reset");
        when(storage.getObject(any(GetObjectArgs.class))).thenThrow(temporary);
        var error = assertThrows(IOException.class,
                () -> parser(storage).parse(1, 1, "videos/source", (wav, duration, window) -> fail()));
        assertSame(temporary, error);
    }
}
