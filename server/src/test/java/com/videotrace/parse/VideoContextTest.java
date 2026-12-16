package com.videotrace.parse;

import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.Test;

class VideoContextTest {
    @Test void mergesOverlappingEvidenceWithTheOriginalFrameAndSpeechTimes() throws Exception {
        var context = VideoContext.from(List.of(new VideoParser.Frame(0, "a"), new VideoParser.Frame(11.85, "b")),
                List.of(new VideoParser.Segment(2, 14, "解说")));
        assertEquals(List.of("F0", "T0", "F1"), context.evidence().stream().map(VideoContext.Evidence::id).toList());
        var frame = context.evidence().get(2);
        assertEquals(1, frame.frameIndex());
        assertEquals(11.85, frame.startSeconds());
        assertEquals(frame.startSeconds(), frame.endSeconds());
        var json = new ObjectMapper();
        assertEquals(context, json.readValue(json.writeValueAsBytes(context), VideoContext.class));
    }
}
