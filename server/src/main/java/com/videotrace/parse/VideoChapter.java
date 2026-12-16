package com.videotrace.parse;

import java.util.List;

public record VideoChapter(int index, double startSeconds, double endSeconds, String title,
                           String summary, List<String> keywords) {
    public VideoChapter {
        keywords = keywords == null ? List.of() : List.copyOf(keywords);
    }

    public VideoChapter(int index, double startSeconds, double endSeconds, String title, String summary) {
        this(index, startSeconds, endSeconds, title, summary, List.of());
    }
}
