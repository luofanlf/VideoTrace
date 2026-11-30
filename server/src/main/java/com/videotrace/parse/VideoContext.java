package com.videotrace.parse;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;

/** Evidence from one video, on a common clock. Frame indices address Timeline.frames. */
public record VideoContext(List<Evidence> evidence) {
    public enum Source { FRAME, OCR, ASR }
    public record Evidence(String id, Source source, double startSeconds, double endSeconds,
                           Integer frameIndex, String text) {}
    public record ScreenText(double timeSeconds, String text) {}

    public VideoContext {
        evidence = List.copyOf(evidence);
    }

    static VideoContext from(List<VideoParser.Frame> frames, List<VideoParser.Segment> speech,
                             List<ScreenText> screenText) {
        var items = new ArrayList<Evidence>();
        var textByTime = new HashMap<Double, String>();
        for (var line : screenText) {
            if (textByTime.put(line.timeSeconds(), line.text()) != null)
                throw new IllegalArgumentException("画面文字重复引用了同一帧");
        }
        for (int i = 0; i < frames.size(); i++) {
            double time = frames.get(i).timeSeconds();
            items.add(new Evidence("F" + i, Source.FRAME, time, time, i, null));
            String text = textByTime.remove(time);
            if (text != null && !text.isBlank()) items.add(new Evidence("O" + i, Source.OCR, time, time, i, text));
        }
        if (!textByTime.isEmpty()) throw new IllegalArgumentException("画面文字引用了不存在的帧");
        for (int i = 0; i < speech.size(); i++) {
            var segment = speech.get(i);
            items.add(new Evidence("T" + i, Source.ASR, segment.startSeconds(), segment.endSeconds(), null, segment.text()));
        }
        items.sort(Comparator.comparingDouble(Evidence::startSeconds));
        return new VideoContext(items);
    }
}
