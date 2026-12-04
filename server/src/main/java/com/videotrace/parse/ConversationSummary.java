package com.videotrace.parse;

import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
class ConversationSummary {
    private static final int BUDGET = 500;
    private static final Pattern TURN = Pattern.compile("^第([0-9]+)轮 ");
    private static final Pattern CITATION = Pattern.compile("\\[#?[0-9]+]");
    private final ConversationStore store;

    ConversationSummary(ConversationStore store) { this.store = store; }

    static boolean due(int completed, int cursor) {
        return completed > 6 && completed - 2 - cursor >= 3;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public void refresh(TaskStore.Task task, long id) {
        var current = store.lockForSummary(task,id);
        if (current == null || !store.publishedForSummary(task)) return;
        int last = store.lastVideoTurn(id);
        if (!due(last,current.summaryThroughTurn())) return;
        int through = last - 2;
        var turns = store.excerpts(id,through,current.topicStartTurn() == null ? 1 : current.topicStartTurn());
        String summary = extract(turns);
        if (!summary.isEmpty()) store.saveSummary(task,id,current.summaryThroughTurn(),through,summary);
    }

    static String extract(List<ConversationStore.Turn> turns) {
        if (turns.isEmpty()) return "";
        int perTurn = (BUDGET + 1) / turns.size() - 1;
        return turns.stream().map(turn -> {
            String label = "第" + turn.number() + "轮 问 ";
            String question = clean(turn.question());
            String answer = clean(turn.answer());
            int available = perTurn - label.length() - " 答 ".length();
            int questionLimit = Math.min(question.length(),Math.max(available / 2,available - answer.length()));
            return label + clip(question,questionLimit) + " 答 " + clip(answer,available - questionLimit);
        }).collect(Collectors.joining("\n"));
    }

    static String forTopic(String summary, int firstTurn, boolean earliest) {
        if (summary == null || summary.isBlank()) return "";
        return summary.lines().filter(line -> {
            var prefix = TURN.matcher(line);
            if (!prefix.find()) return false;
            int turn = Integer.parseInt(prefix.group(1));
            return earliest ? turn == 1 : turn >= firstTurn;
        }).collect(Collectors.joining("\n"));
    }

    private static String clean(String s) {
        return CITATION.matcher(s).replaceAll("").replaceAll("\\s+"," ").strip();
    }

    private static String clip(String s, int limit) {
        if (s.length() <= limit) return s;
        if (limit < 2) return "";
        int end = limit - 1;
        if (Character.isHighSurrogate(s.charAt(end - 1))) end--;
        return s.substring(0,end) + "…";
    }
}
