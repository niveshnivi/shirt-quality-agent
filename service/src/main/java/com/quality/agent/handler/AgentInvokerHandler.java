package com.quality.agent.handler;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyResponseEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quality.agent.service.AuditService;
import software.amazon.awssdk.http.nio.netty.NettyNioAsyncHttpClient;
import software.amazon.awssdk.services.bedrockagentruntime.BedrockAgentRuntimeAsyncClient;
import software.amazon.awssdk.services.bedrockagentruntime.model.*;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

/**
 * API Gateway -> This Lambda -> Bedrock Agent -> Response
 *
 * Receives HTTP requests from API Gateway (or MCP server),
 * invokes the Bedrock Agent with the user's query,
 * and returns the agent's response.
 */
public class AgentInvokerHandler implements RequestHandler<APIGatewayProxyRequestEvent, APIGatewayProxyResponseEvent> {

    private final BedrockAgentRuntimeAsyncClient bedrockAgent;
    private final AuditService auditService;
    private final ObjectMapper objectMapper;
    private final String agentId;
    private final String agentAliasId;

    public AgentInvokerHandler() {
        this.bedrockAgent = BedrockAgentRuntimeAsyncClient.builder()
                .httpClient(NettyNioAsyncHttpClient.builder()
                        .readTimeout(Duration.ofMinutes(2))
                        .writeTimeout(Duration.ofSeconds(30))
                        .connectionTimeout(Duration.ofSeconds(10))
                        .build())
                .build();
        this.objectMapper = new ObjectMapper();
        this.agentId = System.getenv("AGENT_ID");
        this.agentAliasId = System.getenv("AGENT_ALIAS_ID");

        var dynamoDb = DynamoDbClient.create();
        String auditTable = System.getenv("AUDIT_TRAIL_TABLE");
        this.auditService = auditTable != null ? new AuditService(dynamoDb, auditTable) : null;
    }

    @Override
    public APIGatewayProxyResponseEvent handleRequest(APIGatewayProxyRequestEvent event, Context context) {
        try {
            Map<String, Object> body = objectMapper.readValue(event.getBody(), Map.class);
            String imageUri = (String) body.get("image_uri");

            if (imageUri == null || imageUri.isBlank()) {
                return response(400, Map.of("error", "image_uri is required"));
            }

            String sessionId = UUID.randomUUID().toString();
            String decisionId = UUID.randomUUID().toString();

            if (auditService != null) {
                auditService.logImageSubmitted(imageUri, decisionId, "api-caller");
                auditService.logAgentEvaluationStarted(imageUri, decisionId);
            }

            String inputText = String.format(
                "Evaluate the quality of the graphic design t-shirt image at %s. " +
                "Fetch the image, analyze it against our quality standards from the knowledge base, " +
                "and provide a structured assessment with verdict (PASS/FAIL), score (0-100), " +
                "confidence (0-100), identified issues, and reasoning. " +
                "Store the decision and route to human review if confidence is below 70%%.",
                imageUri
            );

            StringBuilder responseText = new StringBuilder();

            InvokeAgentResponseHandler responseHandler = InvokeAgentResponseHandler.builder()
                    .onResponse(resp -> {})
                    .subscriber(InvokeAgentResponseHandler.Visitor.builder()
                            .onChunk(chunk -> {
                                if (chunk.bytes() != null) {
                                    responseText.append(chunk.bytes().asUtf8String());
                                }
                            })
                            .build())
                    .build();

            CompletableFuture<Void> future = bedrockAgent.invokeAgent(
                    InvokeAgentRequest.builder()
                            .agentId(agentId)
                            .agentAliasId(agentAliasId)
                            .sessionId(sessionId)
                            .inputText(inputText)
                            .build(),
                    responseHandler);

            future.join();

            Map<String, Object> result = new HashMap<>();
            result.put("decision_id", decisionId);
            result.put("image_uri", imageUri);
            result.put("session_id", sessionId);
            result.put("agent_response", responseText.toString());

            return response(200, result);

        } catch (Exception e) {
            context.getLogger().log("Error invoking agent: " + e.getMessage());
            return response(500, Map.of("error", e.getMessage()));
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
