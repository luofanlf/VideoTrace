package com.videotrace.parse;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import java.io.IOException;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Stream;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

final class ContextBuilder {
    private static final int MAX_CONTEXT = 8000;
    private static final int MAX_HISTORY = 1200;
    private static final int MAX_SUMMARY = 500;
    private static final int MAX_PREVIOUS = 800;
    private static final String SUMMARY = "\n[会话摘要·仅理解，不可引用]\n";
    private static final String HISTORY = "\n[最近两轮·仅理解指代，不可引用]\n";
    private static final String PREVIOUS = "\n[上一轮证据·可引用]\n";
    private static final String CURRENT = "\n[本轮证据·可引用]\n";
    private static final int MAX_OUTLINE = 800;
    private static final int MAX_ROWS = 12;
    private static final int MAX_ROW = 400;
    private static final int MAX_QUESTION = 500;
    private static final ObjectReader DURATION = new ObjectMapper().readerFor(Double.class).at("/durationSeconds");
    private static final Pattern WHITESPACE = Pattern.compile("[\\p{Z}\\s]+");

    private ContextBuilder() {}

    static QaContext build(TaskStore.Task task, RetrievalService.Result retrieval, List<VideoChapter> allChapters,
                           String question) {
        return build(task, retrieval, allChapters, question, true);
    }

    static QaContext build(TaskStore.Task task, RetrievalService.Result retrieval, List<VideoChapter> allChapters,
                           String question, boolean includeOutline) {
        return build(task, retrieval, allChapters, question, includeOutline, QaMemory.EMPTY);
    }

    static QaContext build(TaskStore.Task task, RetrievalService.Result retrieval, List<VideoChapter> allChapters,
                           String question, boolean includeOutline, QaMemory memory) {
        return build(task, retrieval, allChapters, question, includeOutline, memory,
                ContextBudget.defaults(), ContextCompressionPolicy.disabled());
    }

    static QaContext build(TaskStore.Task task, RetrievalService.Result retrieval, List<VideoChapter> allChapters,
                           String question, boolean includeOutline, QaMemory memory, ContextBudget budget,
                           ContextCompressionPolicy policy) {
        var normal = buildInternal(task, retrieval, allChapters, question, includeOutline, memory, budget,
                MAX_ROW, MAX_HISTORY, MAX_SUMMARY, MAX_OUTLINE, MAX_ROW);
        var level = policy.level(normal.manifest().utilization());
        if (level == ContextManifest.CompressionLevel.NONE) return normal;
        boolean l3 = level == ContextManifest.CompressionLevel.L3;
        boolean l2 = level == ContextManifest.CompressionLevel.L2;
        var compressed = buildInternal(task, retrieval, allChapters, question, includeOutline, memory, budget,
                l3 ? ContextCompressionPolicy.L3_ROW_CHARS : policy.l1RowChars(),
                l3 ? ContextCompressionPolicy.L3_HISTORY_CHARS : l2 ? policy.l2HistoryChars() : MAX_HISTORY,
                l3 ? ContextCompressionPolicy.L3_SUMMARY_CHARS : l2 ? policy.l2SummaryChars() : MAX_SUMMARY,
                l3 ? ContextCompressionPolicy.L3_OUTLINE_CHARS : MAX_OUTLINE,
                l3 ? ContextCompressionPolicy.L3_PREVIOUS_CHARS : MAX_ROW);
        // L3 that still exceeds the input budget gets one deeper pass, never a silent row drop.
        if (l3 && compressed.manifest().utilization() >= 1.0) {
            var hard = buildInternal(task, retrieval, allChapters, question, includeOutline, memory, budget,
                    ContextCompressionPolicy.L3_HARD_ROW_CHARS, ContextCompressionPolicy.L3_HARD_HISTORY_CHARS,
                    ContextCompressionPolicy.L3_HARD_SUMMARY_CHARS, ContextCompressionPolicy.L3_HARD_OUTLINE_CHARS,
                    ContextCompressionPolicy.L3_HARD_PREVIOUS_CHARS);
            if (hard.manifest().utilization() < compressed.manifest().utilization()
                    && hard.visibleSeqs().equals(normal.visibleSeqs())
                    && hard.evidenceRows().equals(normal.evidenceRows())) compressed = hard;
        }
        // Compression only shortens non-citable text and evidence text; evidence rows/seqs must not change.
        if (compressed.manifest().utilization() >= normal.manifest().utilization()
                || !compressed.visibleSeqs().equals(normal.visibleSeqs())
                || !compressed.evidenceRows().equals(normal.evidenceRows())) return normal;
        return compressed.withManifest(compressed.manifest().withLevel(level));
    }

    private static QaContext buildInternal(TaskStore.Task task, RetrievalService.Result retrieval,
                                           List<VideoChapter> allChapters, String question, boolean includeOutline,
                                           QaMemory memory, ContextBudget budget, int rowChars,
                                           int historyLimit, int summaryLimit, int outlineLimit, int previousChars) {
        var chapters = allChapters.stream().sorted(Comparator.comparingDouble(VideoChapter::startSeconds)).toList();
        var selected = selectChapters(retrieval, chapters);
        var route = retrieval.route();
        String scope = switch (route) {
            case EXPLICIT_TIME -> "指定时刻 " + clock(retrieval.explicitTime());
            case CHAPTERS -> selected.isEmpty() ? "所选章节" : selected.stream().limit(2)
                    .map(ch -> chapterNumber(ch) + " " + interval(ch)).collect(Collectors.joining("、"));
            case CROSS_CHAPTER -> "全片，跨章综合";
            case GLOBAL_SUMMARY -> "全片，总结";
            case GLOBAL_FALLBACK -> "全片，章节未命中";
            case GLOBAL_BASELINE -> "全片检索";
        };
        String video = "[视频]\n时长 " + duration(task, chapters) + "；检索范围：" + scope + "\n";
        String outline = includeOutline ? outline(route, selected, outlineLimit) : "";
        String outlineSection = section("\n[大纲·仅定位，不可引用]\n", outline);
        String questionSection = "\n[问题]\n" + clip(question, MAX_QUESTION);

        var current = evidenceRows(retrieval.rows(), MAX_ROWS);
        var previous = evidenceRows(memory.previousEvidence(), 3);
        var currentIds = current.stream().map(TimelineEntry::seq).toList();
        var previousIds = previous.stream().map(TimelineEntry::seq).toList();
        var shared = previousIds.stream().filter(currentIds::contains).toList();
        var previousOnly = previous.stream().filter(row -> !currentIds.contains(row.seq())).toList();
        // An overlapping source retains the current evidence budget and appears in full only once.
        String reused = shared.isEmpty() ? "" : "上一轮引用的行也在本轮证据中：" +
                shared.stream().map(String::valueOf).collect(Collectors.joining("、")) + "。\n";
        String previousSection = section(PREVIOUS, reused + renderRows(previousOnly,
                MAX_PREVIOUS - reused.length(), previousChars));
        String currentSection = CURRENT + renderRows(current, MAX_ROW * MAX_ROWS, rowChars);

        // Allocate the remaining characters to recent dialogue before the older summary.
        int remaining = MAX_CONTEXT - video.length() - outlineSection.length() - previousSection.length()
                - currentSection.length() - questionSection.length();
        String history = history(memory.recentMessages(), Math.min(historyLimit, remaining - HISTORY.length()));
        String historySection = section(HISTORY, history);
        int summaryBudget = Math.min(summaryLimit, remaining - historySection.length() - SUMMARY.length());
        String summary = clip(singleLine(memory.summary()), summaryBudget);
        String text = video + outlineSection + section(SUMMARY, summary) + historySection + previousSection
                + currentSection + questionSection;

        var rows = Stream.concat(previousOnly.stream(), current.stream()).toList();
        var visibleIds = rows.stream().map(TimelineEntry::seq).toList();
        var frames = rows.stream().filter(ContextBuilder::hasFrame).map(TimelineEntry::seq).collect(Collectors.toSet());
        var estimatedTokens = TokenEstimator.estimate(text);
        var stats = new ContextStats(text.length(), outline.length(), history.length(), summary.length(),
                currentIds.size(), previousIds.size(), route, estimatedTokens);
        var estimatedPromptTokens = TokenEstimator.estimatePrompt(text);
        var manifest = new ContextManifest(text.length(), estimatedTokens, estimatedPromptTokens,
                budget.maxInputTokens(), budget.utilization(estimatedPromptTokens), ContextManifest.CompressionLevel.NONE,
                outline.length(), history.length(), summary.length(), previousIds.size(), currentIds.size());
        return new QaContext(text, visibleIds, frames, rows, previousIds, currentIds, stats, manifest);
    }

    private static String section(String heading, String content) {
        return content.isEmpty() ? "" : heading + content;
    }

    static String recentDialogue(List<QaMemory.Message> messages) {
        return history(messages, MAX_HISTORY);
    }

    private static String history(List<QaMemory.Message> messages, int budget) {
        var out = new StringBuilder();
        var recent = messages.subList(Math.max(0, messages.size() - 4), messages.size());
        for (int i = 0; i < recent.size(); i++) {
            var message = recent.get(i);
            String role = switch (message.role()) {
                case "USER" -> "用户：";
                case "ASSISTANT" -> "助手：";
                default -> "";
            };
            String content = singleLine(message.content());
            int share = (budget - out.length()) / (recent.size() - i);
            if (!role.isEmpty() && !content.isEmpty() && share > role.length() + 1) {
                out.append(role).append(clip(content, share - role.length() - 1)).append('\n');
            }
        }
        return out.toString();
    }

    private static boolean hasFrame(TimelineEntry row) {
        return row.src().stream().anyMatch(s -> s.type() == VideoContext.Source.FRAME && s.frameIndex() != null);
    }

    private static List<TimelineEntry> evidenceRows(List<TimelineEntry> candidates, int limit) {
        Set<Integer> seen = new HashSet<>();
        return candidates.stream().sorted(Comparator.comparingDouble(TimelineEntry::startSeconds)
                        .thenComparingInt(TimelineEntry::seq))
                .filter(row -> !row.text().isBlank() || hasFrame(row))
                .filter(row -> seen.add(row.seq())).limit(limit).toList();
    }

    private static String renderRows(List<TimelineEntry> rows, int budget) {
        return renderRows(rows, budget, MAX_ROW);
    }

    private static String renderRows(List<TimelineEntry> rows, int budget, int rowCharLimit) {
        var out = new StringBuilder();
        for (int i = 0; i < rows.size(); i++) {
            var row = rows.get(i);
            String labels = row.src().stream().map(TimelineSource::type).distinct().map(source -> switch (source) {
                case FRAME -> "画面";
                case ASR -> "语音";
                case OCR -> "屏幕文字";
            }).collect(Collectors.joining("+"));
            String prefix = "[#" + row.seq() + "] [" + clock(row.startSeconds()) + "," + clock(row.endSeconds()) + ") "
                    + labels + (hasFrame(row) ? "（可回看画面）" : "") + "：";
            int share = Math.min(rowCharLimit, (budget - out.length()) / (rows.size() - i));
            out.append(prefix).append(clip(singleLine(row.text()), share - prefix.length() - 1)).append('\n');
        }
        return out.toString();
    }

    private static List<VideoChapter> selectChapters(RetrievalService.Result result, List<VideoChapter> chapters) {
        return switch (result.route()) {
            // Both adjoining chapters help orient the answer exactly at a chapter boundary.
            case EXPLICIT_TIME -> chapters.stream().filter(ch -> ch.startSeconds() <= result.explicitTime()
                    && result.explicitTime() <= ch.endSeconds()).toList();
            case CHAPTERS -> chapters.stream().filter(ch -> result.chapters().contains(ch.index())).toList();
            case CROSS_CHAPTER -> chapters.stream().filter(ch -> result.chapters().contains(ch.index())
                    || result.rows().stream().anyMatch(row -> row.startSeconds() < ch.endSeconds()
                    && ch.startSeconds() < row.endSeconds())).toList();
            case GLOBAL_SUMMARY, GLOBAL_FALLBACK, GLOBAL_BASELINE -> chapters;
        };
    }

    private static String outline(RetrievalRoute route, List<VideoChapter> chapters, int limit) {
        boolean titlesOnly = route == RetrievalRoute.GLOBAL_FALLBACK || route == RetrievalRoute.GLOBAL_BASELINE;
        var out = new StringBuilder();
        for (int i = 0; i < chapters.size(); i++) {
            var chapter = chapters.get(i);
            // Reserve a share for every remaining chapter, even if the first summary is very long.
            int space = (limit - out.length()) / (chapters.size() - i);
            if (space < 2) continue;
            String title = singleLine(chapter.title());
            String summary = titlesOnly ? "" : singleLine(chapter.summary());
            String prefix = chapterNumber(chapter) + " ";
            if (space >= 32) prefix += interval(chapter) + " ";
            int available = Math.max(0, space - prefix.length() - 1);
            if (!summary.isEmpty() && title.length() + summary.length() + 1 > available) {
                title = clip(title, Math.max(available / 2, available - summary.length() - 1));
            }
            String line = prefix + title + (summary.isEmpty() ? "" : "｜" + summary);
            out.append(clip(line, space - 1)).append('\n');
        }
        return out.toString();
    }

    private static String singleLine(String text) {
        // Keep printed evidence IDs and section boundaries distinct from text copied from the video.
        return WHITESPACE.matcher(text.strip()).replaceAll(" ").replace("[#", "［#");
    }

    private static String duration(TaskStore.Task task, List<VideoChapter> chapters) {
        if (task.timeline() != null) {
            try {
                Double seconds = DURATION.readValue(task.timeline());
                if (seconds != null && Double.isFinite(seconds) && seconds > 0) return clock(seconds);
            } catch (IOException ignored) {
                // A published, complete outline also ends at the video's duration.
            }
        }
        return chapters.isEmpty() || chapters.size() != task.chapterCount()
                ? "未知" : clock(chapters.getLast().endSeconds());
    }

    private static String chapterNumber(VideoChapter chapter) {
        return "第" + (chapter.index() + 1) + "章";
    }

    private static String interval(VideoChapter chapter) {
        return clock(chapter.startSeconds()) + "–" + clock(chapter.endSeconds());
    }

    private static String clock(double seconds) {
        long ms = Math.round(seconds * 1000);
        String time = String.format(Locale.ROOT, "%02d:%02d", ms / 60000, ms / 1000 % 60);
        return ms % 1000 == 0 ? time : time + String.format(Locale.ROOT, ".%03d", ms % 1000);
    }

    private static String clip(String text, int limit) {
        if (limit <= 0) return "";
        if (text.length() <= limit) return text;
        int end = Character.isHighSurrogate(text.charAt(limit - 1)) ? limit - 1 : limit;
        return text.substring(0, end);
    }
}
