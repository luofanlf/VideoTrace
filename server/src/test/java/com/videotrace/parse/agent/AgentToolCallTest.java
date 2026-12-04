package com.videotrace.parse.agent;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class AgentToolCallTest {
    private static AgentToolCall call(Map<String, Object> args) {
        return new AgentToolCall(7, 3, "问题", args);
    }

    @Test void argumentsAreCopiedAndReadOnly() {
        var args = new java.util.LinkedHashMap<String, Object>();
        args.put("query", "收入");
        var call = call(args);
        args.put("query", "改动");
        assertEquals("收入", call.args().get("query"));
        assertThrows(UnsupportedOperationException.class, () -> call.args().put("topK", 8));
        assertEquals(7, call.withArgs(Map.of("topK", 8)).taskId());
        assertEquals("问题", call.withArgs(Map.of("topK", 8)).question());
    }

    @Test void stringArgumentIsTrimmedAndRequired() {
        assertEquals("第三季度", call(Map.of("query", "  第三季度  ")).stringArg("query"));
        assertThrows(IllegalArgumentException.class, () -> call(Map.of()).stringArg("query"));
        assertThrows(IllegalArgumentException.class, () -> call(Map.of("query", "  ")).stringArg("query"));
        assertThrows(IllegalArgumentException.class, () -> call(Map.of("query", 42)).stringArg("query"));
    }

    @Test void integerArgumentChecksTypeAndRange() {
        assertEquals(6, call(Map.of("topK", 6)).intArg("topK", 8, 1, 8));
        assertEquals(8, call(Map.of()).intArg("topK", 8, 1, 8));
        assertThrows(IllegalArgumentException.class, () -> call(Map.of("topK", 6.5)).intArg("topK", 8, 1, 8));
        assertThrows(IllegalArgumentException.class, () -> call(Map.of("topK", 9)).intArg("topK", 8, 1, 8));
        assertThrows(IllegalArgumentException.class, () -> call(Map.of("topK", "8")).intArg("topK", 8, 1, 8));
    }

    @Test void doubleArgumentChecksFiniteAndRange() {
        assertEquals(2820.0, call(Map.of("startSeconds", 2820)).doubleArg("startSeconds", 0, 0, 90_000));
        assertEquals(0.0, call(Map.of()).doubleArg("startSeconds", 0, 0, 90_000));
        assertThrows(IllegalArgumentException.class,
                () -> call(Map.of("startSeconds", Double.NaN)).doubleArg("startSeconds", 0, 0, 90_000));
        assertThrows(IllegalArgumentException.class,
                () -> call(Map.of("startSeconds", -1)).doubleArg("startSeconds", 0, 0, 90_000));
    }

    @Test void requiredArgumentsCannotBeOmitted() {
        assertEquals(3, call(Map.of("chapterIndex", 3)).requiredIntArg("chapterIndex", 0, 9));
        assertEquals(12.5, call(Map.of("startSeconds", 12.5)).requiredDoubleArg("startSeconds", 0, 100));
        assertThrows(IllegalArgumentException.class, () -> call(Map.of()).requiredIntArg("chapterIndex", 0, 9));
        assertThrows(IllegalArgumentException.class, () -> call(Map.of()).requiredDoubleArg("startSeconds", 0, 100));
    }

    @Test void optionalStringAndArrayListArgumentsAreValidated() {
        assertEquals("all", call(Map.of("scope", " all ")).optionalStringArg("scope"));
        assertNull(call(Map.of()).optionalStringArg("scope"));
        assertEquals(List.of("ASR", "FRAME"), call(Map.of("sources", List.of("ASR", " FRAME "))).stringListArg("sources"));
        assertEquals(List.of(1, 2), call(Map.of("chapters", List.of(1, 2))).intListArg("chapters"));
        assertEquals(List.of(), call(Map.of()).stringListArg("sources"));
        assertThrows(IllegalArgumentException.class, () -> call(Map.of("sources", "ASR")).stringListArg("sources"));
        assertThrows(IllegalArgumentException.class,
                () -> call(Map.of("chapters", List.of(1.5))).intListArg("chapters"));
        assertThrows(IllegalArgumentException.class,
                () -> call(Map.of("sources", List.of("ASR", 1))).stringListArg("sources"));
    }
}
