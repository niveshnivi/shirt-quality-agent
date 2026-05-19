import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { StdioServerTransport } from "@modelcontextprotocol/sdk/server/stdio.js";
import {
  BedrockAgentRuntimeClient,
  InvokeAgentCommand,
} from "@aws-sdk/client-bedrock-agent-runtime";
import {
  DynamoDBClient,
  ScanCommand,
  GetItemCommand,
} from "@aws-sdk/client-dynamodb";
import { z } from "zod";

const AGENT_ID = process.env.SHIRT_QUALITY_AGENT_ID || "";
const AGENT_ALIAS_ID = process.env.SHIRT_QUALITY_AGENT_ALIAS_ID || "";
const DECISIONS_TABLE = process.env.DECISIONS_TABLE || "shirt-quality-decisions";
const AUDIT_TABLE = process.env.AUDIT_TABLE || "shirt-quality-audit-trail";
const AWS_REGION = process.env.AWS_REGION || "us-west-2";

const bedrockAgent = new BedrockAgentRuntimeClient({ region: AWS_REGION });
const dynamodb = new DynamoDBClient({ region: AWS_REGION });

const server = new McpServer({
  name: "shirt-quality-agent",
  version: "1.0.0",
});

// ═══════════════════════════════════════════════════════════════════════════
// TOOL: evaluate_shirt_quality
// The main tool — send an S3 URI and get a quality assessment back.
// ═══════════════════════════════════════════════════════════════════════════
server.tool(
  "evaluate_shirt_quality",
  "Evaluate the quality of a graphic design t-shirt image. Pass an S3 URI and receive a structured quality assessment (PASS/FAIL, score, issues, reasoning).",
  {
    s3_uri: z.string().describe("S3 URI of the shirt image (e.g., s3://bucket/image.png)"),
  },
  async ({ s3_uri }) => {
    const sessionId = crypto.randomUUID();

    const inputText = `Evaluate the quality of the graphic design t-shirt image at ${s3_uri}. Fetch the image, analyze it against our quality standards from the knowledge base, and provide a structured assessment with verdict (PASS/FAIL), score (0-100), confidence (0-100), identified issues, and reasoning. Store the decision and route to human review if confidence is below 70%.`;

    try {
      const command = new InvokeAgentCommand({
        agentId: AGENT_ID,
        agentAliasId: AGENT_ALIAS_ID,
        sessionId,
        inputText,
      });

      const response = await bedrockAgent.send(command);

      let responseText = "";
      if (response.completion) {
        for await (const chunk of response.completion) {
          if (chunk.chunk?.bytes) {
            responseText += new TextDecoder().decode(chunk.chunk.bytes);
          }
        }
      }

      return {
        content: [{ type: "text" as const, text: responseText || "No response from agent" }],
      };
    } catch (error: any) {
      return {
        content: [{ type: "text" as const, text: `Error: ${error.message}` }],
        isError: true,
      };
    }
  }
);

// ═══════════════════════════════════════════════════════════════════════════
// TOOL: submit_human_feedback
// Submit a human reviewer's judgment on an agent decision.
// ═══════════════════════════════════════════════════════════════════════════
server.tool(
  "submit_human_feedback",
  "Submit human review feedback on a quality decision. This updates the decision, logs to audit trail, and creates a KB example for continuous improvement.",
  {
    decision_id: z.string().describe("The decision ID to review"),
    human_verdict: z.enum(["PASS", "FAIL"]).describe("Human's final verdict"),
    human_score: z.number().min(0).max(100).describe("Human's quality score (0-100)"),
    human_notes: z.string().describe("Explanation of the judgment, especially if overriding the agent"),
    reviewer_name: z.string().describe("Name of the human reviewer"),
  },
  async ({ decision_id, human_verdict, human_score, human_notes, reviewer_name }) => {
    // In production, this would call the feedback API endpoint.
    // For the MCP server, we call the Lambda directly or via API Gateway.
    const apiUrl = process.env.SHIRT_QUALITY_API_URL || "http://localhost:3000";

    try {
      const response = await fetch(`${apiUrl}/v1/feedback`, {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          "x-api-key": process.env.SHIRT_QUALITY_API_KEY || "",
        },
        body: JSON.stringify({
          decision_id,
          human_verdict,
          human_score,
          human_notes,
          reviewer_name,
        }),
      });

      const result = await response.json();
      return {
        content: [{ type: "text" as const, text: JSON.stringify(result, null, 2) }],
      };
    } catch (error: any) {
      return {
        content: [{ type: "text" as const, text: `Error: ${error.message}` }],
        isError: true,
      };
    }
  }
);

// ═══════════════════════════════════════════════════════════════════════════
// TOOL: list_pending_reviews
// List decisions waiting for human review.
// ═══════════════════════════════════════════════════════════════════════════
server.tool(
  "list_pending_reviews",
  "List quality decisions that are pending human review.",
  {
    limit: z.number().min(1).max(50).default(10).describe("Max number of results"),
  },
  async ({ limit }) => {
    try {
      const command = new ScanCommand({
        TableName: DECISIONS_TABLE,
        FilterExpression: "human_reviewed = :reviewed",
        ExpressionAttributeValues: { ":reviewed": { S: "false" } },
        Limit: limit,
      });

      const result = await dynamodb.send(command);

      const decisions = (result.Items || []).map((item) => ({
        decision_id: item.decision_id?.S,
        image_uri: item.image_uri?.S,
        verdict: item.verdict?.S,
        score: item.score?.N,
        confidence: item.confidence?.N,
        created_at: item.created_at?.S,
      }));

      return {
        content: [{
          type: "text" as const,
          text: `Found ${decisions.length} pending reviews:\n\n${JSON.stringify(decisions, null, 2)}`,
        }],
      };
    } catch (error: any) {
      return {
        content: [{ type: "text" as const, text: `Error: ${error.message}` }],
        isError: true,
      };
    }
  }
);

// ═══════════════════════════════════════════════════════════════════════════
// TOOL: get_audit_trail
// Get the full audit trail for an image.
// ═══════════════════════════════════════════════════════════════════════════
server.tool(
  "get_audit_trail",
  "Get the complete audit trail of all actions taken on an image — from submission through evaluation, review, and KB updates.",
  {
    image_uri: z.string().describe("S3 URI of the image to get audit trail for"),
  },
  async ({ image_uri }) => {
    try {
      const command = new ScanCommand({
        TableName: AUDIT_TABLE,
        FilterExpression: "image_uri = :uri",
        ExpressionAttributeValues: { ":uri": { S: image_uri } },
      });

      const result = await dynamodb.send(command);

      const events = (result.Items || [])
        .map((item) => ({
          timestamp: item.timestamp?.S,
          event_type: item.event_type?.S,
          actor: item.actor?.S,
          decision_id: item.decision_id?.S,
          details: item.details?.M,
        }))
        .sort((a, b) => (a.timestamp || "").localeCompare(b.timestamp || ""));

      return {
        content: [{
          type: "text" as const,
          text: `Audit trail for ${image_uri} (${events.length} events):\n\n${JSON.stringify(events, null, 2)}`,
        }],
      };
    } catch (error: any) {
      return {
        content: [{ type: "text" as const, text: `Error: ${error.message}` }],
        isError: true,
      };
    }
  }
);

// Start the MCP server
async function main() {
  const transport = new StdioServerTransport();
  await server.connect(transport);
}

main().catch(console.error);
