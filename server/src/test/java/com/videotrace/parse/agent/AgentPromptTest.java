package com.videotrace.parse.agent;

import com.videotrace.parse.QaMemory;
import com.videotrace.parse.TaskStore;
import com.videotrace.parse.VideoContext;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class AgentPromptTest {
    private final TaskStore.Task task = new TaskStore.Task(7, "SUCCEEDED", null, null, 3, 0,
            null, null, 1, "timeline", true, null, null);
    private final List<AgentTool> tools = List.of(new Tool("search", "按主题检索"),
            new Tool("read_range", "按时间精读"), new Tool("read_chapter", "读取大纲"));

    @Test void systemPromptListsWhitelistedToolsAndTheJsonContract() {
        String prompt = AgentPrompt.system(tools, 3);
        assertTrue(prompt.contains("search"));
        assertTrue(prompt.contains("read_range"));
        assertTrue(prompt.contains("read_chapter"));
        assertTrue(prompt.contains("action"));
        assertTrue(prompt.contains("final"));
        assertTrue(prompt.contains("citations"));
        assertTrue(prompt.contains("最多 3 轮"));
    }

    @Test void statePromptContainsTheQuestionEvidenceBudgetAndCoverage() {
        var state = AgentState.initial(task, "第三季度收入增长多少？",
                List.of(new QaMemory.Message("USER", "上一轮的问题")), "摘要",
                new AgentBudget(AgentBudget.Limits.defaults()))
                .withEvidence(List.of(new EvidenceRef(7, 10, 20, "收入增长", Set.of(VideoContext.Source.ASR), null)))
                .withCoverage(List.of(new TimeRange(10, 20)));
        String prompt = AgentPrompt.state(state, tools, "第三季度 收入 增长");

        assertTrue(prompt.contains("第三季度收入增长多少"));
        assertTrue(prompt.contains("检索改写参考"));
        assertTrue(prompt.contains("[#7"));
        assertTrue(prompt.contains("剩余轮数"));
        assertTrue(prompt.contains("00:00:10–00:00:20"));
        assertTrue(prompt.length() <= AgentBudget.Limits.defaults().maxContextChars());
    }

    @Test void statePromptStaysWithinTheContextBudgetWithManyRows() {
        var state = AgentState.initial(task, "总结这段视频",
                List.of(), "", new AgentBudget(AgentBudget.Limits.defaults()));
        var rows = java.util.stream.IntStream.range(0, 12)
                .mapToObj(i -> new EvidenceRef(i, i * 10.0, i * 10.0 + 5,
                        "很长的证据文本".repeat(40), Set.of(VideoContext.Source.ASR), null)).toList();
        state = state.withEvidence(rows);
        String prompt = AgentPrompt.state(state, tools);
        assertTrue(prompt.length() <= AgentBudget.Limits.defaults().maxContextChars());
        assertTrue(prompt.contains("总结这段视频"));
    }

    @Test void repairPromptCarriesThePreviousOutputAndTheValidationError() {
        var state = AgentState.initial(task, "问题", List.of(), "", new AgentBudget(AgentBudget.Limits.defaults()));
        String prompt = AgentPrompt.repair(state, tools, "", "{\"bad\":true}", "citations 不一致");
        assertTrue(prompt.contains("上一次输出"));
        assertTrue(prompt.contains("{\"bad\":true}"));
        assertTrue(prompt.contains("citations 不一致"));
    }

    private record Tool(String name, String description) implements AgentTool {
        @Override
        public AgentToolResult execute(AgentToolCall call) {
            return AgentToolResult.empty("");
        }
    }
}
