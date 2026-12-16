package com.videotrace.parse;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** Evidence from one video, on a common clock. Frame indices address Timeline.frames. */
public record VideoContext(List<Evidence> evidence) {
    public enum Source { FRAME, ASR }
    public record Evidence(String id, Source source, double startSeconds, double endSeconds,
                           Integer frameIndex, String text) {}

    public VideoContext {
        evidence = List.copyOf(evidence);
    }

    static VideoContext from(List<VideoParser.Frame> frames, List<VideoParser.Segment> speech) {
        var items = new ArrayList<Evidence>();
        for (int i = 0; i < frames.size(); i++) {
            double time = frames.get(i).timeSeconds();
            items.add(new Evidence("F" + i, Source.FRAME, time, time, i, null));
        }
        for (int i = 0; i < speech.size(); i++) {
            var segment = speech.get(i);
            items.add(new Evidence("T" + i, Source.ASR, segment.startSeconds(), segment.endSeconds(), null, segment.text()));
        }
        items.sort(Comparator.comparingDouble(Evidence::startSeconds));
        return new VideoContext(items);
    }
}
