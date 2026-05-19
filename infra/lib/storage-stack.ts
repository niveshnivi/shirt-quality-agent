import * as cdk from 'aws-cdk-lib';
import * as s3 from 'aws-cdk-lib/aws-s3';
import * as dynamodb from 'aws-cdk-lib/aws-dynamodb';
import * as sqs from 'aws-cdk-lib/aws-sqs';
import { Construct } from 'constructs';

export class StorageStack extends cdk.Stack {
  public readonly decisionsTable: dynamodb.Table;
  public readonly auditTrailTable: dynamodb.Table;
  public readonly reviewQueue: sqs.Queue;
  public readonly sourceBucket: s3.Bucket;
  public readonly kbBucket: s3.Bucket;
  public readonly imageBucket: s3.Bucket;

  constructor(scope: Construct, id: string, props?: cdk.StackProps) {
    super(scope, id, props);

    // S3: Where the quality team uploads rubrics and labeled samples
    this.sourceBucket = new s3.Bucket(this, 'QualityStandardsSource', {
      bucketName: `shirt-quality-standards-${this.account}`,
      versioned: true,
      encryption: s3.BucketEncryption.S3_MANAGED,
      eventBridgeEnabled: true,
      removalPolicy: cdk.RemovalPolicy.RETAIN,
    });

    // S3: Processed documents that Bedrock KB indexes (KB reads from here)
    this.kbBucket = new s3.Bucket(this, 'KnowledgeBaseData', {
      bucketName: `shirt-quality-kb-data-${this.account}`,
      encryption: s3.BucketEncryption.S3_MANAGED,
      removalPolicy: cdk.RemovalPolicy.RETAIN,
    });

    // S3: Production shirt images that the agent evaluates
    this.imageBucket = new s3.Bucket(this, 'ProductionImages', {
      bucketName: `shirt-production-images-${this.account}`,
      encryption: s3.BucketEncryption.S3_MANAGED,
      lifecycleRules: [{
        expiration: cdk.Duration.days(90),
        prefix: 'evaluated/',
      }],
      removalPolicy: cdk.RemovalPolicy.RETAIN,
    });

    // DynamoDB: Stores every quality decision the agent makes
    this.decisionsTable = new dynamodb.Table(this, 'DecisionsTable', {
      tableName: 'shirt-quality-decisions',
      partitionKey: { name: 'decision_id', type: dynamodb.AttributeType.STRING },
      billingMode: dynamodb.BillingMode.PAY_PER_REQUEST,
      pointInTimeRecovery: true,
      stream: dynamodb.StreamViewType.NEW_AND_OLD_IMAGES,
      removalPolicy: cdk.RemovalPolicy.RETAIN,
    });

    // GSI: Query decisions by image URI (find if we already evaluated this image)
    this.decisionsTable.addGlobalSecondaryIndex({
      indexName: 'image-uri-index',
      partitionKey: { name: 'image_uri', type: dynamodb.AttributeType.STRING },
      sortKey: { name: 'created_at', type: dynamodb.AttributeType.STRING },
    });

    // GSI: Query decisions pending human review
    this.decisionsTable.addGlobalSecondaryIndex({
      indexName: 'review-status-index',
      partitionKey: { name: 'human_reviewed', type: dynamodb.AttributeType.STRING },
      sortKey: { name: 'created_at', type: dynamodb.AttributeType.STRING },
    });

    // DynamoDB: Audit trail — immutable log of every action taken on every image.
    // Separate from decisions table because decisions get UPDATED (human overrides),
    // but audit trail is APPEND-ONLY. Every state change gets a new row.
    this.auditTrailTable = new dynamodb.Table(this, 'AuditTrailTable', {
      tableName: 'shirt-quality-audit-trail',
      partitionKey: { name: 'image_uri', type: dynamodb.AttributeType.STRING },
      sortKey: { name: 'timestamp', type: dynamodb.AttributeType.STRING },
      billingMode: dynamodb.BillingMode.PAY_PER_REQUEST,
      pointInTimeRecovery: true,
      removalPolicy: cdk.RemovalPolicy.RETAIN,
    });

    // GSI: Query audit trail by decision_id (see full history of one decision)
    this.auditTrailTable.addGlobalSecondaryIndex({
      indexName: 'decision-id-index',
      partitionKey: { name: 'decision_id', type: dynamodb.AttributeType.STRING },
      sortKey: { name: 'timestamp', type: dynamodb.AttributeType.STRING },
    });

    // GSI: Query by event type (e.g., all "HUMAN_OVERRIDE" events)
    this.auditTrailTable.addGlobalSecondaryIndex({
      indexName: 'event-type-index',
      partitionKey: { name: 'event_type', type: dynamodb.AttributeType.STRING },
      sortKey: { name: 'timestamp', type: dynamodb.AttributeType.STRING },
    });

    // SQS FIFO: Human review queue (FIFO to preserve order, dedup to prevent double-review)
    this.reviewQueue = new sqs.Queue(this, 'ReviewQueue', {
      queueName: 'shirt-quality-review-queue.fifo',
      fifo: true,
      contentBasedDeduplication: true,
      visibilityTimeout: cdk.Duration.minutes(15),
      retentionPeriod: cdk.Duration.days(14),
    });

    // Outputs
    new cdk.CfnOutput(this, 'SourceBucketName', { value: this.sourceBucket.bucketName });
    new cdk.CfnOutput(this, 'KbBucketName', { value: this.kbBucket.bucketName });
    new cdk.CfnOutput(this, 'ImageBucketName', { value: this.imageBucket.bucketName });
    new cdk.CfnOutput(this, 'DecisionsTableName', { value: this.decisionsTable.tableName });
    new cdk.CfnOutput(this, 'ReviewQueueUrl', { value: this.reviewQueue.queueUrl });
    new cdk.CfnOutput(this, 'AuditTrailTableName', { value: this.auditTrailTable.tableName });
  }
}
