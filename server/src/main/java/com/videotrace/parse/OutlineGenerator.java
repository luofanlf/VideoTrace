package com.videotrace.parse;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.function.Function;
import org.springframework.stereotype.Component;

@Component
class OutlineGenerator {
    record Batch(int batchId, double start, double end, String text) {}
    record Summary(int batchId, double start, double end, String summary, List<String> keywords) {}
    private final ReportChat chat;
    private final ObjectMapper json;
    private final DeepSeekSettings settings;

    OutlineGenerator(ReportChat chat, ObjectMapper json, DeepSeekSettings settings) {
        this.chat = chat;
        this.json = json;
        this.settings = settings;
    }

    static List<Batch> batches(List<TimelineEntry> rows, double duration, double seconds, int maxChars) {
        var batches = new ArrayList<Batch>();
        var text = new StringBuilder();
        double start = 0;
        int count = 0;
        for (var row : rows) {
            String line = row.text().isBlank() ? "" : "[#" + row.seq() + " " + row.startSeconds() + "s] " + row.text() + "\n";
            line = clip(line, maxChars);
            if (count > 0 && row.startSeconds() > start && (row.startSeconds() - start >= seconds
                    || count >= 40 || text.length() + line.length() > maxChars)) {
                batches.add(new Batch(batches.size(),start,row.startSeconds(),text.toString()));
                start = row.startSeconds();
                count = 0;
                text.setLength(0);
            }
            text.append(clip(line,maxChars - text.length()));
            count++;
        }
        batches.add(new Batch(batches.size(),start,duration,text.toString()));
        return List.copyOf(batches);
    }

    List<VideoChapter> generate(long task, long generation, double duration, List<TimelineEntry> rows) throws Exception {
        if (rows.stream().allMatch(r -> r.text().isBlank()))
            return List.of(new VideoChapter(0,0,duration,"全片","没有可用文字",List.of()));
        var batches = batches(rows, duration, settings.batchSeconds, settings.batchChars);
        var summaries = new ArrayList<Summary>();
        for (var b : batches) {
            Summary s = b.text().isBlank() ? null : validated(task,generation,"outline-b-" + b.batchId(),
                    "概括时间轴内容，仅输出 JSON，包含 summary（最长600字）和 keywords（3至6个主题词），不新增事实。",
                    b.text(), node -> new Summary(b.batchId(),b.start(),b.end(),field(node,"summary",600),keywords(node)));
            summaries.add(s != null ? s : new Summary(b.batchId(),b.start(),b.end(),clip(b.text(),200),List.of()));
        }
        int target = duration < 600 ? 1 : Math.min(batches.size(),Math.clamp(Math.round(duration / 600),3,15));
        List<VideoChapter> chapters = validated(task,generation,"outline-r-0",
                "将相邻批次合并成 " + target + " 章。返回 JSON chapters 数组，每项含 firstBatch,lastBatch,title,summary,keywords。完整覆盖所有批次。",
                json.writeValueAsString(summaries), node -> decode(node,summaries,target));
        if (chapters != null) return chapters;
        var fallback = new ArrayList<VideoChapter>();
        for (int i = 0; i < target; i++) {
            int first = i * summaries.size() / target;
            int end = (i + 1) * summaries.size() / target;
            var group = summaries.subList(first,end);
            var terms = new LinkedHashSet<String>();
            var text = new StringBuilder();
            for (var item : group) {
                terms.addAll(item.keywords());
                text.append(item.summary()).append(' ');
            }
            String title = terms.isEmpty() ? "片段 " + (i+1) : terms.iterator().next();
            fallback.add(new VideoChapter(i,group.getFirst().start(),group.getLast().end(),title + "（自动分段）",
                    clip(text.toString().strip(),600),List.of(),terms.stream().limit(6).toList()));
        }
        return List.copyOf(fallback);
    }

    private <T> T validated(long task,long generation,String step,String instruction,String text,
                            Function<JsonNode,T> validate) throws Exception {
        for (int i = 0; i < 2; i++) {
            try {
                var node = chat.ask(task,generation,step + (i == 0 ? "" : "-repair"),instruction,text,List.of());
                return validate.apply(node);
            } catch (IllegalArgumentException | TranscriptionClient.Rejected invalid) {
                // The repair has a separate checkpoint so a schema-invalid response cannot replay forever.
            }
        }
        return null;
    }

    private List<VideoChapter> decode(JsonNode node,List<Summary> batches,int target) {
        var parts = node.path("chapters");
        if (!parts.isArray() || parts.size()!=target) throw new IllegalArgumentException();
        var result = new ArrayList<VideoChapter>();
        int next = 0;
        for (var part : parts) {
            var first = part.path("firstBatch");
            var last = part.path("lastBatch");
            if (!first.isIntegralNumber() || !first.canConvertToInt() || !last.isIntegralNumber() || !last.canConvertToInt()
                    || first.asInt()!=next || last.asInt()<next || last.asInt()>=batches.size()) throw new IllegalArgumentException();
            result.add(new VideoChapter(result.size(),batches.get(next).start(),batches.get(last.asInt()).end(),
                    field(part,"title",80),field(part,"summary",600),List.of(),keywords(part)));
            next = last.asInt() + 1;
        }
        if (next!=batches.size()) throw new IllegalArgumentException();
        return List.copyOf(result);
    }

    private static String field(JsonNode node,String name,int max) {
        var value = node.path(name);
        if (!value.isTextual() || value.asText().isBlank() || value.asText().length()>max) throw new IllegalArgumentException();
        return value.asText().strip();
    }

    private static List<String> keywords(JsonNode n) {
        var values = n.path("keywords");
        if (!values.isArray() || values.size()<3 || values.size()>6) throw new IllegalArgumentException();
        var terms = new LinkedHashSet<String>();
        for (var value : values) {
            if (!value.isTextual() || value.asText().isBlank() || value.asText().length()>80) throw new IllegalArgumentException();
            terms.add(value.asText().strip());
        }
        if (terms.size()<3) throw new IllegalArgumentException();
        return List.copyOf(terms);
    }

    private static String clip(String value,int max) {
        if (value.length() <= max) return value;
        int end = max > 0 && Character.isHighSurrogate(value.charAt(max - 1)) ? max - 1 : max;
        return value.substring(0, end);
    }
}
