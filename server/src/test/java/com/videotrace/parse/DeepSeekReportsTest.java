package com.videotrace.parse;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayInputStream;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class DeepSeekReportsTest {
    private final ObjectMapper json = new ObjectMapper();
    private final ReportChat chat = mock(ReportChat.class);
    private final VideoParser parser = mock(VideoParser.class);
    private final DeepSeekReports reports = new DeepSeekReports(chat, json);
    private final VideoWindow window = new VideoWindow(1, 3, 6);
    private final VideoParser.Timeline timeline = new VideoParser.Timeline(9, true,
            List.of(new VideoParser.Frame(0, "before"), new VideoParser.Frame(3, "here"), new VideoParser.Frame(6, "after")),
            List.of(new VideoParser.Segment(0, 4.5, "跨界解说")), "DeepSeek ASR");

    @BeforeEach void frames() throws Exception {
        when(parser.openFrame("here")).thenAnswer(call -> new ByteArrayInputStream(new byte[]{3, 4}));
    }

    private JsonNode draft(String id) {
        var output = json.createObjectNode().put("title", "章节").put("summary", "画面说明");
        output.putArray("sections").addObject().put("text", "要点").put("evidenceId", id);
        return output;
    }

    private JsonNode verdict(boolean approve) {
        return json.createObjectNode().put("approved", approve).put("feedback", approve ? "" : "应核对原图中的数字");
    }

    @Test void critiqueSeesOriginalEvidenceAndRewriteAndSecondReviewAreBounded() throws Exception {
        when(chat.ask(anyLong(), anyLong(), anyString(), anyString(), anyString(), anyList()))
                .thenAnswer(call -> {
                    String step = call.getArgument(2), message = call.getArgument(4);
                    assertTrue(message.contains("F1 [3.0–3.0 秒]"));
                    assertTrue(message.contains("T0 [0.0–4.5 秒]"));
                    assertFalse(message.contains("F2 ["));
                    assertFalse(message.contains("F0 ["));
                    assertEquals(1, call.<List<?>>getArgument(5).size());
                    if (step.contains("review")) assertTrue(message.contains("候选章节 JSON"));
                    return switch (step) {
                        case "chapter-1-write-0" -> draft("T0");
                        case "chapter-1-review-0" -> verdict(false);
                        case "chapter-1-write-1" -> {
                            assertTrue(message.contains("应核对原图中的数字"));
                            yield draft("F1");
                        }
                        case "chapter-1-review-1" -> verdict(true);
                        default -> throw new AssertionError(step);
                    };
                });
        var chapter = reports.chapter(9, 1, window, timeline, parser);
        assertEquals(3.0, chapter.sections().getFirst().startSeconds());
        assertEquals("F1", chapter.sections().getFirst().evidenceId());
        verify(parser, times(1)).openFrame("here");
        verifyNoMoreInteractions(parser);
    }

    @Test void finalCriticRejectionDoesNotPublishOrRequestAnotherRewrite() throws Exception {
        when(chat.ask(anyLong(), anyLong(), anyString(), anyString(), anyString(), anyList()))
                .thenReturn(draft("F1"), verdict(false), draft("F1"), verdict(false));
        assertThrows(TranscriptionClient.Rejected.class, () -> reports.chapter(9, 1, window, timeline, parser));
        verify(chat, times(4)).ask(anyLong(), anyLong(), anyString(), anyString(), anyString(), anyList());
    }

    @Test void outOfWindowCitationAndInvalidCriticPayloadCannotPass() throws Exception {
        when(chat.ask(anyLong(), anyLong(), anyString(), anyString(), anyString(), anyList()))
                .thenReturn(draft("F0"), draft("F1"), json.readTree("{\"approved\":\"true\",\"feedback\":\"\"}"));
        assertThrows(TranscriptionClient.Rejected.class, () -> reports.chapter(9, 1, window, timeline, parser));
        assertThrows(TranscriptionClient.Rejected.class, () -> reports.chapter(9, 1, window, timeline, parser));
    }

    @Test void emptyWindowIsExplicitWithoutInventingEvidenceOrPayingForAReport() throws Exception {
        var empty = reports.chapter(9, 1, new VideoWindow(2, 7, 9), timeline, parser);
        assertEquals(7.0, empty.startSeconds());
        assertTrue(empty.sections().isEmpty());
        verifyNoInteractions(chat);
    }

    @Test void hierarchicalOverviewConsumesEveryChapterAndKeepsBothEndCitations() throws Exception {
        var chapters = IntStream.range(0, 13).mapToObj(i -> new VideoChapter(i, i, i + 1, "第" + i + "章", "段" + i,
                List.of(new VideoReport.Section(i, i, "要点", "F" + i)))).toList();
        when(chat.ask(anyLong(), anyLong(), anyString(), anyString(), anyString(), anyList())).thenAnswer(call -> {
            String step = call.getArgument(2);
            var group = json.readTree(call.<String>getArgument(4));
            if ("overview-0-0".equals(step)) {
                assertEquals(12, group.size());
                for (int i = 0; i < 12; i++) assertTrue(group.get(i).path("text").asText().contains("第" + i + "章"));
            } else if ("overview-0-12".equals(step)) {
                assertEquals(1, group.size());
                assertTrue(group.get(0).path("text").asText().contains("第12章"));
            } else {
                assertEquals("overview-1-0", step);
                assertEquals("overview-0-0", group.get(0).path("text").asText());
                assertEquals("overview-0-12", group.get(1).path("text").asText());
            }
            return json.createObjectNode().put("summary", step);
        });
        var report = reports.overview(9, 1, chapters);
        assertEquals("overview-1-0", report.summary());
        assertEquals(12, report.sections().size());
        assertEquals("F0", report.sections().getFirst().evidenceId());
        assertEquals("F12", report.sections().getLast().evidenceId());
    }
}
