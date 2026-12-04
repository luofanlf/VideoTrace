package com.videotrace.parse;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class ContextBuilderTest {
    private final TaskStore.Task task = new TaskStore.Task(5, "SUCCEEDED", null,
            "{\"durationSeconds\":180,\"frames\":[]}", 1, 1, null, null, 3, "timeline");
    private final List<VideoChapter> chapters = List.of(chapter(0, "起源", "首章摘要"),
            chapter(1, "机制", "中章摘要"), chapter(2, "应用", "尾章摘要"));
    private static final TimelineSource SPEECH = new TimelineSource(VideoContext.Source.ASR, "T99", null);

    private static VideoChapter chapter(int i, String title, String summary) {
        return new VideoChapter(i, i * 60, (i + 1) * 60, title, summary, List.of());
    }

    private static TimelineEntry speech(int seq, int start) {
        return new TimelineEntry(seq, start, start + 2, "原文" + seq, List.of(SPEECH));
    }

    private static RetrievalService.Result result(RetrievalRoute route, List<TimelineEntry> rows,
                                                   List<Integer> indices, Double time) {
        return new RetrievalService.Result(route, List.of(), rows, indices, time, false, false, true,
                false, 0, 0, List.of(), List.of());
    }

    @Test void exactTimeSelectsContainingChapterAndBothSidesOfSharedBoundary() {
        var row = speech(6, 60);
        var edge = ContextBuilder.build(task, result(RetrievalRoute.EXPLICIT_TIME, List.of(row), List.of(), 60.0),
                chapters, "01:00 正在讲什么？");
        assertTrue(edge.text().contains("时长 03:00；检索范围：指定时刻 01:00"));
        assertTrue(edge.text().contains("起源"));
        assertTrue(edge.text().contains("机制"));
        assertFalse(edge.text().contains("应用"));
        assertEquals(List.of(6), edge.visibleSeqs());

        var inside = ContextBuilder.build(task, result(RetrievalRoute.EXPLICIT_TIME, List.of(row), List.of(), 60.25),
                chapters, "讲了什么？");
        assertTrue(inside.text().contains("01:00.250"));
        assertFalse(inside.text().contains("首章摘要"));
        assertTrue(inside.text().contains("中章摘要"));
    }

    @Test void selectedChaptersAreNumberedForReadersAndNeverBecomeEvidence() {
        var scope = result(RetrievalRoute.CHAPTERS, List.of(speech(5, 60)), List.of(1), null);
        var context = ContextBuilder.build(task, scope, chapters, "这章说什么？");
        assertTrue(context.text().contains("检索范围：第2章 01:00–02:00"));
        assertTrue(context.text().contains("中章摘要"));
        assertFalse(context.text().contains("首章摘要"));
        assertFalse(context.text().contains("尾章摘要"));
        assertEquals(List.of(5), context.visibleSeqs());
        assertEquals(1, context.stats().currentRows());
        assertEquals(RetrievalRoute.CHAPTERS, context.stats().route());
        assertEquals(TokenEstimator.estimate(context.text()), context.stats().estimatedTokens());
        assertTrue(context.stats().estimatedTokens() > 0);
        assertEquals(TokenEstimator.estimatePrompt(context.text()), context.manifest().estimatedPromptTokens());
        assertEquals(ContextBudget.DEFAULT_MAX_INPUT_TOKENS, context.manifest().maxInputTokens());
        assertEquals(ContextManifest.CompressionLevel.NONE, context.manifest().level());
    }

    @Test void crossChapterUsesOverlappingEvidenceEvenWhenGlobalRetrievalReturnedNoChapterIds() {
        var scope = result(RetrievalRoute.CROSS_CHAPTER, List.of(speech(20, 120), speech(2, 3)), List.of(), null);
        var context = ContextBuilder.build(task, scope, chapters, "开头的例子与结尾有什么关系？");
        assertTrue(context.text().contains("起源"));
        assertTrue(context.text().contains("应用"));
        assertFalse(context.text().contains("中章摘要"));
        assertEquals(List.of(2, 20), context.visibleSeqs());
        assertTrue(context.text().indexOf("[#2]") < context.text().indexOf("[#20]"));
    }

    @Test void fullSummaryIncludesAllChaptersAndAblationRemovesOnlyOutline() {
        var scope = result(RetrievalRoute.GLOBAL_SUMMARY, List.of(speech(3, 6)), List.of(), null);
        var context = ContextBuilder.build(task, scope, chapters, "全片的主线是什么？");
        int outlineStart = context.text().indexOf("\n[大纲·仅定位，不可引用]\n");
        int evidenceStart = context.text().indexOf("\n[本轮证据·可引用]\n");
        for (var ch : chapters) {
            assertTrue(context.text().contains(ch.title()));
            assertTrue(context.text().contains(ch.summary()));
        }
        var control = ContextBuilder.build(task, scope, chapters, "全片的主线是什么？", false);
        assertEquals(context.text().substring(0, outlineStart) + context.text().substring(evidenceStart), control.text());
        assertEquals(context.evidenceRows(), control.evidenceRows());
        assertEquals(0, control.stats().outlineChars());
        assertEquals(0, control.stats().historyChars());
        assertEquals(0, control.stats().previousRows());
    }

    @Test void fallbackShowsTitlesWithoutSummariesAndEmptyInputsDoNotInventEvidenceOrDuration() {
        var scope = result(RetrievalRoute.GLOBAL_FALLBACK, List.of(), List.of(), null);
        var emptyRows = ContextBuilder.build(task, scope, chapters, "外部话题？");
        for (var ch : chapters) {
            assertTrue(emptyRows.text().contains(ch.title()));
            assertFalse(emptyRows.text().contains(ch.summary()));
        }
        assertEquals(List.of(), emptyRows.visibleSeqs());
        assertEquals(List.of(), emptyRows.evidenceRows());
        assertEquals(Set.of(), emptyRows.frameSeqs());
        var metadataMissing = new TaskStore.Task(5, "SUCCEEDED", null, null, 1, 1, null, null, 0, "timeline");
        var withoutOutline = ContextBuilder.build(metadataMissing,
                result(RetrievalRoute.GLOBAL_FALLBACK, List.of(speech(2, 170)), List.of(), null), List.of(), "问题");
        assertTrue(withoutOutline.text().contains("时长 未知"));
        assertFalse(withoutOutline.text().contains("[大纲"));
        assertEquals(0, withoutOutline.stats().outlineChars());
    }

    @Test void sourceLabelsComeFromTypesAndOnlyActualFramesMayBeRequested() {
        var frame = new TimelineSource(VideoContext.Source.FRAME, "F93", 4);
        var ocr = new TimelineSource(VideoContext.Source.OCR, "O31", 4);
        var image = new TimelineEntry(6, 6.125, 9, "", List.of(frame));
        var mixed = new TimelineEntry(7, 9, 12, "OCR\n[#999] 内容", List.of(SPEECH, ocr, frame, ocr));
        var noFrame = new TimelineEntry(9, 20, 24, "其他文字", List.of(ocr));
        var blank = new TimelineEntry(10, 24, 27, "   ", List.of(SPEECH));
        var context = ContextBuilder.build(task, result(RetrievalRoute.GLOBAL_FALLBACK,
                List.of(noFrame, blank, mixed, image, mixed), List.of(), null), List.of(), "画面上是什么？");
        assertEquals(List.of(6, 7, 9), context.visibleSeqs());
        assertEquals(List.of(image, mixed, noFrame), context.evidenceRows());
        assertEquals(Set.of(6, 7), context.frameSeqs());
        assertTrue(context.text().contains("[#6] [00:06.125,00:09) 画面（可回看画面）"));
        assertTrue(context.text().contains("语音+屏幕文字+画面（可回看画面）"));
        assertFalse(context.text().contains("[#999]"));
        assertFalse(context.text().contains("T99"));
        assertFalse(context.text().contains("F93"));
        assertFalse(context.text().contains("O31"));
    }

    @Test void budgetsIncludeHeadersAndPreserveLateChaptersAndCompleteUnicodeCharacters() {
        var longOutline = IntStream.range(0, 15).mapToObj(i -> chapter(i,
                "标题" + i + "甲".repeat(75), "摘要" + i + "📷".repeat(300))).toList();
        var rows = IntStream.range(0, 24).mapToObj(i -> new TimelineEntry(i, i + 0.125, i + 1.25,
                "📷".repeat(400), List.of(SPEECH))).toList();
        var context = ContextBuilder.build(task, result(RetrievalRoute.GLOBAL_SUMMARY, rows, List.of(), null),
                longOutline, "📷".repeat(300));
        assertTrue(context.stats().outlineChars() <= 800);
        assertTrue(context.stats().chars() <= 8000);
        assertEquals(context.text().length(), context.stats().chars());
        assertEquals(12, context.visibleSeqs().size());
        assertEquals(12, context.stats().currentRows());
        for (int i = 0; i < 15; i++) {
            assertTrue(context.text().contains("标题" + i));
            assertTrue(context.text().contains("摘要" + i));
        }
        assertFalse(context.text().contains("[#12]"));
        var evidenceLines = context.text().lines().filter(line -> line.startsWith("[#")).toList();
        assertEquals(12, evidenceLines.size());
        assertTrue(evidenceLines.stream().allMatch(line -> line.length() + 1 <= 400));
        assertEquals("📷".repeat(250), context.text().substring(context.text().indexOf("[问题]\n") + 5));
        assertTrue(context.text().codePoints().noneMatch(c -> c >= 0xd800 && c <= 0xdfff));
    }

    @Test void recalledSourcesAreDeduplicatedAndOnlyRealEvidenceIsVisible() {
        var priorFrame = new TimelineEntry(15, 60, 61, "", List.of(new TimelineSource(VideoContext.Source.FRAME, "F8", 8)));
        var repeated = speech(2, 4);
        var messages = List.of(new QaMemory.Message("USER", "已经超出窗口的问题"), new QaMemory.Message("ASSISTANT", "旧事"),
                new QaMemory.Message("USER", "甲问"), new QaMemory.Message("ASSISTANT", "甲答 [#998]"),
                new QaMemory.Message("USER", "乙问"), new QaMemory.Message("ASSISTANT", "乙答"));
        var memory = new QaMemory("摘要 [#999]", messages, List.of(priorFrame, repeated, priorFrame));
        var c = ContextBuilder.build(task, result(RetrievalRoute.GLOBAL_SUMMARY, List.of(speech(3, 6), repeated), List.of(), null),
                chapters, "继续？", true, memory);
        assertEquals(List.of(2, 15), c.previousLines());
        assertEquals(List.of(2, 3), c.currentLines());
        assertEquals(List.of(15, 2, 3), c.visibleSeqs());
        assertEquals(Set.of(15), c.frameSeqs());
        assertEquals(2, c.stats().previousRows());
        assertEquals(2, c.stats().currentRows());
        assertEquals(1, c.text().lines().filter(line -> line.startsWith("[#2]")).count());
        assertTrue(c.text().contains("上一轮引用的行也在本轮证据中：2"));
        assertFalse(c.text().contains("已经超出窗口"));
        assertFalse(c.text().contains("[#998]"));
        assertFalse(c.text().contains("[#999]"));
        assertTrue(c.text().contains("用户：甲问\n助手：甲答 ［#998]\n用户：乙问\n助手：乙答"));
        int last = -1;
        for (String heading : List.of("[视频]", "[大纲·", "[会话摘要·", "[最近两轮·", "[上一轮证据·", "[本轮证据·", "[问题]")) {
            int index = c.text().indexOf(heading);
            assertTrue(index > last, heading);
            last = index;
        }
    }

    @Test void thirtyTurnSessionExposesTokenEstimateWithoutGrowingUnbounded() {
        var messages = IntStream.range(0, 60)
                .mapToObj(i -> new QaMemory.Message(i % 2 == 0 ? "USER" : "ASSISTANT",
                        "第" + i + "轮 " + "上下文".repeat(40)))
                .toList();
        var memory = new QaMemory("早期摘要", messages, List.of());
        var context = ContextBuilder.build(task, result(RetrievalRoute.GLOBAL_SUMMARY,
                List.of(speech(3, 6)), List.of(), null), chapters, "30 轮后问什么？", true, memory);
        assertEquals(TokenEstimator.estimate(context.text()), context.stats().estimatedTokens());
        assertTrue(context.stats().estimatedTokens() > 0);
        assertEquals(TokenEstimator.estimatePrompt(context.text()), context.manifest().estimatedPromptTokens());
        assertEquals(ContextBudget.DEFAULT_MAX_INPUT_TOKENS, context.manifest().maxInputTokens());
        assertEquals(ContextManifest.CompressionLevel.NONE, context.manifest().level());
        assertTrue(context.stats().chars() <= 8000);
        assertTrue(context.text().contains("第56轮"));
        assertFalse(context.text().contains("第0轮"));
    }

    @Test void l1CompressionShrinksRowTextButKeepsEveryEvidenceSeq() {
        var rows = IntStream.range(0, 12)
                .mapToObj(i -> new TimelineEntry(i, i, i + 1, "证".repeat(400), List.of(SPEECH)))
                .toList();
        var budget = new ContextBudget(7000);
        var normal = ContextBuilder.build(task, result(RetrievalRoute.GLOBAL_SUMMARY, rows, List.of(), null),
                chapters, "长证据问题", true, QaMemory.EMPTY, budget, ContextCompressionPolicy.disabled());
        var compressed = ContextBuilder.build(task, result(RetrievalRoute.GLOBAL_SUMMARY, rows, List.of(), null),
                chapters, "长证据问题", true, QaMemory.EMPTY, budget, ContextCompressionPolicy.l1Defaults());

        assertTrue(normal.manifest().utilization() >= 0.50 && normal.manifest().utilization() < 0.70,
                "test must enter the L1 band: " + normal.manifest().utilization());
        assertEquals(ContextManifest.CompressionLevel.NONE, normal.manifest().level());
        assertEquals(ContextManifest.CompressionLevel.L1, compressed.manifest().level());
        assertTrue(compressed.text().length() < normal.text().length());
        assertEquals(normal.visibleSeqs(), compressed.visibleSeqs());
        assertEquals(normal.evidenceRows(), compressed.evidenceRows());
        assertEquals(12, compressed.evidenceRows().size());
        for (int seq = 0; seq < 12; seq++) assertTrue(compressed.text().contains("[#" + seq + "]"));
        assertTrue(compressed.manifest().utilization() < normal.manifest().utilization());
        var belowBand = ContextBuilder.build(task, result(RetrievalRoute.GLOBAL_SUMMARY, rows, List.of(), null),
                chapters, "长证据问题", true, QaMemory.EMPTY, ContextBudget.defaults(),
                ContextCompressionPolicy.l1Defaults());
        assertEquals(ContextManifest.CompressionLevel.NONE, belowBand.manifest().level());
        assertEquals(normal.visibleSeqs(), belowBand.visibleSeqs());
    }

    @Test void l2CompressionShrinksHistoryAndSummaryButKeepsRecentEvidenceVisible() {
        var rows = IntStream.range(0, 12)
                .mapToObj(i -> new TimelineEntry(i, i, i + 1, "证".repeat(400), List.of(SPEECH)))
                .toList();
        var messages = IntStream.range(0, 60)
                .mapToObj(i -> new QaMemory.Message(i % 2 == 0 ? "USER" : "ASSISTANT",
                        "第" + i + "轮 " + "对话".repeat(30)))
                .toList();
        var memory = new QaMemory("第1轮事实：讲者用了1500小时。" + "摘".repeat(700), messages, List.of());
        var budget = new ContextBudget(7000);
        var policy = new ContextCompressionPolicy(true, 0.0, 0.30, 1.0, 200, 600, 250);
        var normal = ContextBuilder.build(task, result(RetrievalRoute.GLOBAL_SUMMARY, rows, List.of(), null),
                chapters, "30 轮后的问题", true, memory, budget, ContextCompressionPolicy.disabled());
        var l2 = ContextBuilder.build(task, result(RetrievalRoute.GLOBAL_SUMMARY, rows, List.of(), null),
                chapters, "30 轮后的问题", true, memory, budget, policy);

        assertTrue(normal.manifest().utilization() >= 0.30 && normal.manifest().utilization() < 1.0);
        assertEquals(ContextManifest.CompressionLevel.L2, l2.manifest().level());
        assertTrue(l2.stats().summaryChars() <= 250);
        assertTrue(l2.stats().summaryChars() < normal.stats().summaryChars());
        assertTrue(l2.stats().historyChars() <= 600);
        assertEquals(normal.visibleSeqs(), l2.visibleSeqs());
        assertEquals(normal.evidenceRows(), l2.evidenceRows());
        assertTrue(l2.text().contains("第1轮事实"));
        assertTrue(l2.text().contains("第58轮"));
    }

    @Test void l3AutoCompactShrinksNonCitableTextAndKeepsEveryEvidenceSeq() {
        var rows = IntStream.range(0, 12)
                .mapToObj(i -> new TimelineEntry(i, i, i + 1, "证".repeat(400), List.of(SPEECH)))
                .toList();
        var messages = IntStream.range(0, 100)
                .mapToObj(i -> new QaMemory.Message(i % 2 == 0 ? "USER" : "ASSISTANT",
                        "第" + i + "轮 " + "对话".repeat(30)))
                .toList();
        var memory = new QaMemory("第1轮事实：讲者用了1500小时。" + "摘".repeat(700), messages, List.of());
        var budget = new ContextBudget(3000);
        var normal = ContextBuilder.build(task, result(RetrievalRoute.GLOBAL_SUMMARY, rows, List.of(), null),
                chapters, "50 轮后的问题", true, memory, budget, ContextCompressionPolicy.disabled());
        var l3 = ContextBuilder.build(task, result(RetrievalRoute.GLOBAL_SUMMARY, rows, List.of(), null),
                chapters, "50 轮后的问题", true, memory, budget, ContextCompressionPolicy.l1Defaults());

        assertTrue(normal.manifest().utilization() >= 0.85);
        assertEquals(ContextManifest.CompressionLevel.L3, l3.manifest().level());
        assertTrue(l3.manifest().utilization() < 1.0);
        assertTrue(l3.stats().summaryChars() <= 120);
        assertTrue(l3.stats().historyChars() <= 300);
        assertTrue(l3.stats().chars() < normal.stats().chars());
        assertEquals(normal.visibleSeqs(), l3.visibleSeqs());
        assertEquals(normal.evidenceRows(), l3.evidenceRows());
        for (int seq = 0; seq < 12; seq++) assertTrue(l3.text().contains("[#" + seq + "]"));
        assertTrue(l3.text().contains("第1轮事实"));
        assertTrue(l3.text().contains("第98轮"));
    }

    @Test void twentyThirtyAndFiftyTurnContextsCompressWithoutLosingEvidence() {
        var rows = IntStream.range(0, 12)
                .mapToObj(i -> new TimelineEntry(i, i, i + 1, "证".repeat(400), List.of(SPEECH)))
                .toList();
        for (int turns : new int[]{20, 30, 50}) {
            var messages = IntStream.range(0, turns * 2)
                    .mapToObj(i -> new QaMemory.Message(i % 2 == 0 ? "USER" : "ASSISTANT",
                            "第" + i + "轮 " + "对话".repeat(30)))
                    .toList();
            var memory = new QaMemory("第1轮事实：讲者用了1500小时。" + "摘".repeat(700), messages, List.of());
            var budget = new ContextBudget(2500);
            var normal = ContextBuilder.build(task, result(RetrievalRoute.GLOBAL_SUMMARY, rows, List.of(), null),
                    chapters, "长会话问题", true, memory, budget, ContextCompressionPolicy.disabled());
            var compressed = ContextBuilder.build(task, result(RetrievalRoute.GLOBAL_SUMMARY, rows, List.of(), null),
                    chapters, "长会话问题", true, memory, budget, ContextCompressionPolicy.l1Defaults());
            assertTrue(compressed.manifest().level() == ContextManifest.CompressionLevel.L3
                    || compressed.manifest().level() == ContextManifest.CompressionLevel.L2, "turns=" + turns);
            assertTrue(compressed.manifest().estimatedPromptTokens() < normal.manifest().estimatedPromptTokens());
            assertTrue(compressed.manifest().utilization() < 1.0);
            assertEquals(normal.visibleSeqs(), compressed.visibleSeqs());
            assertEquals(normal.evidenceRows(), compressed.evidenceRows());
            assertEquals(12, compressed.visibleSeqs().size());
        }
    }

    @Test void fullContextDropsSummaryBeforeHistoryAndPreservesEveryEvidenceRow() {
        var longChapters = IntStream.range(0, 20).mapToObj(i -> chapter(i, "标题", "大".repeat(1000))).toList();
        var rows = IntStream.range(0, 18).mapToObj(i -> new TimelineEntry(i, i, i + 1, "证".repeat(600), List.of(SPEECH))).toList();
        var messages = IntStream.range(0, 4).mapToObj(i -> new QaMemory.Message(i % 2 == 0 ? "USER" : "ASSISTANT",
                "话".repeat(1800))).toList();
        var memory = new QaMemory("摘".repeat(700), messages, rows.subList(12, 18));
        var c = ContextBuilder.build(task, result(RetrievalRoute.GLOBAL_SUMMARY, rows.subList(0, 12), List.of(), null),
                longChapters, "问".repeat(600), true, memory);
        assertTrue(c.text().length() <= 8000);
        assertEquals(0, c.stats().summaryChars());
        assertTrue(c.stats().historyChars() <= 1200 && c.stats().historyChars() > 500);
        assertEquals(800, c.stats().outlineChars());
        assertEquals(15, c.evidenceRows().size());
        assertEquals(List.of(12, 13, 14), c.previousLines());
        assertEquals(4800, c.text().indexOf("\n[问题]") - (c.text().indexOf("\n[本轮证据·可引用]\n") + "\n[本轮证据·可引用]\n".length()));
        assertEquals(800, c.text().indexOf("\n[本轮证据") - (c.text().indexOf("\n[上一轮证据·可引用]\n") + "\n[上一轮证据·可引用]\n".length()));

        var light = ContextBuilder.build(task, result(RetrievalRoute.GLOBAL_FALLBACK, List.of(), List.of(), null),
                List.of(), "问", true, memory);
        assertEquals(500, light.stats().summaryChars());
        assertEquals(1200, light.stats().historyChars());
    }
}
