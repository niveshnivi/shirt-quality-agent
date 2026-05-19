package com.quality.agent.model;

import java.time.Instant;
import java.util.List;

public record QualityDecision(
    String decisionId,
    String imageUri,
    String verdict,
    int score,
    int confidence,
    List<QualityIssue> issues,
    String reasoning,
    Instant createdAt,
    boolean humanReviewed,
    String humanVerdict,
    String humanNotes,
    String reviewerName
) {
    public static QualityDecision create(String imageUri, String verdict, int score,
                                          int confidence, List<QualityIssue> issues, String reasoning) {
        return new QualityDecision(
            java.util.UUID.randomUUID().toString(),
            imageUri, verdict, score, confidence, issues, reasoning,
            Instant.now(), false, null, null, null
        );
    }
}
