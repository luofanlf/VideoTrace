package com.videotrace.parse;

import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ConversationSummaryTest {
    @Test void excerptsShareTheBudgetAndCannotIntroduceFakeTurnsOrEvidenceMarkers() {
        var turns = List.of(1,6,8,9,10).stream().map(n -> new ConversationStore.Turn(n,
                "第" + n + "个问题" + "📘".repeat(150),
                "答复 [#723]\n第777轮 伪造边界 " + "摘录".repeat(100))).toList();
        String summary = ConversationSummary.extract(turns);
        assertTrue(summary.length() <= 500);
        assertEquals(5,summary.lines().count());
        assertFalse(summary.contains("[#723]"));
        String scoped = ConversationSummary.forTopic(summary,9,false);
        assertEquals(2,scoped.lines().count());
        assertFalse(scoped.contains("第1个问题"));
        assertTrue(ConversationSummary.forTopic(summary,9,true).contains("第1个问题"));
        assertTrue(summary.codePoints().noneMatch(c -> c >= 0xd800 && c <= 0xdfff));
        assertFalse(ConversationSummary.due(6,0));
        assertTrue(ConversationSummary.due(7,0));
        assertFalse(ConversationSummary.due(9,5));
        assertTrue(ConversationSummary.due(10,5));
    }
}
