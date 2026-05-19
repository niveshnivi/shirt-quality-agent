package com.quality.agent.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.quality.agent.model.QualityDecision;
import com.quality.agent.model.QualityIssue;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.*;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.SendMessageRequest;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public class DecisionService {

    private final DynamoDbClient dynamoDb;
    private final SqsClient sqs;
    private final ObjectMapper objectMapper;
    private final String tableName;
    private final String reviewQueueUrl;

    public DecisionService(DynamoDbClient dynamoDb, SqsClient sqs,
                           String tableName, String reviewQueueUrl) {
        this.dynamoDb = dynamoDb;
        this.sqs = sqs;
        this.objectMapper = new ObjectMapper();
        this.tableName = tableName;
        this.reviewQueueUrl = reviewQueueUrl;
    }

    public QualityDecision storeDecision(String imageUri, String verdict, int score,
                                          int confidence, List<QualityIssue> issues, String reasoning) {
        var decision = QualityDecision.create(imageUri, verdict, score, confidence, issues, reasoning);

        Map<String, AttributeValue> item = new HashMap<>();
        item.put("decision_id", AttributeValue.fromS(decision.decisionId()));
        item.put("image_uri", AttributeValue.fromS(decision.imageUri()));
        item.put("verdict", AttributeValue.fromS(decision.verdict()));
        item.put("score", AttributeValue.fromN(String.valueOf(decision.score())));
        item.put("confidence", AttributeValue.fromN(String.valueOf(decision.confidence())));
        item.put("reasoning", AttributeValue.fromS(decision.reasoning()));
        item.put("created_at", AttributeValue.fromS(decision.createdAt().toString()));
        item.put("human_reviewed", AttributeValue.fromS("false"));

        try {
            String issuesJson = objectMapper.writeValueAsString(issues);
            item.put("issues", AttributeValue.fromS(issuesJson));
        } catch (Exception e) {
            item.put("issues", AttributeValue.fromS("[]"));
        }

        dynamoDb.putItem(PutItemRequest.builder()
                .tableName(tableName)
                .item(item)
                .build());

        return decision;
    }

    public void routeToReview(QualityDecision decision, String reason) {
        if (reviewQueueUrl == null || reviewQueueUrl.isBlank()) return;

        try {
            String messageBody = objectMapper.writeValueAsString(Map.of(
                "decision_id", decision.decisionId(),
                "image_uri", decision.imageUri(),
                "verdict", decision.verdict(),
                "confidence", decision.confidence(),
                "reasoning", decision.reasoning(),
                "reason_for_review", reason
            ));

            sqs.sendMessage(SendMessageRequest.builder()
                    .queueUrl(reviewQueueUrl)
                    .messageBody(messageBody)
                    .messageGroupId("quality-reviews")
                    .build());
        } catch (Exception e) {
            throw new RuntimeException("Failed to route to review queue", e);
        }
    }

    public boolean shouldRouteToReview(int confidence) {
        if (confidence < 70) return true;
        if (confidence < 90) return Math.random() < 0.20; // 20% sample
        return Math.random() < 0.05; // 5% spot-check
    }
}
