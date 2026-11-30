package com.videotrace.parse;

public record TimelineSource(VideoContext.Source type, String id, Integer frameIndex) {}
