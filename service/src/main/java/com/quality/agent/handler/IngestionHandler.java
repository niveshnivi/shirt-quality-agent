package com.quality.agent.handler;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import com.amazonaws.services.lambda.runtime.events.S3Event;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeClient;
import software.amazon.awssdk.services.bedrockruntime.model.InvokeModelRequest;
import software.amazon.awssdk.services.bedrockruntime.model.InvokeModelResponse;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

import java.util.*;

/**
 * Ingestion Pipeline Handler.
 *
 * Triggered by S3 events when the quality team uploads new documents
 * to the source bucket. Processes them into the KB data bucket:
 *   - Markdown rubric docs → copied directly
 *   - JSON labeled samples → converted to natural language
 *   - Image files → described using Claude Vision
 */
public class IngestionHandler implements RequestHandler<S3Event, Map<String, Object>> {

    private final S3Client s3;
    private final BedrockRuntimeClient bedrockRuntime;
    private final ObjectMapper objectMapper;
    private final String kbBucket;
    private final String modelId;

    public IngestionHandler() {
        this.s3 = S3Client.create();
        this.bedrockRuntime = BedrockRuntimeClient.create();
        this.objectMapper = new ObjectMapper();
        this.kbBucket = System.getenv("KB_BUCKET");
        this.modelId = System.getenv("MODEL_ID");
    }

    @Override
    public Map<String, Object> handleRequest(S3Event event, Context context) {
        List<Map<String, String>> results = new ArrayList<>();

        for (var record : event.getRecords()) {
            String bucket = record.getS3().getBucket().getName();
            String key = record.getS3().getObject().getKey();

            if (key.endsWith("/")) continue;

            try {
                Map<String, String> result = processFile(bucket, key);
                results.add(result);
                context.getLogger().log("Processed: " + key + " → " + result.get("action"));
            } catch (Exception e) {
                context.getLogger().log("Error processing " + key + ": " + e.getMessage());
                results.add(Map.of("key", key, "action", "error", "error", e.getMessage()));
            }
        }

        return Map.of("processed", results.size(), "results", results);
    }

    private Map<String, String> processFile(String sourceBucket, String key) throws Exception {
        if (key.startsWith("rubric/") && key.endsWith(".md")) {
            return processRubric(sourceBucket, key);
        } else if (key.startsWith("labeled-samples/") && key.endsWith(".json")) {
            return processLabeledSample(sourceBucket, key);
        } else if (key.startsWith("labeled-samples/") && isImage(key)) {
            return processImage(sourceBucket, key);
        } else {
            return Map.of("key", key, "action", "skipped");
        }
    }

    private Map<String, String> processRubric(String bucket, String key) throws Exception {
        byte[] content = s3.getObject(GetObjectRequest.builder()
                .bucket(bucket).key(key).build()).readAllBytes();

        String destKey = "rubric/" + key.substring(key.lastIndexOf('/') + 1);
        s3.putObject(PutObjectRequest.builder()
                        .bucket(kbBucket).key(destKey).contentType("text/markdown").build(),
                RequestBody.fromBytes(content));

        return Map.of("key", key, "action", "copied_rubric", "dest", destKey);
    }

    private Map<String, String> processLabeledSample(String bucket, String key) throws Exception {
        byte[] content = s3.getObject(GetObjectRequest.builder()
                .bucket(bucket).key(key).build()).readAllBytes();

        JsonNode sample = objectMapper.readTree(content);
        String markdown = convertSampleToMarkdown(sample);

        String sampleId = sample.has("sample_id") ? sample.get("sample_id").asText() : "unknown";
        String destKey = "examples/" + sampleId + ".md";

        s3.putObject(PutObjectRequest.builder()
                        .bucket(kbBucket).key(destKey).contentType("text/markdown").build(),
                RequestBody.fromString(markdown));

        return Map.of("key", key, "action", "processed_sample", "dest", destKey);
    }

    private Map<String, String> processImage(String bucket, String key) throws Exception {
        byte[] imageBytes = s3.getObject(GetObjectRequest.builder()
                .bucket(bucket).key(key).build()).readAllBytes();

        String base64 = Base64.getEncoder().encodeToString(imageBytes);
        String mediaType = key.endsWith(".png") ? "image/png" : "image/jpeg";

        String description = describeImageWithClaude(base64, mediaType);

        String filename = key.substring(key.lastIndexOf('/') + 1);
        String destKey = "image-descriptions/" + filename + ".md";

        s3.putObject(PutObjectRequest.builder()
                        .bucket(kbBucket).key(destKey).contentType("text/markdown").build(),
                RequestBody.fromString(description));

        return Map.of("key", key, "action", "described_image", "dest", destKey);
    }

    private String describeImageWithClaude(String base64, String mediaType) throws Exception {
        String requestBody = objectMapper.writeValueAsString(Map.of(
            "anthropic_version", "bedrock-2023-05-31",
            "max_tokens", 1024,
            "messages", List.of(Map.of(
                "role", "user",
                "content", List.of(
                    Map.of("type", "image", "source", Map.of(
                        "type", "base64", "media_type", mediaType, "data", base64)),
                    Map.of("type", "text", "text",
                        "Describe this t-shirt graphic design for a quality assessment database. " +
                        "Include: design style, colors, placement, fabric color, visible quality issues, " +
                        "and overall impression. Be specific and technical.")
                )
            ))
        ));

        InvokeModelResponse response = bedrockRuntime.invokeModel(InvokeModelRequest.builder()
                .modelId(modelId)
                .body(SdkBytes.fromUtf8String(requestBody))
                .build());

        JsonNode result = objectMapper.readTree(response.body().asUtf8String());
        return result.get("content").get(0).get("text").asText();
    }

    private String convertSampleToMarkdown(JsonNode sample) {
        StringBuilder md = new StringBuilder();
        String sampleId = sample.path("sample_id").asText("Unknown");
        String verdict = sample.path("verdict").asText("UNKNOWN");
        int score = sample.path("score").asInt(0);

        md.append("# Quality Assessment Example: ").append(sampleId).append("\n\n");
        md.append("## Verdict: ").append(verdict).append(" (Score: ").append(score).append("/100)\n\n");
        md.append("## Description\n").append(sample.path("description").asText("")).append("\n\n");
        md.append("## Assessment\n");

        JsonNode assessment = sample.path("assessment");
        assessment.fields().forEachRemaining(entry -> {
            JsonNode details = entry.getValue();
            md.append("- **").append(entry.getKey()).append("** (score: ")
              .append(details.path("score").asInt(0)).append("): ")
              .append(details.path("notes").asText("")).append("\n");
        });

        if (sample.has("failure_categories")) {
            md.append("\n## Critical Failures\n");
            sample.get("failure_categories").forEach(cat ->
                md.append("- ").append(cat.asText()).append("\n"));
        }

        String notes = sample.path("reviewer_notes").asText("");
        if (!notes.isEmpty()) {
            md.append("\n## Reviewer Notes\n").append(notes).append("\n");
        }

        return md.toString();
    }

    private boolean isImage(String key) {
        String lower = key.toLowerCase();
        return lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".webp");
    }
}
