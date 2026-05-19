import * as cdk from 'aws-cdk-lib';
import * as lambda from 'aws-cdk-lib/aws-lambda';
import * as lambdaEvents from 'aws-cdk-lib/aws-lambda-event-sources';
import * as iam from 'aws-cdk-lib/aws-iam';
import * as s3 from 'aws-cdk-lib/aws-s3';
import * as dynamodb from 'aws-cdk-lib/aws-dynamodb';
import * as sqs from 'aws-cdk-lib/aws-sqs';
import * as events from 'aws-cdk-lib/aws-events';
import * as targets from 'aws-cdk-lib/aws-events-targets';
import { Construct } from 'constructs';

interface AgentStackProps extends cdk.StackProps {
  decisionsTable: dynamodb.ITable;
  auditTrailTable: dynamodb.ITable;
  reviewQueue: sqs.IQueue;
  sourceBucketName: string;
  kbBucketName: string;
  imageBucketName: string;
}

export class AgentStack extends cdk.Stack {
  public readonly agentInvokerFunction: lambda.Function;
  public readonly feedbackFunction: lambda.Function;
  public readonly reviewDashboardFunction: lambda.Function;

  constructor(scope: Construct, id: string, props: AgentStackProps) {
    super(scope, id, props);

    const sourceBucket = s3.Bucket.fromBucketName(this, 'SourceBucket', props.sourceBucketName);
    const kbBucket = s3.Bucket.fromBucketName(this, 'KbBucket', props.kbBucketName);
    const imageBucket = s3.Bucket.fromBucketName(this, 'ImageBucket', props.imageBucketName);

    // ═══════════════════════════════════════════════════════════════════
    // LAMBDA: Action Group Handler (Java)
    // Called BY the Bedrock Agent when it needs to fetch images,
    // store decisions, or route to human review.
    // ═══════════════════════════════════════════════════════════════════
    const actionGroupFunction = new lambda.Function(this, 'ActionGroupHandler', {
      functionName: 'shirt-quality-action-group',
      runtime: lambda.Runtime.JAVA_21,
      handler: 'com.quality.agent.handler.ActionGroupHandler::handleRequest',
      code: lambda.Code.fromAsset('../service/target/quality-agent-1.0.0.jar'),
      memorySize: 1024,
      timeout: cdk.Duration.minutes(2),
      environment: {
        DECISIONS_TABLE: props.decisionsTable.tableName,
        AUDIT_TRAIL_TABLE: props.auditTrailTable.tableName,
        REVIEW_QUEUE_URL: props.reviewQueue.queueUrl,
        IMAGE_BUCKET: props.imageBucketName,
      },
    });

    props.decisionsTable.grantReadWriteData(actionGroupFunction);
    props.auditTrailTable.grantWriteData(actionGroupFunction);
    props.reviewQueue.grantSendMessages(actionGroupFunction);
    imageBucket.grantRead(actionGroupFunction);
    sourceBucket.grantRead(actionGroupFunction);

    // ═══════════════════════════════════════════════════════════════════
    // LAMBDA: Agent Invoker (Java)
    // Called by API Gateway. Starts a Bedrock Agent session,
    // sends the user's query, streams back the response.
    // ═══════════════════════════════════════════════════════════════════
    this.agentInvokerFunction = new lambda.Function(this, 'AgentInvoker', {
      functionName: 'shirt-quality-agent-invoker',
      runtime: lambda.Runtime.JAVA_21,
      handler: 'com.quality.agent.handler.AgentInvokerHandler::handleRequest',
      code: lambda.Code.fromAsset('../service/target/quality-agent-1.0.0.jar'),
      memorySize: 512,
      timeout: cdk.Duration.minutes(3),
      environment: {
        AGENT_ID: '',
        AGENT_ALIAS_ID: '',
        AUDIT_TRAIL_TABLE: props.auditTrailTable.tableName,
      },
    });

    this.agentInvokerFunction.addToRolePolicy(new iam.PolicyStatement({
      actions: [
        'bedrock:InvokeAgent',
        'bedrock:InvokeModel',
      ],
      resources: ['*'],
    }));

    props.auditTrailTable.grantWriteData(this.agentInvokerFunction);

    // ═══════════════════════════════════════════════════════════════════
    // LAMBDA: Feedback Processor (Java)
    // Called when a human reviewer submits their judgment.
    // Updates DynamoDB, creates KB example, triggers sync.
    // ═══════════════════════════════════════════════════════════════════
    this.feedbackFunction = new lambda.Function(this, 'FeedbackProcessor', {
      functionName: 'shirt-quality-feedback',
      runtime: lambda.Runtime.JAVA_21,
      handler: 'com.quality.agent.handler.FeedbackHandler::handleRequest',
      code: lambda.Code.fromAsset('../service/target/quality-agent-1.0.0.jar'),
      memorySize: 512,
      timeout: cdk.Duration.seconds(30),
      environment: {
        DECISIONS_TABLE: props.decisionsTable.tableName,
        AUDIT_TRAIL_TABLE: props.auditTrailTable.tableName,
        KB_BUCKET: props.kbBucketName,
        KB_ID: '',
        KB_DATA_SOURCE_ID: '',
      },
    });

    props.decisionsTable.grantReadWriteData(this.feedbackFunction);
    props.auditTrailTable.grantWriteData(this.feedbackFunction);
    kbBucket.grantReadWrite(this.feedbackFunction);

    this.feedbackFunction.addToRolePolicy(new iam.PolicyStatement({
      actions: ['bedrock:StartIngestionJob'],
      resources: ['*'],
    }));

    // ═══════════════════════════════════════════════════════════════════
    // LAMBDA: Ingestion Pipeline (Java)
    // Triggered when quality team uploads new docs to source bucket.
    // Processes them and writes to KB data bucket.
    // ═══════════════════════════════════════════════════════════════════
    const ingestionFunction = new lambda.Function(this, 'IngestionHandler', {
      functionName: 'shirt-quality-ingestion',
      runtime: lambda.Runtime.JAVA_21,
      handler: 'com.quality.agent.handler.IngestionHandler::handleRequest',
      code: lambda.Code.fromAsset('../service/target/quality-agent-1.0.0.jar'),
      memorySize: 1024,
      timeout: cdk.Duration.minutes(5),
      environment: {
        KB_BUCKET: props.kbBucketName,
        MODEL_ID: 'anthropic.claude-sonnet-4-6-20250514',
      },
    });

    sourceBucket.grantRead(ingestionFunction);
    kbBucket.grantReadWrite(ingestionFunction);

    ingestionFunction.addToRolePolicy(new iam.PolicyStatement({
      actions: ['bedrock:InvokeModel'],
      resources: ['*'],
    }));

    // EventBridge rule: S3 ObjectCreated events → Ingestion Lambda.
    // Uses EventBridge (enabled on the bucket) to avoid cross-stack dependency cycle.
    new events.Rule(this, 'IngestionTrigger', {
      eventPattern: {
        source: ['aws.s3'],
        detailType: ['Object Created'],
        detail: {
          bucket: { name: [props.sourceBucketName] },
        },
      },
      targets: [new targets.LambdaFunction(ingestionFunction)],
    });

    // ═══════════════════════════════════════════════════════════════════
    // LAMBDA: Review Dashboard API (Java)
    // Serves the review UI — lists decisions, submits reviews, undoes.
    // Exposed via Function URL (no API Gateway 29s timeout limit).
    // ═══════════════════════════════════════════════════════════════════
    this.reviewDashboardFunction = new lambda.Function(this, 'ReviewDashboard', {
      functionName: 'shirt-quality-review-dashboard',
      runtime: lambda.Runtime.JAVA_21,
      handler: 'com.quality.agent.handler.ReviewDashboardHandler::handleRequest',
      code: lambda.Code.fromAsset('../service/target/quality-agent-1.0.0.jar'),
      memorySize: 512,
      timeout: cdk.Duration.seconds(30),
      environment: {
        DECISIONS_TABLE: props.decisionsTable.tableName,
        AUDIT_TRAIL_TABLE: props.auditTrailTable.tableName,
      },
    });

    props.decisionsTable.grantReadWriteData(this.reviewDashboardFunction);
    props.auditTrailTable.grantWriteData(this.reviewDashboardFunction);

    const reviewDashboardUrl = this.reviewDashboardFunction.addFunctionUrl({
      authType: lambda.FunctionUrlAuthType.NONE,
      cors: {
        allowedOrigins: ['*'],
        allowedMethods: [lambda.HttpMethod.ALL],
        allowedHeaders: ['Content-Type', 'Authorization', 'x-api-key'],
      },
    });

    // ═══════════════════════════════════════════════════════════════════
    // LAMBDA: Stream Enrichment (Java)
    // Triggered by DynamoDB Streams when decisions table changes state.
    // Creates KB feedback examples and triggers reindexing.
    // ═══════════════════════════════════════════════════════════════════
    const streamEnrichmentFunction = new lambda.Function(this, 'StreamEnrichment', {
      functionName: 'shirt-quality-stream-enrichment',
      runtime: lambda.Runtime.JAVA_21,
      handler: 'com.quality.agent.handler.StreamEnrichmentHandler::handleRequest',
      code: lambda.Code.fromAsset('../service/target/quality-agent-1.0.0.jar'),
      memorySize: 512,
      timeout: cdk.Duration.seconds(60),
      environment: {
        KB_BUCKET: props.kbBucketName,
        KB_ID: 'YOUR_KB_ID',
        KB_DATA_SOURCE_ID: 'YOUR_DATA_SOURCE_ID',
        AUDIT_TRAIL_TABLE: props.auditTrailTable.tableName,
      },
    });

    kbBucket.grantReadWrite(streamEnrichmentFunction);
    props.auditTrailTable.grantWriteData(streamEnrichmentFunction);

    streamEnrichmentFunction.addToRolePolicy(new iam.PolicyStatement({
      actions: ['bedrock:StartIngestionJob'],
      resources: ['*'],
    }));

    streamEnrichmentFunction.addEventSource(new lambdaEvents.DynamoEventSource(props.decisionsTable, {
      startingPosition: lambda.StartingPosition.LATEST,
      batchSize: 10,
      retryAttempts: 3,
      filters: [
        lambda.FilterCriteria.filter({
          eventName: lambda.FilterRule.isEqual('MODIFY'),
        }),
      ],
    }));

    // ═══════════════════════════════════════════════════════════════════
    // BEDROCK AGENT ROLE
    // ═══════════════════════════════════════════════════════════════════
    const agentRole = new iam.Role(this, 'BedrockAgentRole', {
      roleName: 'shirt-quality-bedrock-agent-role',
      assumedBy: new iam.ServicePrincipal('bedrock.amazonaws.com'),
    });

    agentRole.addToPolicy(new iam.PolicyStatement({
      actions: ['bedrock:InvokeModel'],
      resources: ['*'],
    }));

    agentRole.addToPolicy(new iam.PolicyStatement({
      actions: ['lambda:InvokeFunction'],
      resources: [actionGroupFunction.functionArn],
    }));

    agentRole.addToPolicy(new iam.PolicyStatement({
      actions: [
        'bedrock:Retrieve',
        'bedrock:RetrieveAndGenerate',
      ],
      resources: ['*'],
    }));

    actionGroupFunction.grantInvoke(new iam.ServicePrincipal('bedrock.amazonaws.com'));

    // Outputs
    new cdk.CfnOutput(this, 'ActionGroupFunctionArn', { value: actionGroupFunction.functionArn });
    new cdk.CfnOutput(this, 'AgentInvokerFunctionArn', { value: this.agentInvokerFunction.functionArn });
    new cdk.CfnOutput(this, 'FeedbackFunctionArn', { value: this.feedbackFunction.functionArn });
    new cdk.CfnOutput(this, 'ReviewDashboardUrl', { value: reviewDashboardUrl.url });
    new cdk.CfnOutput(this, 'AgentRoleArn', { value: agentRole.roleArn });
  }
}
