package com.videotrace.parse;

import java.util.List;

public record VideoReport(String summary, List<Section> sections) {
    public record Section(double startSeconds, double endSeconds, String text, String evidenceId) {}
}
