package com.videotrace.parse.agent;

import com.videotrace.parse.agent.tools.ReadChapterTool;
import com.videotrace.parse.agent.tools.ReadFramesTool;
import com.videotrace.parse.agent.tools.ReadRangeTool;
import com.videotrace.parse.agent.tools.SearchTool;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AgentWiringTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withBean(AgentKnowledge.class, () -> mock(AgentKnowledge.class))
            .withBean(AgentSettings.class, () -> new AgentSettings(true, 3, 3, 2, 20))
            .withUserConfiguration(SearchTool.class, ReadRangeTool.class, ReadChapterTool.class,
                    ReadFramesTool.class, AgentToolRegistry.class);

    @Test void springCollectsTheThreeReadOnlyToolsInStableNameOrder() {
        runner.run(context -> {
            assertNull(context.getStartupFailure(), () -> "context failed: " + context.getStartupFailure());
            var registry = context.getBean(AgentToolRegistry.class);
            assertEquals(List.of("read_chapter", "read_frames", "read_range", "search"), registry.names());
            assertNotNull(context.getBean(SearchTool.class));
            assertNotNull(context.getBean(ReadRangeTool.class));
            assertNotNull(context.getBean(ReadChapterTool.class));
            assertNotNull(context.getBean(ReadFramesTool.class));
        });
    }

    @Test void disablingFramesRemovesReadFramesFromTheWhitelist() {
        new ApplicationContextRunner()
                .withBean(AgentKnowledge.class, () -> mock(AgentKnowledge.class))
                .withBean(AgentSettings.class, () -> new AgentSettings(true, 3, 3, 2, 20, false))
                .withUserConfiguration(SearchTool.class, ReadRangeTool.class, ReadChapterTool.class,
                        ReadFramesTool.class, AgentToolRegistry.class)
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertEquals(List.of("read_chapter", "read_range", "search"),
                            context.getBean(AgentToolRegistry.class).names());
                });
    }
}
