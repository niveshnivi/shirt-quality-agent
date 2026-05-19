package com.quality.agent.handler;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyResponseEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quality.agent.service.AuditService;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.bedrockagent.BedrockAgentClient;
import software.amazon.awssdk.services.bedrockagent.model.StartIngestionJobRequest;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.*;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

import java.time.Instant;
import java.time.YearMonth;
import java.util.HashMap;
import java.util.Map;

/**
 * Human Feedback Processor.
 *
 * When a human reviewer submits their judgment:
 * 1. Updates the decision record in DynamoDB
 * 2. Logs to audit trail
 * 3. Creates a new KB example from the feedback
 * 4. Triggers KB sync if threshold reached
 */
public class FeedbackHandler implements RequestHandler<APIGatewayProxyRequestEvent, APIGatewayProxyResponseEvent> {

    private final DynamoDbClient dynamoDb;
    private final S3Client s3;
    private final BedrockAgentClient bedrockAgentClient;
    private final AuditService auditService;
    private final ObjectMapper objectMapper;

    private final String decisionsTable;
    private final String auditTable;
    private final String kbBucket;
    private final String kbId;
    private final String kbDataSourceId;

    public FeedbackHandler() {
        this.dynamoDb = DynamoDbClient.create();
        this.s3 = S3Client.create();
        this.bedrockAgentClient = BedrockAgentClient.create();
        this.objectMapper = new ObjectMapper();

        this.decisionsTable = System.getenv("DECISIONS_TABLE");
        this.auditTable = System.getenv("AUDIT_TRAIL_TABLE");
        this.kbBucket = System.getenv("KB_BUCKET");
        this.kbId = System.getenv("KB_ID");
        this.kbDataSourceId = System.getenv("KB_DATA_SOURCE_ID");

        this.auditService = new AuditService(dynamoDb, auditTable);
    }

    @Override
    public APIGatewayProxyResponseEvent handleRequest(APIGatewayProxyRequestEvent event, Context context) {
        try {
            Map<String, Object> body = objectMapper.readValue(event.getBody(), Map.class);

            String decisionId = (String) body.get("decision_id");
            String humanVerdict = (String) body.get("human_verdict");
            int humanScore = (int) body.getOrDefault("human_score", 0);
            String humanNotes = (String) body.getOrDefault("human_notes", "");
            String reviewerName = (String) body.getOrDefault("reviewer_name", "Unknown");

            // 1. Get existing decision
            GetItemResponse existingItem = dynamoDb.getItem(GetItemRequest.builder()
                    .tableName(decisionsTable)
                    .key(Map.of("decision_id", AttributeValue.fromS(decisionId)))
                    .build());

            if (!existingItem.hasItem()) {
                return response(404, Map.of("error", "Decision not found: " + decisionId));
            }

            Map<String, AttributeValue> decision = existingItem.item();
            String agentVerdict = decision.get("verdict").s();
            String imageUri = decision.get("image_uri").s();
            boolean agentOverridden = !agentVerdict.equals(humanVerdict);

            // 2. Update decision with human review
            dynamoDb.updateItem(UpdateItemRequest.builder()
                    .tableName(decisionsTable)
                    .key(Map.of("decision_id", AttributeValue.fromS(decisionId)))
                    .updateExpression("SET human_reviewed = :rev, human_verdict = :hv, " +
                            "human_score = :hs, human_notes = :hn, reviewer_name = :rn, " +
                            "reviewed_at = :ra, agent_overridden = :ao")
                    .expressionAttributeValues(Map.of(
                            ":rev", AttributeValue.fromS("true"),
                            ":hv", AttributeValue.fromS(humanVerdict),
                            ":hs", AttributeValue.fromN(String.valueOf(humanScore)),
                            ":hn", AttributeValue.fromS(humanNotes),
                            ":rn", AttributeValue.fromS(reviewerName),
                            ":ra", AttributeValue.fromS(Instant.now().toString()),
                            ":ao", AttributeValue.fromBool(agentOverridden)
                    ))
                    .build());

            // 3. Log to audit trail
            auditService.logHumanReviewCompleted(imageUri, decisionId,
                    reviewerName, humanVerdict, agentOverridden);

            // 4. Create KB example
            String exampleKey = createKbExample(decision, humanVerdict, humanScore, humanNotes, reviewerName, agentOverridden);
            auditService.logKbExampleCreated(imageUri, decisionId, exampleKey);

            // 5. Trigger KB sync if enough examples accumulated
            boolean syncTriggered = checkAndTriggerSync();

            return response(200, Map.of(
                "decision_id", decisionId,
                "agent_overridden", agentOverridden,
                "kb_example_created", true,
                "kb_sync_triggered", syncTriggered
            ));

        } catch (Exception e) {
            context.getLogger().log("Error processing feedback: " + e.getMessage());
            return response(500, Map.of("error", e.getMessage()));
        }
    }

    private String createKbExample(Map<String, AttributeValue> decision, String humanVerdict,
                                    int humanScore, String humanNotes, String reviewer, boolean overridden) {
        String imageUri = decision.get("image_uri").s();
        String agentVerdict = decision.get("verdict").s();
        String agentReasoning = decision.containsKey("reasoning") ? decision.get("reasoning").s() : "";
        String confidence = decision.containsKey("confidence") ? decision.get("confidence").n() : "0";

        StringBuilder doc = new StringBuilder();
        doc.append("# Human-Reviewed Quality Assessment\n\n");
        doc.append("## Image: ").append(imageUri).append("\n\n");
        doc.append("## Final Verdict: ").append(humanVerdict).append(" (Score: ").append(humanScore).append("/100)\n\n");

        if (overridden) {
            doc.append("## CORRECTION — Agent Was Wrong\n");
            doc.append("- Agent said: ").append(agentVerdict).append(" (confidence: ").append(confidence).append("%)\n");
            doc.append("- Human corrected to: ").append(humanVerdict).append("\n");
            doc.append("- Agent reasoning: ").append(agentReasoning).append("\n");
            doc.append("- Human correction notes: ").append(humanNotes).append("\n\n");
            doc.append("**Lesson:** For similar images, the correct judgment is ").append(humanVerdict).append(". ");
            doc.append(humanNotes).append("\n");
        } else {
            doc.append("## Agent Confirmed Correct\n");
            doc.append("- Agent verdict: ").append(agentVerdict).append(" (confidence: ").append(confidence).append("%)\n");
            doc.append("- Human confirmed: ").append(humanVerdict).append("\n");
            doc.append("- Additional notes: ").append(humanNotes).append("\n");
        }

        doc.append("\n## Metadata\n");
        doc.append("- Reviewer: ").append(reviewer).append("\n");
        doc.append("- Date: ").append(Instant.now().toString()).append("\n");

        String key = String.format("feedback-examples/%s/%s.md",
                YearMonth.now().toString(), decision.get("decision_id").s());

        s3.putObject(
                PutObjectRequest.builder()
                        .bucket(kbBucket)
                        .key(key)
                        .contentType("text/markdown")
                        .build(),
                RequestBody.fromString(doc.toString()));

        return key;
    }

    private boolean checkAndTriggerSync() {
        if (kbId == null || kbId.isBlank() || kbDataSourceId == null || kbDataSourceId.isBlank()) {
            return false;
        }

        try {
            bedrockAgentClient.startIngestionJob(StartIngestionJobRequest.builder()
                    .knowledgeBaseId(kbId)
                    .dataSourceId(kbDataSourceId)
                    .build());
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private APIGatewayProxyResponseEvent response(int statusCode, Map<String, Object> body) {
        var resp = new APIGatewayProxyResponseEvent();
        resp.setStatusCode(statusCode);
        resp.setHeaders(Map.of("Content-Type", "application/json"));
        try {
            resp.setBody(objectMapper.writeValueAsString(body));
        } catch (Exception e) {
            resp.setBody("{\"error\": \"serialization failed\"}");
        }
        return resp;
    }
}
