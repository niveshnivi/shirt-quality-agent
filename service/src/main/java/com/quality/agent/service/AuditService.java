package com.quality.agent.service;

import com.quality.agent.model.AuditEvent;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;

import java.util.HashMap;
import java.util.Map;

/**
 * Writes immutable audit events to the audit trail table.
 * Every significant state change gets logged here — agent evaluations,
 * human reviews, overrides, KB syncs. This is append-only; no updates or deletes.
 */
public class AuditService {

    private final DynamoDbClient dynamoDb;
    private final String tableName;

    public AuditService(DynamoDbClient dynamoDb, String tableName) {
        this.dynamoDb = dynamoDb;
        this.tableName = tableName;
    }

    public void logEvent(AuditEvent event) {
        Map<String, AttributeValue> item = new HashMap<>();
        item.put("image_uri", AttributeValue.fromS(event.imageUri()));
        item.put("timestamp", AttributeValue.fromS(event.timestamp()));
        item.put("decision_id", AttributeValue.fromS(event.decisionId()));
        item.put("event_type", AttributeValue.fromS(event.eventType()));
        item.put("actor", AttributeValue.fromS(event.actor()));

        if (event.details() != null && !event.details().isEmpty()) {
            Map<String, AttributeValue> detailsMap = new HashMap<>();
            event.details().forEach((k, v) -> detailsMap.put(k, AttributeValue.fromS(v)));
            item.put("details", AttributeValue.fromM(detailsMap));
        }

        dynamoDb.putItem(PutItemRequest.builder()
                .tableName(tableName)
                .item(item)
                .build());
    }

    public void logImageSubmitted(String imageUri, String decisionId, String submittedBy) {
        logEvent(AuditEvent.create(imageUri, decisionId,
                AuditEvent.EventType.IMAGE_SUBMITTED, submittedBy,
                Map.of("source", "api")));
    }

    public void logAgentEvaluationStarted(String imageUri, String decisionId) {
        logEvent(AuditEvent.create(imageUri, decisionId,
                AuditEvent.EventType.AGENT_EVALUATION_STARTED, "bedrock-agent",
                Map.of()));
    }

    public void logAgentEvaluationCompleted(String imageUri, String decisionId,
                                             String verdict, int score, int confidence) {
        logEvent(AuditEvent.create(imageUri, decisionId,
                AuditEvent.EventType.AGENT_EVALUATION_COMPLETED, "bedrock-agent",
                Map.of("verdict", verdict,
                       "score", String.valueOf(score),
                       "confidence", String.valueOf(confidence))));
    }

    public void logRoutedToReview(String imageUri, String decisionId, String reason) {
        logEvent(AuditEvent.create(imageUri, decisionId,
                AuditEvent.EventType.ROUTED_TO_HUMAN_REVIEW, "system",
                Map.of("reason", reason)));
    }

    public void logHumanReviewCompleted(String imageUri, String decisionId,
                                         String reviewer, String humanVerdict, boolean overrideAgent) {
        var eventType = overrideAgent
                ? AuditEvent.EventType.HUMAN_OVERRIDE
                : AuditEvent.EventType.HUMAN_REVIEW_COMPLETED;

        logEvent(AuditEvent.create(imageUri, decisionId,
                eventType, reviewer,
                Map.of("human_verdict", humanVerdict,
                       "agent_overridden", String.valueOf(overrideAgent))));
    }

    public void logKbExampleCreated(String imageUri, String decisionId, String exampleKey) {
        logEvent(AuditEvent.create(imageUri, decisionId,
                AuditEvent.EventType.KB_EXAMPLE_CREATED, "system",
                Map.of("s3_key", exampleKey)));
    }
}
