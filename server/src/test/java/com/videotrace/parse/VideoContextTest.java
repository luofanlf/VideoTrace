package com.videotrace.parse;

import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.Test;

class VideoContextTest {
    @Test void mergesOverlappingEvidenceWithTheOriginalFrameAndSpeechTimes() throws Exception {
        var context = VideoContext.from(List.of(new VideoParser.Frame(0, "a"), new VideoParser.Frame(11.85, "b")),
                List.of(new VideoParser.Segment(2, 14, "解说")),
                List.of(new VideoContext.ScreenText(11.85, "+56K")));
        assertEquals(List.of("F0", "T0", "F1", "O1"), context.evidence().stream().map(VideoContext.Evidence::id).toList());
        var ocr = context.evidence().get(3);
        assertEquals(1, ocr.frameIndex());
        assertEquals(11.85, ocr.startSeconds());
        assertEquals(ocr.startSeconds(), ocr.endSeconds());
        var json = new ObjectMapper();
        assertEquals(context, json.readValue(json.writeValueAsBytes(context), VideoContext.class));
    }

    @Test void rejectsScreenTextWithNoSourceImage() {
        assertThrows(IllegalArgumentException.class, () -> VideoContext.from(List.of(), List.of(),
                List.of(new VideoContext.ScreenText(12, "无来源"))));
    }

    @Test void readsReportsStoredBeforeContextsAndEvidenceIdsWereIntroduced() throws Exception {
        var old = new ObjectMapper().readValue("""
                {"durationSeconds":3,"hasAudio":false,"frames":[],"segments":[],
                 "transcriptSource":"无音轨","report":{"summary":"旧摘要","sections":[
                 {"startSeconds":0,"endSeconds":0,"text":"旧画面"}]}}
                """, VideoParser.Timeline.class);
        assertNull(old.context());
        assertNull(old.report().sections().getFirst().evidenceId());
        assertEquals("旧摘要", old.report().summary());
    }
}
