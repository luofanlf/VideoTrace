package com.videotrace.parse;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;

class ParseWorkerTest {
    private final TaskStore store = mock(TaskStore.class);
    private final RedissonClient redis = mock(RedissonClient.class);
    private final VideoParser parser = mock(VideoParser.class);
    private final TranscriptionClient asr = mock(TranscriptionClient.class);
    private final ParseWorker worker = new ParseWorker(store, redis, parser, asr, new ObjectMapper(),
            mock(DeepSeekSettings.class), mock(DeepSeekAsr.class), mock(DeepSeekOcr.class), mock(DeepSeekReports.class),
            mock(OutlineGenerator.class), new IndexSettings("http://localhost/v1", "", "test", 3, 32,
                    "http://localhost", "", "test", 1.2f, 0.75f, 0.4, ""));
    private final RLock lock = mock(RLock.class);

    private TaskStore.Work state(String status) {
        return new TaskStore.Work("abc", "scene-v1-mock", "videos/abc", status, 0);
    }

    @Test void rechecksCompletionAfterObtainingLock() throws Exception {
        when(store.work(3)).thenReturn(state("RUNNING"), state("SUCCEEDED"));
        when(redis.getLock(anyString())).thenReturn(lock);
        when(lock.tryLock()).thenReturn(true);
        when(lock.isHeldByCurrentThread()).thenReturn(true);
        worker.execute(3);
        assertEquals(1L, worker.skippedTerminal());
        verifyNoInteractions(parser, asr);
        verify(store, never()).begin(anyLong());
        verify(lock).unlock();
    }

    @Test void losesCommitRaceAndDiscardsOnlyItsFrames() throws Exception {
        when(store.work(3)).thenReturn(state("RUNNING"));
        when(redis.getLock(anyString())).thenReturn(lock);
        when(lock.tryLock()).thenReturn(true);
        when(lock.isHeldByCurrentThread()).thenReturn(true);
        when(store.begin(3)).thenReturn(2L);
        var timeline = new VideoParser.Timeline(1.5, false, List.of(), List.of(), "无音轨");
        when(parser.parse(eq(3L), eq(2L), eq("videos/abc"), any())).thenReturn(timeline);
        when(store.succeed(eq(3L), eq(2L), anyString())).thenReturn(false);
        worker.execute(3);
        verify(parser).discard(timeline);
        verify(store, never()).fail(anyLong(), anyLong(), anyString());
    }
}
