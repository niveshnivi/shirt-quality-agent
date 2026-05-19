package com.quality.agent.model;

public record QualityIssue(
    String category,
    String severity,
    String detail
) {}
