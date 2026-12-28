package com.pulseweaver.collect;

public record ParsedEntry(String url, String title, String content, String author, Long publishedAt, String category) {}
