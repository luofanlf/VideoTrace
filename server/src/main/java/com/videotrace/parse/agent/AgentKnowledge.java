package com.videotrace.parse.agent;

import com.videotrace.parse.TimelineEntry;
import com.videotrace.parse.VideoChapter;
import java.util.List;

/**
 * Read-only access to the current task and parse generation. Kept as a port so the agent package
 * does not depend on the parse package internals and unit tests can use a small fake.
 */
public interface AgentKnowledge {
    /** Hybrid search over timeline rows, optionally restricted to up to two 0-based chapters. */
    List<TimelineEntry> search(long taskId, long generation, String query, List<Integer> chapters, int topK);

    /** Chronological rows in a time range; the adapter samples down to maxRows. */
    List<TimelineEntry> readRange(long taskId, long generation, double startSeconds, double endSeconds, int maxRows);

    List<AgentFrame> readFrames(long taskId, long generation, List<Integer> seqs);

    List<VideoChapter> outline(long taskId);

    VideoChapter chapter(long taskId, int index);

    double durationSeconds(long taskId, long generation);
}
