package com.videotrace.parse;

import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

@Service
class RetrievalService {
    enum Mode { BM25_ONLY, DENSE_ONLY, HYBRID_GLOBAL, HYBRID_ROUTED }

    record Result(List<TimelineEntry> ranked, List<TimelineEntry> rows, List<Integer> chapters,
                  Double explicitTime, boolean outlineMiss, boolean dense, boolean bm25,
                  boolean timeFallback, long embeddingMs, long elapsedMs, List<Integer> denseSeqs, List<Integer> bm25Seqs) {}

    private static final Logger log = LoggerFactory.getLogger(RetrievalService.class);
    private static final Pattern TIME = Pattern.compile(
            "(?<![0-9:])(?:(\\d{1,4}):)?(\\d{1,4}):([0-5]\\d)(?![0-9:])|第\\s*(\\d{1,5})\\s*分钟(?:\\s*([0-5]?\\d)\\s*秒)?");
    private final TimelineStore timeline;
    private final ChapterStore chapters;
    private final IndexService indexes;

    RetrievalService(TimelineStore timeline, ChapterStore chapters, IndexService indexes) {
        this.timeline = timeline;
        this.chapters = chapters;
        this.indexes = indexes;
    }

    Result retrieve(TaskStore.Task task, String question, Mode mode) {
        long started = System.nanoTime();
        long id = task.id(), generation = task.generation();
        var explicit = TIME.matcher(question);
        if (explicit.find()) {
            double first = time(explicit);
            var hits = timeline.at(id, generation, first);
            return new Result(hits, hits.stream().limit(12).toList(), List.of(), first, false, false,
                    false, false, 0, millis(started), List.of(), List.of());
        }

        boolean lexical = mode != Mode.DENSE_ONLY;
        boolean useDense = mode != Mode.BM25_ONLY && "READY".equals(indexes.status(id, generation).status());
        long embeddingStart = System.nanoTime();
        List<Double> vector = useDense ? attempt("embedding", () -> indexes.embedQuery(question), List.of()) : List.of();
        long embeddingMs = useDense ? millis(embeddingStart) : 0;
        boolean routed = mode == Mode.HYBRID_ROUTED;
        List<VideoChapter> outline = routed ? chapters.outline(id) : List.of();
        List<Integer> selected = List.of();
        if (routed && !outline.isEmpty()) {
            List<Integer> byText = lexicalChapters(question, outline);
            List<Integer> byVector = vector.isEmpty() ? List.of() :
                    attempt("chapter", () -> indexes.dense(id, generation, vector, "chapter", List.of(), 3), List.of());
            selected = fuse(byVector, byText).stream().limit(2).toList();
        }

        final List<Integer> scope = selected;
        // Each channel fails independently. Virtual threads avoid occupying the HTTP worker while running the other search.
        List<Integer> sparseHits;
        List<Integer> denseHits;
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var denseFuture = pool.submit(() -> vector.isEmpty() ? List.<Integer>of() :
                    attempt("dense", () -> indexes.dense(id, generation, vector, "timeline", scope, 12), null));
            sparseHits = lexical ? attempt("bm25", () -> indexes.bm25(id, generation, question, scope, 12), null) : List.of();
            denseHits = attempt("dense", denseFuture::get, null);
        }
        boolean bm25 = lexical && sparseHits != null;
        boolean dense = !vector.isEmpty() && denseHits != null;
        var ranking = fuse(dense ? denseHits : List.of(), bm25 ? sparseHits : List.of());
        var wanted = new HashSet<>(ranking);
        var core = ranking.stream().limit(8).toList();
        for (int seq : core) {
            if (seq > 0) wanted.add(seq - 1);
            wanted.add(seq + 1);
        }
        Map<Integer, TimelineEntry> bySeq = timeline.bySeq(id, generation, wanted).stream()
                .collect(Collectors.toMap(TimelineEntry::seq, row -> row));
        var ranked = ranking.stream().map(bySeq::get).filter(Objects::nonNull).toList();
        var display = new LinkedHashSet<>(core);
        for (int seq : core) {
            for (int neighbor : List.of(seq - 1, seq + 1)) {
                if (display.size() < 12 && bySeq.containsKey(neighbor)) display.add(neighbor);
            }
        }
        List<TimelineEntry> rows = display.stream().sorted().map(bySeq::get).filter(Objects::nonNull).toList();
        boolean fallback = false;
        if (rows.isEmpty() && !scope.isEmpty() && (bm25 || dense)) {
            rows = outline.stream().filter(ch -> scope.contains(ch.index()))
                    .flatMap(ch -> timeline.between(id, generation, ch.startSeconds(), ch.endSeconds()).stream().limit(6))
                    .distinct().sorted(Comparator.comparingInt(TimelineEntry::seq)).limit(12).toList();
            fallback = !rows.isEmpty();
        }
        return new Result(ranked, rows, scope, null, routed && scope.isEmpty(), dense, bm25,
                fallback, embeddingMs, millis(started), dense ? denseHits : List.of(), bm25 ? sparseHits : List.of());
    }

    private static double time(java.util.regex.Matcher match) {
        if (match.group(4) != null)
            return Integer.parseInt(match.group(4)) * 60.0 + (match.group(5) == null ? 0 : Integer.parseInt(match.group(5)));
        return (match.group(1) == null ? 0 : Integer.parseInt(match.group(1)) * 3600.0)
                + Integer.parseInt(match.group(2)) * 60.0 + Integer.parseInt(match.group(3));
    }

    private static List<Integer> lexicalChapters(String question, List<VideoChapter> outline) {
        String query = question.toLowerCase(Locale.ROOT);
        var grams = bigrams(query);
        var scores = new HashMap<Integer, Double>();
        for (var chapter : outline) {
            String title = chapter.title().toLowerCase(Locale.ROOT);
            String summary = chapter.summary().toLowerCase(Locale.ROOT);
            String corpus = title + " " + summary;
            double overlap = grams.stream().filter(corpus::contains).count() / (double) Math.max(1, grams.size());
            var keywords = chapter.keywords().stream().map(k -> k.toLowerCase(Locale.ROOT))
                    .filter(k -> !k.isBlank() && query.contains(k)).limit(2).count();
            double score = (title.equals(query) ? 5 : 0) + (!title.isBlank() && (title.contains(query) || query.contains(title)) ? 3 : 0)
                    + 2 * keywords + 2 * overlap + (summary.contains(query) ? 1 : 0);
            if (score >= 0.4) scores.put(chapter.index(), score);
        }
        return sort(scores);
    }

    private static Set<String> bigrams(String text) {
        var words = text.codePoints().filter(Character::isLetterOrDigit).toArray();
        var grams = new HashSet<String>();
        for (int i = 1; i < words.length; i++) grams.add(new String(words, i - 1, 2));
        return grams;
    }

    static List<Integer> fuse(List<Integer> first, List<Integer> second) {
        Map<Integer, Double> scores = new HashMap<>();
        for (var list : List.of(first, second)) {
            int rank = 0;
            for (var item : new LinkedHashSet<>(list))
                scores.merge(item, 1.0 / (60 + ++rank), Double::sum);
        }
        return sort(scores);
    }

    private static List<Integer> sort(Map<Integer, Double> scores) {
        return scores.keySet().stream().sorted(Comparator.<Integer>comparingDouble(scores::get)
                .reversed().thenComparingInt(Integer::intValue)).toList();
    }

    static long millis(long start) { return (System.nanoTime() - start) / 1_000_000; }

    private static <T> T attempt(String channel, Callable<T> call, T unavailable) {
        try { return call.call(); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); return unavailable; }
        catch (Exception e) { log.warn("检索通道 {} 不可用 ({})", channel, e.getClass().getSimpleName()); return unavailable; }
    }
}
