package com.quality.agent.handler;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import com.amazonaws.services.lambda.runtime.events.DynamodbEvent;
import com.amazonaws.services.lambda.runtime.events.DynamodbEvent.DynamodbStreamRecord;
import com.quality.agent.service.AuditService;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.bedrockagent.BedrockAgentClient;
import software.amazon.awssdk.services.bedrockagent.model.StartIngestionJobRequest;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

import java.time.Instant;
import java.time.YearMonth;
import java.util.Map;

/**
 * Triggered by DynamoDB Streams on the decisions table.
 * When a decision transitions to APPROVED or REJECTED state,
 * this handler creates a KB feedback example and triggers reindexing.
 */
public class StreamEnrichmentHandler implements RequestHandler<DynamodbEvent, Void> {

    private final S3Client s3;
    private final BedrockAgentClient bedrockAgent;
    private final AuditService auditService;

    private final String kbBucket;
    private final String kbId;
    private final String kbDataSourceId;

    public StreamEnrichmentHandler() {
        this.s3 = S3Client.create();
        this.bedrockAgent = BedrockAgentClient.create();

        this.kbBucket = System.getenv("KB_BUCKET");
        this.kbId = System.getenv("KB_ID");
        this.kbDataSourceId = System.getenv("KB_DATA_SOURCE_ID");

        String auditTable = System.getenv("AUDIT_TRAIL_TABLE");
        if (auditTable != null) {
            this.auditService = new AuditService(DynamoDbClient.create(), auditTable);
        } else {
            this.auditService = null;
        }
    }

    @Override
    public Void handleRequest(DynamodbEvent event, Context context) {
        boolean kbChanged = false;

        for (DynamodbStreamRecord record : event.getRecords()) {
            if (!"MODIFY".equals(record.getEventName())) continue;

            var newImage = record.getDynamodb().getNewImage();
            var oldImage = record.getDynamodb().getOldImage();

            if (newImage == null) continue;

            String newStatus = getStringValue(newImage, "review_status");
            String oldStatus = oldImage != null ? getStringValue(oldImage, "review_status") : null;

            if (newStatus == null) continue;
            if (newStatus.equals(oldStatus)) continue;

            boolean isReviewAction = newStatus.equals("APPROVED") || newStatus.equals("REJECTED");
            boolean isUndo = newStatus.equals("MANUAL_REVIEW") && oldStatus != null;

            if (isReviewAction) {
                String kbKey = createKbExample(newImage, context);
                if (kbKey != null) {
                    kbChanged = true;
                    context.getLogger().log("KB example created: " + kbKey);
                }
            }

            if (isUndo) {
                context.getLogger().log("Decision undone: " + getStringValue(newImage, "decision_id")
                        + " from " + oldStatus + " back to MANUAL_REVIEW");
            }
        }

        if (kbChanged) {
            triggerKbSync(context);
        }

        return null;
    }

    private String createKbExample(Map<String, com.amazonaws.services.lambda.runtime.events.models.dynamodb.AttributeValue> image, Context context) {
        if (kbBucket == null || kbBucket.isBlank()) return null;

        String decisionId = getStringValue(image, "decision_id");
        String imageUri = getStringValue(image, "image_uri");
        String agentVerdict = getStringValue(image, "verdict");
        String humanVerdict = getStringValue(image, "human_verdict");
        String reviewerName = getStringValue(image, "reviewer_name");
        String notes = getStringValue(image, "review_notes");
        String agentReasoning = getStringValue(image, "reasoning");
        String confidence = getNumberValue(image, "confidence");
        String score = getNumberValue(image, "score");
        String humanScore = getNumberValue(image, "human_score");
        String reviewStatus = getStringValue(image, "review_status");
        boolean overridden = getBoolValue(image, "agent_overridden");

        StringBuilder doc = new StringBuilder();
        doc.append("# Human-Reviewed Quality Assessment\n\n");
        doc.append("## Image\n").append(imageUri != null ? imageUri : "unknown").append("\n\n");
        doc.append("## Final Verdict: ").append(humanVerdict != null ? humanVerdict : agentVerdict);
        if (humanScore != null) doc.append(" (Human Score: ").append(humanScore).append("/100)");
        doc.append("\n\n");

        doc.append("## Review Status: ").append(reviewStatus).append("\n\n");

        if (overridden) {
            doc.append("## AGENT CORRECTION — Human Overrode Agent\n\n");
            doc.append("| Aspect | Agent | Human |\n|---|---|---|\n");
            doc.append("| Verdict | ").append(agentVerdict).append(" | ").append(humanVerdict).append(" |\n");
            doc.append("| Score | ").append(score != null ? score : "N/A").append(" | ").append(humanScore != null ? humanScore : "N/A").append(" |\n");
            doc.append("| Confidence | ").append(confidence != null ? confidence : "N/A").append("% | — |\n\n");
            doc.append("### Why the Agent Was Wrong\n");
            doc.append(notes != null ? notes : "No notes provided").append("\n\n");
            doc.append("### Agent's Original Reasoning (Incorrect)\n");
            doc.append(agentReasoning != null ? agentReasoning : "N/A").append("\n\n");
            doc.append("### Learning Point\n");
            doc.append("For images similar to ").append(imageUri != null ? imageUri : "this one");
            doc.append(", the correct verdict is **").append(humanVerdict).append("**. ");
            doc.append(notes != null ? notes : "").append("\n");
        } else {
            doc.append("## Agent Confirmed Correct\n\n");
            doc.append("The human reviewer confirmed the agent's assessment.\n\n");
            doc.append("- Agent verdict: ").append(agentVerdict).append(" (score: ").append(score != null ? score : "N/A");
            doc.append(", confidence: ").append(confidence != null ? confidence : "N/A").append("%)\n");
            doc.append("- Confirmed by: ").append(reviewerName != null ? reviewerName : "Unknown").append("\n");
            if (notes != null && !notes.isBlank()) {
                doc.append("- Additional context: ").append(notes).append("\n");
            }
            doc.append("\nThis confirms the agent's reasoning was sound for this type of image.\n");
        }

        doc.append("\n## Metadata\n");
        doc.append("- Decision ID: ").append(decisionId).append("\n");
        doc.append("- Reviewer: ").append(reviewerName != null ? reviewerName : "Unknown").append("\n");
        doc.append("- Review Date: ").append(Instant.now().toString()).append("\n");
        doc.append("- Agent Overridden: ").append(overridden).append("\n");

        String key = String.format("feedback-examples/%s/%s.md", YearMonth.now().toString(), decisionId);

        try {
            s3.putObject(
                    PutObjectRequest.builder()
                            .bucket(kbBucket)
                            .key(key)
                            .contentType("text/markdown")
                            .build(),
                    RequestBody.fromString(doc.toString()));

            if (auditService != null && imageUri != null && decisionId != null) {
                auditService.logKbExampleCreated(imageUri, decisionId, key);
            }

            return key;
        } catch (Exception e) {
            context.getLogger().log("Failed to create KB example: " + e.getMessage());
            return null;
        }
    }

    private void triggerKbSync(Context context) {
        if (kbId == null || kbId.isBlank() || kbDataSourceId == null || kbDataSourceId.isBlank()) return;

        try {
            bedrockAgent.startIngestionJob(StartIngestionJobRequest.builder()
                    .knowledgeBaseId(kbId)
                    .dataSourceId(kbDataSourceId)
                    .build());
            context.getLogger().log("KB sync triggered successfully");
        } catch (Exception e) {
            context.getLogger().log("KB sync failed: " + e.getMessage());
        }
    }

    private String getStringValue(Map<String, com.amazonaws.services.lambda.runtime.events.models.dynamodb.AttributeValue> image, String key) {
        var val = image.get(key);
        return val != null ? val.getS() : null;
    }

    private String getNumberValue(Map<String, com.amazonaws.services.lambda.runtime.events.models.dynamodb.AttributeValue> image, String key) {
        var val = image.get(key);
        return val != null ? val.getN() : null;
    }

    private boolean getBoolValue(Map<String, com.amazonaws.services.lambda.runtime.events.models.dynamodb.AttributeValue> image, String key) {
        var val = image.get(key);
        return val != null && val.getBOOL() != null && val.getBOOL();
    }
}
