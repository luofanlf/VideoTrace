package com.videotrace.parse;

import java.util.List;

public record VideoChapter(int index, double startSeconds, double endSeconds, String title,
                           String summary, List<VideoReport.Section> sections, List<String> keywords) {
    public VideoChapter {
        keywords = keywords == null ? List.of() : List.copyOf(keywords);
        sections = List.copyOf(sections);
    }
    public VideoChapter(int index, double startSeconds, double endSeconds, String title,
                        String summary, List<VideoReport.Section> sections) {
        this(index,startSeconds,endSeconds,title,summary,sections,List.of());
    }
}
