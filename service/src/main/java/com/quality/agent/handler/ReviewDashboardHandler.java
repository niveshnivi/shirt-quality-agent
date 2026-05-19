package com.quality.agent.handler;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.quality.agent.service.AuditService;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.*;

import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Serves the Review Dashboard API via Lambda Function URL.
 * Routes: GET /decisions, POST /decisions/review, POST /decisions/undo, GET /decisions/stats
 *
 * State changes to the decisions table trigger DynamoDB Streams -> StreamEnrichmentHandler
 * which handles KB enrichment and reindexing asynchronously.
 */
public class ReviewDashboardHandler implements RequestHandler<Map<String, Object>, Map<String, Object>> {

    private final DynamoDbClient dynamoDb;
    private final AuditService auditService;
    private final ObjectMapper objectMapper;
    private final String decisionsTable;

    public ReviewDashboardHandler() {
        this.dynamoDb = DynamoDbClient.create();
        this.objectMapper = new ObjectMapper();
        this.objectMapper.registerModule(new JavaTimeModule());
        this.decisionsTable = System.getenv("DECISIONS_TABLE");

        String auditTable = System.getenv("AUDIT_TRAIL_TABLE");
        this.auditService = auditTable != null ? new AuditService(dynamoDb, auditTable) : null;
    }

    @Override
    public Map<String, Object> handleRequest(Map<String, Object> event, Context context) {
        String httpMethod = extractMethod(event);
        String path = extractPath(event);

        if ("OPTIONS".equalsIgnoreCase(httpMethod)) {
            return corsResponse(200, Map.of("ok", true));
        }

        try {
            return switch (path) {
                case "/decisions" -> handleDecisions(httpMethod, event);
                case "/decisions/review" -> handleReview(event);
                case "/decisions/undo" -> handleUndo(event);
                case "/decisions/stats" -> handleStats();
                default -> corsResponse(404, Map.of("error", "Not found: " + path));
            };
        } catch (Exception e) {
            context.getLogger().log("Error: " + e.getMessage());
            return corsResponse(500, Map.of("error", e.getMessage()));
        }
    }

    private Map<String, Object> handleDecisions(String method, Map<String, Object> event) {
        if (!"GET".equalsIgnoreCase(method)) {
            return corsResponse(405, Map.of("error", "Method not allowed"));
        }

        Map<String, String> queryParams = extractQueryParams(event);
        String status = queryParams.getOrDefault("status", "MANUAL_REVIEW");
        int limit = Integer.parseInt(queryParams.getOrDefault("limit", "50"));

        List<Map<String, Object>> decisions;
        if ("ALL".equalsIgnoreCase(status)) {
            decisions = scanAllDecisions(limit);
        } else {
            decisions = scanDecisionsByStatus(status.toUpperCase(), limit);
        }

        return corsResponse(200, Map.of(
            "decisions", decisions,
            "count", decisions.size(),
            "status_filter", status
        ));
    }

    private Map<String, Object> handleReview(Map<String, Object> event) throws Exception {
        Map<String, Object> body = extractBody(event);

        String decisionId = (String) body.get("decision_id");
        String action = (String) body.get("action");
        String reviewerName = (String) body.getOrDefault("reviewer_name", "Anonymous");
        String notes = (String) body.getOrDefault("notes", "");
        Integer humanScore = body.containsKey("human_score") ? ((Number) body.get("human_score")).intValue() : null;

        if (decisionId == null || action == null) {
            return corsResponse(400, Map.of("error", "decision_id and action are required"));
        }

        if (!action.equals("APPROVED") && !action.equals("REJECTED")) {
            return corsResponse(400, Map.of("error", "action must be APPROVED or REJECTED"));
        }

        GetItemResponse existing = dynamoDb.getItem(GetItemRequest.builder()
                .tableName(decisionsTable)
                .key(Map.of("decision_id", AttributeValue.fromS(decisionId)))
                .build());

        if (!existing.hasItem()) {
            return corsResponse(404, Map.of("error", "Decision not found"));
        }

        Map<String, AttributeValue> decision = existing.item();
        String previousStatus = decision.containsKey("review_status")
                ? decision.get("review_status").s()
                : "MANUAL_REVIEW";
        String agentVerdict = decision.get("verdict").s();
        String imageUri = decision.get("image_uri").s();

        String humanVerdict = action.equals("APPROVED") ? agentVerdict : (agentVerdict.equals("PASS") ? "FAIL" : "PASS");
        boolean overridden = action.equals("REJECTED");

        Map<String, AttributeValue> expressionValues = new HashMap<>();
        expressionValues.put(":status", AttributeValue.fromS(action));
        expressionValues.put(":prev", AttributeValue.fromS(previousStatus));
        expressionValues.put(":reviewer", AttributeValue.fromS(reviewerName));
        expressionValues.put(":notes", AttributeValue.fromS(notes));
        expressionValues.put(":reviewed_at", AttributeValue.fromS(Instant.now().toString()));
        expressionValues.put(":human_verdict", AttributeValue.fromS(humanVerdict));
        expressionValues.put(":overridden", AttributeValue.fromBool(overridden));
        expressionValues.put(":reviewed", AttributeValue.fromS("true"));

        String updateExpr = "SET review_status = :status, previous_status = :prev, " +
                "reviewer_name = :reviewer, review_notes = :notes, reviewed_at = :reviewed_at, " +
                "human_verdict = :human_verdict, agent_overridden = :overridden, human_reviewed = :reviewed";

        if (humanScore != null) {
            expressionValues.put(":hscore", AttributeValue.fromN(String.valueOf(humanScore)));
            updateExpr += ", human_score = :hscore";
        }

        dynamoDb.updateItem(UpdateItemRequest.builder()
                .tableName(decisionsTable)
                .key(Map.of("decision_id", AttributeValue.fromS(decisionId)))
                .updateExpression(updateExpr)
                .expressionAttributeValues(expressionValues)
                .build());

        if (auditService != null) {
            auditService.logHumanReviewCompleted(imageUri, decisionId, reviewerName, humanVerdict, overridden);
        }

        return corsResponse(200, Map.of(
            "decision_id", decisionId,
            "new_status", action,
            "human_verdict", humanVerdict,
            "agent_overridden", overridden,
            "message", "Review recorded. KB enrichment will be triggered via DynamoDB Stream."
        ));
    }

    private Map<String, Object> handleUndo(Map<String, Object> event) throws Exception {
        Map<String, Object> body = extractBody(event);
        String decisionId = (String) body.get("decision_id");

        if (decisionId == null) {
            return corsResponse(400, Map.of("error", "decision_id is required"));
        }

        GetItemResponse existing = dynamoDb.getItem(GetItemRequest.builder()
                .tableName(decisionsTable)
                .key(Map.of("decision_id", AttributeValue.fromS(decisionId)))
                .build());

        if (!existing.hasItem()) {
            return corsResponse(404, Map.of("error", "Decision not found"));
        }

        Map<String, AttributeValue> decision = existing.item();
        String currentStatus = decision.containsKey("review_status")
                ? decision.get("review_status").s()
                : "MANUAL_REVIEW";

        if (currentStatus.equals("MANUAL_REVIEW")) {
            return corsResponse(400, Map.of("error", "Already in MANUAL_REVIEW state, nothing to undo"));
        }

        dynamoDb.updateItem(UpdateItemRequest.builder()
                .tableName(decisionsTable)
                .key(Map.of("decision_id", AttributeValue.fromS(decisionId)))
                .updateExpression("SET review_status = :status, previous_status = :prev, " +
                        "undone_at = :undone_at, human_reviewed = :reviewed " +
                        "REMOVE human_verdict, reviewer_name, review_notes, reviewed_at, agent_overridden, human_score")
                .expressionAttributeValues(Map.of(
                        ":status", AttributeValue.fromS("MANUAL_REVIEW"),
                        ":prev", AttributeValue.fromS(currentStatus),
                        ":undone_at", AttributeValue.fromS(Instant.now().toString()),
                        ":reviewed", AttributeValue.fromS("false")
                ))
                .build());

        if (auditService != null) {
            String imageUri = decision.get("image_uri").s();
            auditService.logEvent(com.quality.agent.model.AuditEvent.create(
                    imageUri, decisionId,
                    com.quality.agent.model.AuditEvent.EventType.HUMAN_REVIEW_COMPLETED,
                    "system",
                    Map.of("action", "UNDO", "previous_status", currentStatus)));
        }

        return corsResponse(200, Map.of(
            "decision_id", decisionId,
            "new_status", "MANUAL_REVIEW",
            "undone_from", currentStatus
        ));
    }

    private Map<String, Object> handleStats() {
        int pending = countByStatus("MANUAL_REVIEW");
        int approved = countByStatus("APPROVED");
        int rejected = countByStatus("REJECTED");

        return corsResponse(200, Map.of(
            "pending", pending,
            "approved", approved,
            "rejected", rejected,
            "total", pending + approved + rejected
        ));
    }

    private List<Map<String, Object>> scanDecisionsByStatus(String status, int limit) {
        ScanResponse result = dynamoDb.scan(ScanRequest.builder()
                .tableName(decisionsTable)
                .filterExpression("review_status = :status")
                .expressionAttributeValues(Map.of(":status", AttributeValue.fromS(status)))
                .limit(limit)
                .build());

        return result.items().stream()
                .map(this::itemToMap)
                .sorted(Comparator.comparing((Map<String, Object> m) ->
                        (String) m.getOrDefault("created_at", "")).reversed())
                .collect(Collectors.toList());
    }

    private List<Map<String, Object>> scanAllDecisions(int limit) {
        ScanResponse result = dynamoDb.scan(ScanRequest.builder()
                .tableName(decisionsTable)
                .limit(limit)
                .build());

        return result.items().stream()
                .map(this::itemToMap)
                .sorted(Comparator.comparing((Map<String, Object> m) ->
                        (String) m.getOrDefault("created_at", "")).reversed())
                .collect(Collectors.toList());
    }

    private int countByStatus(String status) {
        ScanResponse result = dynamoDb.scan(ScanRequest.builder()
                .tableName(decisionsTable)
                .filterExpression("review_status = :status")
                .expressionAttributeValues(Map.of(":status", AttributeValue.fromS(status)))
                .select(Select.COUNT)
                .build());
        return result.count();
    }

    private Map<String, Object> itemToMap(Map<String, AttributeValue> item) {
        Map<String, Object> map = new HashMap<>();
        item.forEach((key, value) -> {
            if (value.s() != null) map.put(key, value.s());
            else if (value.n() != null) map.put(key, value.n());
            else if (value.bool() != null) map.put(key, value.bool());
            else if (value.hasM()) {
                Map<String, String> nested = new HashMap<>();
                value.m().forEach((k, v) -> nested.put(k, v.s()));
                map.put(key, nested);
            }
        });
        return map;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> extractBody(Map<String, Object> event) throws Exception {
        Object bodyObj = event.get("body");
        if (bodyObj instanceof String bodyStr) {
            return objectMapper.readValue(bodyStr, Map.class);
        } else if (bodyObj instanceof Map) {
            return (Map<String, Object>) bodyObj;
        }
        return Map.of();
    }

    private String extractMethod(Map<String, Object> event) {
        Object method = event.get("httpMethod");
        if (method != null) return method.toString();
        Object context = event.get("requestContext");
        if (context instanceof Map<?,?> ctx) {
            Object http = ctx.get("http");
            if (http instanceof Map<?,?> httpMap) {
                Object m = httpMap.get("method");
                return m != null ? m.toString() : "GET";
            }
        }
        return "GET";
    }

    private String extractPath(Map<String, Object> event) {
        Object path = event.get("path");
        if (path != null) return path.toString();
        Object rawPath = event.get("rawPath");
        if (rawPath != null) return rawPath.toString();
        Object context = event.get("requestContext");
        if (context instanceof Map<?,?> ctx) {
            Object http = ctx.get("http");
            if (http instanceof Map<?,?> httpMap) {
                Object p = httpMap.get("path");
                return p != null ? p.toString() : "/";
            }
        }
        return "/";
    }

    @SuppressWarnings("unchecked")
    private Map<String, String> extractQueryParams(Map<String, Object> event) {
        Object params = event.get("queryStringParameters");
        if (params instanceof Map) {
            Map<String, String> result = new HashMap<>();
            ((Map<?, ?>) params).forEach((k, v) -> result.put(k.toString(), v != null ? v.toString() : ""));
            return result;
        }
        return Map.of();
    }

    private Map<String, Object> corsResponse(int statusCode, Map<String, Object> body) {
        Map<String, Object> response = new HashMap<>();
        response.put("statusCode", statusCode);
        response.put("headers", Map.of(
                "Content-Type", "application/json",
                "Access-Control-Allow-Origin", "*",
                "Access-Control-Allow-Methods", "GET, POST, OPTIONS",
                "Access-Control-Allow-Headers", "Content-Type, Authorization, x-api-key"
        ));
        try {
            response.put("body", objectMapper.writeValueAsString(body));
        } catch (Exception e) {
            response.put("body", "{\"error\":\"serialization failed\"}");
        }
        return response;
    }
}
