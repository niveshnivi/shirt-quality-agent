# Shirt Quality Agent

Production-grade AI agent that evaluates graphic design t-shirt print quality. Built end-to-end on AWS Bedrock with a closed feedback loop: every human review automatically enriches the knowledge base so the agent improves with use.

The agent looks at a shirt image, retrieves relevant rubric chunks and labeled examples from a vector knowledge base, reasons about defects against a 6-dimension scoring model, and produces a verdict (`PASS` / `CONDITIONAL` / `FAIL`) with a confidence score. Low-confidence decisions land in a state-based human review queue; reviewer judgments flow back into the knowledge base via DynamoDB Streams.

## What's in here

| Path | Purpose |
|------|---------|
| `infra/` | AWS CDK (TypeScript). Storage stack, agent stack, Bedrock stack. |
| `service/` | Java 21 Lambda handlers: action group, agent invoker, ingestion, feedback, review dashboard, stream enrichment. |
| `knowledge-base/` | 14 labeled samples (5 PASS / 3 CONDITIONAL / 6 FAIL) with a 7-layer annotation schema, plus the quality rubric. |
| `mcp-server/` | TypeScript MCP server exposing the agent as tools (`evaluate_shirt_quality`, `list_pending_reviews`, `submit_human_feedback`, `get_audit_trail`). |
| `web-ui/` | Self-contained documentation site explaining the full architecture. Open `web-ui/index.html`. |
| `review-ui/` | Self-contained Human Review Dashboard. Approve / Reject / Undo with reviewer notes. |
| `agent-instructions.md` | The Bedrock Agent's system prompt. |

## Architecture at a glance

```
                ┌─────────────────────┐
upload ───────► │ Source S3 Bucket    │
                └──────────┬──────────┘
                           │ EventBridge
                           ▼
                ┌─────────────────────┐
                │ IngestionHandler λ  │  (Java)
                │  rubric/  → copy    │
                │  *.json  → markdown │
                │  *.png   → Vision   │
                └──────────┬──────────┘
                           ▼
                ┌─────────────────────┐
                │ KB Data S3 Bucket   │
                └──────────┬──────────┘
                           │ StartIngestionJob
                           ▼
                ┌─────────────────────┐
                │ Bedrock KB          │
                │  Titan v2 embed     │
                │  → AOSS knn_vector  │
                └──────────┬──────────┘
                           │
                           ▼
   client ──► API Gateway ──► AgentInvoker λ ──► Bedrock Agent (Claude Opus)
                                                      │
                                                      ├─► Retrieve (KB)
                                                      └─► ActionGroup λ
                                                             │
                                                             ▼
                                                   DynamoDB (decisions)
                                                             │
                                                             │ Streams (MODIFY)
                                                             ▼
                                              StreamEnrichmentHandler λ
                                                             │
                                                             ▼
                                            new feedback markdown → KB bucket
                                                             │
                                                             ▼
                                              StartIngestionJob → reindex
```

## Tech stack

- **AWS Bedrock** (Agents, Knowledge Bases, Claude Opus 4.6, Titan Embeddings v2)
- **OpenSearch Serverless** (`knn_vector`, 1024-dim, cosine similarity)
- **DynamoDB** with Streams for the feedback loop
- **AWS CDK** (TypeScript) for infrastructure-as-code
- **Java 21** (AWS SDK v2) for Lambda handlers
- **TypeScript** for the MCP server
- **API Gateway** + Lambda Function URLs for the front door
- **EventBridge** for S3-driven ingestion

## How it works

### Build time (knowledge base)

The quality team uploads three kinds of artifacts to the source bucket:

1. **Rubric documents** (`rubric/*.md`) — copied straight through to the KB bucket.
2. **Labeled sample JSON** (`labeled-samples/*.json`) — converted to structured markdown via `convertSampleToMarkdown`, capturing verdict, dimension scores, defect taxonomy, root cause, and reviewer notes.
3. **Raw images** (`labeled-samples/*.png|jpg`) — described via Claude Vision when no JSON is present.

The Ingestion Lambda is event-driven (EventBridge fires on `Object Created`). Everything it produces lands in the KB bucket. Bedrock then chunks each file (fixed-size, ~300 tokens, 20% overlap), embeds via Titan Text Embeddings v2 (1024 dim), and stores `(text, embedding, metadata)` rows in the OpenSearch Serverless index.

**Important:** images themselves are never stored in the vector DB. Only the text descriptions, with verdicts baked in.

### Inference time (evaluation)

1. Client sends an S3 image URI to the agent (REST or MCP).
2. `AgentInvokerHandler` starts a Bedrock Agent session.
3. The agent calls `fetchImage` to load the PNG bytes and sees the image directly (Claude is multimodal).
4. The agent issues a `Retrieve` against the KB with a textual query describing what it sees; AOSS returns the top-K most similar labeled examples and rubric chunks.
5. The agent reasons over image + retrieved context + rubric, then calls `storeDecision` to write to DynamoDB.
6. Decisions with `confidence < 70%` (or random spot-checks above that) get `review_status: MANUAL_REVIEW`.

### Feedback loop

1. A reviewer opens the Review Dashboard and approves/rejects a decision.
2. DynamoDB Streams (NEW_AND_OLD_IMAGES) fire on every `MODIFY`.
3. `StreamEnrichmentHandler` writes a feedback markdown to `feedback-examples/YYYY-MM/{decision_id}.md` in the KB bucket. The format differs for confirmations vs overrides — overrides include an explicit "Why the agent was wrong" section.
4. The Lambda calls `StartIngestionJob`; Bedrock reindexes incrementally. Next evaluation pulls in the new examples.

## Deploying it

This repo ships with placeholder resource IDs. To deploy to your own AWS account:

```bash
# 1. Bootstrap CDK if you haven't
cd infra
npm install
npx cdk bootstrap

# 2. Deploy storage + agent stacks
npx cdk deploy ShirtQualityStorageStack ShirtQualityAgentStack

# 3. Create the AOSS collection + index manually
#    (CFN support for AOSS indexes is finicky; see scripts/create-aoss-index.sh)

# 4. Build the Java service jar
cd ../service
mvn clean package

# 5. Update Bedrock agent and KB stack with the collection ARN, then deploy
cd ../infra
npx cdk deploy ShirtQualityBedrockStack

# 6. Upload the rubric and labeled samples
aws s3 cp ../knowledge-base/quality-standards-rubric-v2.md \
    s3://shirt-quality-standards-${ACCT}/rubric/
aws s3 sync ../knowledge-base/labeled-samples-v2/ \
    s3://shirt-quality-standards-${ACCT}/labeled-samples/

# 7. Trigger the first ingestion
aws bedrock-agent start-ingestion-job \
    --knowledge-base-id YOUR_KB_ID \
    --data-source-id YOUR_DATA_SOURCE_ID
```

## Adding training data

The recommended path is to drop a JSON labeled sample into `s3://shirt-quality-standards-${ACCT}/labeled-samples/`. EventBridge fires the Ingestion Lambda, markdown is generated, the KB reindexes. See the Knowledge Base page of `web-ui/index.html` for the full runbook (four options).

## Why this design

A few non-obvious choices that took some thinking:

- **Event-driven feedback over inline KB updates.** The first version updated the KB directly from the review API. Worked, but coupled review latency to KB ingestion latency. Moving to DynamoDB Streams decoupled them — the reviewer sees an instant state change, the KB reindexes asynchronously.
- **State-based review, not a queue.** Review status is a column in DynamoDB, not a row in SQS. Lets reviewers undo decisions, see history, and filter by status without queue acrobatics.
- **Append-only audit trail in a separate table.** Decisions table gets mutated (human overrides). Audit trail table is append-only. Every state change adds a row. Lets you reconstruct the full history of any image.
- **Two S3 buckets, not one.** Source bucket is the inbox (raw uploads, any format). KB bucket is the bookshelf (clean markdown, only what Bedrock should index). The Ingestion Lambda is the transform between them.
- **MCP server on top.** Any LLM client (Claude Desktop, Cursor, custom apps) can call `evaluate_shirt_quality` as a tool. The agent is a service, not a UI.

## License

MIT
