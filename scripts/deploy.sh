#!/bin/bash
set -euo pipefail

echo "═══════════════════════════════════════════════════════════════"
echo "  Shirt Quality Agent — Full Deployment"
echo "═══════════════════════════════════════════════════════════════"

PROJECT_DIR="$(cd "$(dirname "$0")/.." && pwd)"

# 1. Build Java service
echo ""
echo "▶ Building Java service..."
cd "$PROJECT_DIR/service"
mvn clean package -DskipTests -q
echo "  ✓ Java JAR built: target/quality-agent-1.0.0.jar"

# 2. Build MCP server
echo ""
echo "▶ Building MCP server..."
cd "$PROJECT_DIR/mcp-server"
npm install --silent
npm run build
echo "  ✓ MCP server built"

# 3. Deploy CDK stacks
echo ""
echo "▶ Deploying CDK infrastructure..."
cd "$PROJECT_DIR/infra"
npm install --silent
npx cdk deploy --all --require-approval never
echo "  ✓ All stacks deployed"

# 4. Seed Knowledge Base
echo ""
echo "▶ Seeding Knowledge Base with quality standards..."
cd "$PROJECT_DIR"

# Get bucket names from CDK outputs
SOURCE_BUCKET=$(aws cloudformation describe-stacks \
  --stack-name ShirtQualityStorageStack \
  --query "Stacks[0].Outputs[?OutputKey=='SourceBucketName'].OutputValue" \
  --output text)

echo "  Uploading rubric documents..."
aws s3 sync knowledge-base/rubric/ "s3://$SOURCE_BUCKET/rubric/" --quiet

echo "  Uploading labeled samples..."
aws s3 sync knowledge-base/labeled-samples/ "s3://$SOURCE_BUCKET/labeled-samples/" --quiet

echo "  ✓ Knowledge base seeded"

# 5. Print summary
echo ""
echo "═══════════════════════════════════════════════════════════════"
echo "  DEPLOYMENT COMPLETE"
echo "═══════════════════════════════════════════════════════════════"
echo ""
echo "  Next steps:"
echo "  1. Create the Bedrock Agent in AWS Console:"
echo "     - Model: Claude Sonnet 4.6"
echo "     - Instructions: see agent-instructions.md"
echo "     - Action Group: Lambda → shirt-quality-action-group"
echo "     - Knowledge Base: point to KB bucket"
echo ""
echo "  2. Update environment variables:"
echo "     - AGENT_ID and AGENT_ALIAS_ID in Lambda functions"
echo "     - KB_ID and KB_DATA_SOURCE_ID in feedback Lambda"
echo ""
echo "  3. Configure MCP server in Claude Code:"
echo "     Add to ~/.claude/settings.json:"
echo "     {"
echo "       \"mcpServers\": {"
echo "         \"shirt-quality\": {"
echo "           \"command\": \"node\","
echo "           \"args\": [\"$PROJECT_DIR/mcp-server/dist/index.js\"],"
echo "           \"env\": {"
echo "             \"SHIRT_QUALITY_AGENT_ID\": \"<your-agent-id>\","
echo "             \"SHIRT_QUALITY_AGENT_ALIAS_ID\": \"<your-alias-id>\","
echo "             \"AWS_REGION\": \"us-east-1\""
echo "           }"
echo "         }"
echo "       }"
echo "     }"
echo ""
echo "  4. Test from Claude Code:"
echo "     \"Evaluate the quality of s3://your-bucket/shirt-image.png\""
echo ""
