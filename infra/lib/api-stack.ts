import * as cdk from 'aws-cdk-lib';
import * as apigateway from 'aws-cdk-lib/aws-apigateway';
import * as lambda from 'aws-cdk-lib/aws-lambda';
import { Construct } from 'constructs';

interface ApiStackProps extends cdk.StackProps {
  agentFunction: lambda.Function;
  feedbackFunction: lambda.Function;
}

export class ApiStack extends cdk.Stack {
  constructor(scope: Construct, id: string, props: ApiStackProps) {
    super(scope, id, props);

    // ═══════════════════════════════════════════════════════════════════
    // API GATEWAY — REST API
    //
    // This is the "front door" that external systems use to communicate
    // with our quality agent. Two endpoints:
    //   POST /evaluate  → sends image to agent for quality assessment
    //   POST /feedback  → human reviewer submits their judgment
    //   GET  /decisions → list past decisions (with filters)
    // ═══════════════════════════════════════════════════════════════════
    const api = new apigateway.RestApi(this, 'ShirtQualityApi', {
      restApiName: 'Shirt Quality Assessment API',
      description: 'API for graphic t-shirt quality assessment using Bedrock Agent',
      deployOptions: {
        stageName: 'v1',
        throttlingRateLimit: 50,
        throttlingBurstLimit: 100,
      },
      defaultCorsPreflightOptions: {
        allowOrigins: apigateway.Cors.ALL_ORIGINS,
        allowMethods: apigateway.Cors.ALL_METHODS,
      },
    });

    // API Key for authentication
    const apiKey = api.addApiKey('ShirtQualityApiKey', {
      apiKeyName: 'shirt-quality-api-key',
    });

    const usagePlan = api.addUsagePlan('UsagePlan', {
      name: 'Standard',
      throttle: { rateLimit: 50, burstLimit: 100 },
      quota: { limit: 10000, period: apigateway.Period.MONTH },
    });

    usagePlan.addApiKey(apiKey);
    usagePlan.addApiStage({ stage: api.deploymentStage });

    // ── POST /evaluate ────────────────────────────────────────────────
    // Input:  { "image_uri": "s3://bucket/key.png" }
    // Output: { "verdict": "PASS|FAIL", "score": 85, "issues": [...] }
    const evaluate = api.root.addResource('evaluate');
    evaluate.addMethod('POST', new apigateway.LambdaIntegration(props.agentFunction, {
      timeout: cdk.Duration.seconds(29),
    }), {
      apiKeyRequired: true,
    });

    // ── POST /evaluate/batch ──────────────────────────────────────────
    // Input:  { "image_uris": ["s3://...", "s3://..."] }
    // Output: { "job_id": "uuid", "status": "processing" }
    const evaluateBatch = evaluate.addResource('batch');
    evaluateBatch.addMethod('POST', new apigateway.LambdaIntegration(props.agentFunction), {
      apiKeyRequired: true,
    });

    // ── POST /feedback ────────────────────────────────────────────────
    // Input:  { "decision_id": "uuid", "human_verdict": "PASS", ... }
    // Output: { "updated": true, "kb_sync_triggered": false }
    const feedback = api.root.addResource('feedback');
    feedback.addMethod('POST', new apigateway.LambdaIntegration(props.feedbackFunction), {
      apiKeyRequired: true,
    });

    // ── GET /decisions ────────────────────────────────────────────────
    // Query params: ?status=pending_review&limit=20
    const decisions = api.root.addResource('decisions');
    decisions.addMethod('GET', new apigateway.LambdaIntegration(props.agentFunction), {
      apiKeyRequired: true,
    });

    // Outputs
    new cdk.CfnOutput(this, 'ApiUrl', {
      value: api.url,
      description: 'API Gateway endpoint URL',
    });

    new cdk.CfnOutput(this, 'ApiKeyId', {
      value: apiKey.keyId,
      description: 'API Key ID (retrieve value from AWS Console)',
    });
  }
}
