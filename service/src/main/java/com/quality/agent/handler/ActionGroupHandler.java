package com.quality.agent.handler;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quality.agent.model.QualityDecision;
import com.quality.agent.model.QualityIssue;
import com.quality.agent.service.AuditService;
import com.quality.agent.service.DecisionService;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.sqs.SqsClient;

import java.util.*;

public class ActionGroupHandler implements RequestHandler<Map<String, Object>, Map<String, Object>> {

    private final S3Client s3;
    private final DecisionService decisionService;
    private final AuditService auditService;
    private final ObjectMapper objectMapper;

    public ActionGroupHandler() {
        var dynamoDb = DynamoDbClient.create();
        var sqs = SqsClient.create();
        this.s3 = S3Client.create();
        this.objectMapper = new ObjectMapper();

        String decisionsTable = System.getenv("DECISIONS_TABLE");
        String auditTable = System.getenv("AUDIT_TRAIL_TABLE");
        String reviewQueueUrl = System.getenv("REVIEW_QUEUE_URL");

        this.decisionService = new DecisionService(dynamoDb, sqs, decisionsTable, reviewQueueUrl);
        this.auditService = new AuditService(dynamoDb, auditTable);
    }

    @Override
    public Map<String, Object> handleRequest(Map<String, Object> event, Context context) {
        String apiPath = Objects.toString(event.get("apiPath"), "/unknown");
        String httpMethod = Objects.toString(event.get("httpMethod"), "POST");
        String actionGroup = Objects.toString(event.get("actionGroup"), "unknown");

        Map<String, String> params = extractParameters(event);
        context.getLogger().log("Action: " + apiPath + " params: " + params);

        try {
            String result = switch (apiPath) {
                case "/fetchImage" -> handleFetchImage(params);
                case "/storeDecision" -> handleStoreDecision(params);
                case "/routeToReview" -> handleRouteToReview(params);
                case "/getImageMetadata" -> handleGetImageMetadata(params);
                default -> "{\"error\": \"Unknown apiPath: " + apiPath + "\"}";
            };

            return buildResponse(actionGroup, apiPath, httpMethod, result);
        } catch (Exception e) {
            context.getLogger().log("Error: " + e.getMessage());
            return buildResponse(actionGroup, apiPath, httpMethod, "{\"error\": \"" + e.getMessage() + "\"}");
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, String> extractParameters(Map<String, Object> event) {
        Map<String, String> params = new HashMap<>();

        // Extract from top-level parameters array (if present)
        Object paramObj = event.get("parameters");
        if (paramObj instanceof List) {
            for (Object item : (List<?>) paramObj) {
                if (item instanceof Map) {
                    Map<String, Object> p = (Map<String, Object>) item;
                    String name = Objects.toString(p.get("name"), "");
                    String value = Objects.toString(p.get("value"), "");
                    if (!name.isEmpty()) params.put(name, value);
                }
            }
        }

        // Extract from requestBody (OpenAPI schema format)
        Object requestBody = event.get("requestBody");
        if (requestBody instanceof Map) {
            Map<String, Object> rb = (Map<String, Object>) requestBody;
            Object content = rb.get("content");
            if (content instanceof Map) {
                Map<String, Object> contentMap = (Map<String, Object>) content;
                Object jsonContent = contentMap.get("application/json");
                if (jsonContent instanceof Map) {
                    Map<String, Object> jsonMap = (Map<String, Object>) jsonContent;
                    Object properties = jsonMap.get("properties");
                    if (properties instanceof List) {
                        for (Object prop : (List<?>) properties) {
                            if (prop instanceof Map) {
                                Map<String, Object> p = (Map<String, Object>) prop;
                                String name = Objects.toString(p.get("name"), "");
                                String value = Objects.toString(p.get("value"), "");
                                if (!name.isEmpty()) params.put(name, value);
                            }
                        }
                    }
                }
            }
        }

        return params;
    }

    private String handleFetchImage(Map<String, String> params) throws Exception {
        String s3Uri = params.getOrDefault("image_uri", params.get("s3_uri"));
        String[] parsed = parseS3Uri(s3Uri);

        ResponseInputStream<GetObjectResponse> response = s3.getObject(GetObjectRequest.builder()
                .bucket(parsed[0]).key(parsed[1]).build());
        byte[] imageBytes = response.readAllBytes();
        String base64 = Base64.getEncoder().encodeToString(imageBytes);

        return objectMapper.writeValueAsString(Map.of(
            "image_base64", base64,
            "content_type", response.response().contentType(),
            "size_bytes", response.response().contentLength(),
            "s3_uri", s3Uri
        ));
    }

    private String handleStoreDecision(Map<String, String> params) throws Exception {
        String imageUri = params.getOrDefault("image_uri", "");
        String verdict = params.getOrDefault("verdict", "UNKNOWN");
        int score = Integer.parseInt(params.getOrDefault("score", "0"));
        int confidence = Integer.parseInt(params.getOrDefault("confidence", "0"));
        String reasoning = params.getOrDefault("reasoning", "");

        List<QualityIssue> issues = List.of();
        QualityDecision decision = decisionService.storeDecision(
                imageUri, verdict, score, confidence, issues, reasoning);

        auditService.logAgentEvaluationCompleted(imageUri, decision.decisionId(), verdict, score, confidence);

        boolean routedToReview = false;
        if (decisionService.shouldRouteToReview(confidence)) {
            String reason = confidence < 70 ? "Low confidence" : "Random sample for quality assurance";
            decisionService.routeToReview(decision, reason);
            auditService.logRoutedToReview(imageUri, decision.decisionId(), reason);
            routedToReview = true;
        }

        return objectMapper.writeValueAsString(Map.of(
            "decision_id", decision.decisionId(),
            "stored", true,
            "routed_to_review", routedToReview
        ));
    }

    private String handleRouteToReview(Map<String, String> params) throws Exception {
        String decisionId = params.getOrDefault("decision_id", "");
        String imageUri = params.getOrDefault("image_uri", "");
        String reason = params.getOrDefault("reason", "Agent requested review");

        var decision = QualityDecision.create(imageUri,
                params.getOrDefault("verdict", "UNKNOWN"),
                Integer.parseInt(params.getOrDefault("score", "0")),
                Integer.parseInt(params.getOrDefault("confidence", "0")),
                List.of(), params.getOrDefault("reasoning", ""));

        decisionService.routeToReview(decision, reason);
        auditService.logRoutedToReview(imageUri, decisionId, reason);

        return objectMapper.writeValueAsString(Map.of(
            "queued", true,
            "decision_id", decisionId
        ));
    }

    private String handleGetImageMetadata(Map<String, String> params) throws Exception {
        String s3Uri = params.getOrDefault("image_uri", params.get("s3_uri"));
        String[] parsed = parseS3Uri(s3Uri);

        HeadObjectResponse response = s3.headObject(HeadObjectRequest.builder()
                .bucket(parsed[0]).key(parsed[1]).build());

        return objectMapper.writeValueAsString(Map.of(
            "content_type", response.contentType(),
            "size_bytes", response.contentLength(),
            "last_modified", response.lastModified().toString()
        ));
    }

    private String[] parseS3Uri(String uri) {
        String path = uri.replace("s3://", "");
        int idx = path.indexOf('/');
        return new String[]{path.substring(0, idx), path.substring(idx + 1)};
    }

    private Map<String, Object> buildResponse(String actionGroup, String apiPath, String httpMethod, String body) {
        Map<String, Object> response = new HashMap<>();
        response.put("messageVersion", "1.0");

        Map<String, Object> responseContent = new HashMap<>();
        responseContent.put("actionGroup", actionGroup);
        responseContent.put("apiPath", apiPath);
        responseContent.put("httpMethod", httpMethod);

        Map<String, Object> responseBody = new HashMap<>();
        Map<String, Object> textBody = new HashMap<>();
        textBody.put("body", body);
        responseBody.put("application/json", textBody);

        Map<String, Object> functionResponse = new HashMap<>();
        functionResponse.put("responseBody", responseBody);

        responseContent.put("functionResponse", functionResponse);
        response.put("response", responseContent);

        return response;
    }
}
