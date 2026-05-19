package com.quality.agent.model;

import java.time.Instant;
import java.util.Map;

/**
 * Immutable audit trail event. One row per state change.
 *
 * Partition key: image_uri (all events for one image together)
 * Sort key: timestamp (chronological order)
 */
public record AuditEvent(
    String imageUri,
    String timestamp,
    String decisionId,
    String eventType,
    String actor,
    Map<String, String> details
) {
    public enum EventType {
        IMAGE_SUBMITTED,
        AGENT_EVALUATION_STARTED,
        AGENT_EVALUATION_COMPLETED,
        ROUTED_TO_HUMAN_REVIEW,
        HUMAN_REVIEW_STARTED,
        HUMAN_REVIEW_COMPLETED,
        HUMAN_OVERRIDE,
        KB_EXAMPLE_CREATED,
        KB_SYNC_TRIGGERED
    }

    public static AuditEvent create(String imageUri, String decisionId,
                                     EventType eventType, String actor,
                                     Map<String, String> details) {
        return new AuditEvent(
            imageUri,
            Instant.now().toString(),
            decisionId,
            eventType.name(),
            actor,
            details
        );
    }
}
