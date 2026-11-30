package com.videotrace.parse;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.HashSet;
import java.util.List;
import org.apache.rocketmq.client.Validators;
import org.junit.jupiter.api.Test;

class ParseQueueVersionTest {
    @Test void legalVersionNamesUseDistinctBrokerRoutes() throws Exception {
        var topics = new HashSet<String>();
        var groups = new HashSet<String>();
        for (String version : List.of("scene.v1", "scene-v1", "scene_v1", "SCENE.V1", "a".repeat(55))) {
            String topic = ParseQueue.versionedName("VideoTraceParse", version);
            String group = ParseQueue.versionedName("VideoTraceParseWorkers", version);
            Validators.checkTopic(topic);
            Validators.checkGroup(group);
            assertTrue(topics.add(topic));
            assertTrue(groups.add(group));
        }
    }

    @Test void wrongVersionMessageLeavesTaskForItsOwningWorker() throws Exception {
        var store = mock(TaskStore.class);
        var worker = mock(ParseWorker.class);
        var queue = new ParseQueue(store, worker, "127.0.0.1:29876", "testTopic", "testGroup", 1,
                new DeepSeekSettings("mock", "", java.net.URI.create("https://api.deepseek.com"), "v2", 120, 12, 0.4, 2));
        when(store.work(5)).thenReturn(new TaskStore.Work("abc", "v1", "videos/abc", "QUEUED", 0));
        when(store.work(6)).thenReturn(new TaskStore.Work("abc", "v2", "videos/abc", "QUEUED", 0));
        try {
            queue.consume(5);
            queue.consume(6);
            verify(worker).execute(6);
            verifyNoMoreInteractions(worker);
        } finally {
            queue.stop();
        }
    }

    @Test void differentWindowPlansCannotReplayEachOthersStoredCheckpoints() {
        var base = java.net.URI.create("https://api.deepseek.com");
        var normal = new DeepSeekSettings("deepseek", "", base, "", 120, 12, 0.4, 2);
        var threeSeconds = new DeepSeekSettings("deepseek", "", base, "", 3, 12, 0.4, 2);
        var oneFrame = new DeepSeekSettings("deepseek", "", base, "", 3, 1, 0.4, 2);
        assertEquals("ds-scene-v1-chap3", normal.version());
        assertNotEquals(normal.version(), threeSeconds.version());
        assertNotEquals(threeSeconds.version(), oneFrame.version());
    }
}
