package com.videotrace.parse.agent;

import com.videotrace.parse.QaMemory;
import com.videotrace.parse.TaskStore;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;

/**
 * The state of one question. Every helper returns a new immutable snapshot; the {@link AgentBudget}
 * is the single shared, mutable counter that the orchestrator advances as it spends resources.
 */
public record AgentState(TaskStore.Task task, String question, List<QaMemory.Message> recentHistory,
                         String summary, List<EvidenceRef> evidence, List<TimeRange> coverage,
                         List<String> openQuestions, List<AgentStep> steps, AgentBudget budget) {
    public AgentState {
        Objects.requireNonNull(task, "task");
        question = question == null ? "" : question;
        recentHistory = recentHistory == null ? List.of() : List.copyOf(recentHistory);
        summary = summary == null ? "" : summary;
        evidence = evidence == null ? List.of() : List.copyOf(evidence);
        coverage = coverage == null ? List.of() : List.copyOf(coverage);
        openQuestions = openQuestions == null ? List.of() : List.copyOf(openQuestions);
        steps = steps == null ? List.of() : List.copyOf(steps);
        Objects.requireNonNull(budget, "budget");
    }

    public static AgentState initial(TaskStore.Task task, String question, List<QaMemory.Message> recentHistory,
                                     String summary, AgentBudget budget) {
        return new AgentState(task, question, recentHistory, summary, List.of(), List.of(), List.of(),
                List.of(), budget);
    }

    public AgentState withStep(AgentStep step) {
        var next = new ArrayList<>(steps);
        next.add(Objects.requireNonNull(step, "step"));
        return new AgentState(task, question, recentHistory, summary, evidence, coverage, openQuestions, next, budget);
    }

    public AgentState withSummary(String value) {
        return new AgentState(task, question, recentHistory, value, evidence, coverage, openQuestions, steps, budget);
    }

    public AgentState withOpenQuestions(List<String> questions) {
        return new AgentState(task, question, recentHistory, summary, evidence, coverage, questions, steps, budget);
    }

    /**
     * Adds evidence, keeps one row per sequence number and enforces the row budget. When a later
     * tool returns new rows, retain a few earliest rows from the old ledger, the newest tool's
     * first rows and its last row, then fill by time-stratified sampling. Keeping only the oldest
     * twelve rows would silently discard the rows that answer a later sub-question.
     */
    public AgentState withEvidence(List<EvidenceRef> additions) {
        if (additions == null || additions.isEmpty()) return this;
        int limit = budget.limits().maxEvidenceRows();
        var kept = mergeEvidence(evidence, additions, limit);
        return new AgentState(task, question, recentHistory, summary, kept, coverage, openQuestions, steps, budget);
    }

    private static List<EvidenceRef> mergeEvidence(List<EvidenceRef> old, List<EvidenceRef> additions, int limit) {
        var merged = new LinkedHashMap<Integer, EvidenceRef>();
        for (var ref : old) merged.putIfAbsent(ref.seq(), ref);
        for (var ref : additions) merged.putIfAbsent(ref.seq(), ref);
        var union = merged.values().stream().sorted(Comparator.comparingInt(EvidenceRef::seq)).toList();
        if (union.size() <= limit) return union;

        var oldSorted = old.stream().sorted(Comparator.comparingInt(EvidenceRef::seq)).toList();
        var oldSeqs = new java.util.HashSet<Integer>();
        for (var ref : old) oldSeqs.add(ref.seq());
        var newOnly = new LinkedHashMap<Integer, EvidenceRef>();
        for (var ref : additions) {
            if (!oldSeqs.contains(ref.seq())) newOnly.putIfAbsent(ref.seq(), ref);
        }
        var newSorted = newOnly.values().stream().sorted(Comparator.comparingInt(EvidenceRef::seq)).toList();

        var selected = new LinkedHashSet<Integer>();
        oldSorted.stream().limit(4).forEach(ref -> selected.add(ref.seq()));
        newSorted.stream().limit(3).forEach(ref -> selected.add(ref.seq()));
        if (!newSorted.isEmpty()) selected.add(newSorted.getLast().seq());
        int remaining = limit - selected.size();
        if (remaining > 0) {
            if (remaining == 1) {
                selected.add(union.getLast().seq());
            } else {
                for (int i = 0; i < remaining; i++) {
                    int index = (int) Math.round((double) i * (union.size() - 1) / (remaining - 1));
                    selected.add(union.get(index).seq());
                }
            }
        }
        for (var ref : union) {
            if (selected.size() >= limit) break;
            selected.add(ref.seq());
        }
        return union.stream().filter(ref -> selected.contains(ref.seq())).limit(limit).toList();
    }

    /** Adds coverage intervals and merges overlapping or adjacent ones. */
    public AgentState withCoverage(List<TimeRange> additions) {
        if (additions == null || additions.isEmpty()) return this;
        var all = new ArrayList<TimeRange>(coverage.size() + additions.size());
        all.addAll(coverage);
        all.addAll(additions);
        all.sort(Comparator.comparingDouble(TimeRange::startSeconds));
        var merged = new ArrayList<TimeRange>();
        for (var range : all) {
            if (merged.isEmpty()) {
                merged.add(range);
                continue;
            }
            var last = merged.getLast();
            if (range.startSeconds() <= last.endSeconds()) {
                merged.set(merged.size() - 1, new TimeRange(last.startSeconds(),
                        Math.max(last.endSeconds(), range.endSeconds())));
            } else {
                merged.add(range);
            }
        }
        return new AgentState(task, question, recentHistory, summary, evidence, List.copyOf(merged),
                openQuestions, steps, budget);
    }

    public List<Integer> evidenceSeqs() {
        return evidence.stream().map(EvidenceRef::seq).toList();
    }

    public boolean hasEvidence(int seq) {
        return evidence.stream().anyMatch(ref -> ref.seq() == seq);
    }
}
