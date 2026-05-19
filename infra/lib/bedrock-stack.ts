import * as cdk from 'aws-cdk-lib';
import * as bedrock from 'aws-cdk-lib/aws-bedrock';
import * as iam from 'aws-cdk-lib/aws-iam';
import * as cr from 'aws-cdk-lib/custom-resources';
import * as lambda from 'aws-cdk-lib/aws-lambda';
import { Construct } from 'constructs';

interface BedrockStackProps extends cdk.StackProps {
  kbBucketName: string;
  kbBucketArn: string;
  actionGroupLambdaArn: string;
  agentRoleArn: string;
  aossCollectionArn: string;
  aossCollectionEndpoint: string;
}

export class BedrockStack extends cdk.Stack {
  public readonly knowledgeBaseId: string;
  public readonly dataSourceId: string;
  public readonly agentId: string;
  public readonly agentAliasId: string;

  constructor(scope: Construct, id: string, props: BedrockStackProps) {
    super(scope, id, props);

    // Knowledge Base
    const kb = new bedrock.CfnKnowledgeBase(this, 'QualityKnowledgeBase', {
      name: 'shirt-quality-standards',
      description: 'Quality standards, rubrics, and labeled examples for graphic design t-shirt assessment',
      roleArn: props.agentRoleArn,
      knowledgeBaseConfiguration: {
        type: 'VECTOR',
        vectorKnowledgeBaseConfiguration: {
          embeddingModelArn: `arn:aws:bedrock:${this.region}::foundation-model/amazon.titan-embed-text-v2:0`,
        },
      },
      storageConfiguration: {
        type: 'OPENSEARCH_SERVERLESS',
        opensearchServerlessConfiguration: {
          collectionArn: props.aossCollectionArn,
          vectorIndexName: 'shirt-quality-index',
          fieldMapping: {
            vectorField: 'embedding',
            textField: 'text',
            metadataField: 'metadata',
          },
        },
      },
    });

    // Data Source
    const dataSource = new bedrock.CfnDataSource(this, 'QualityDataSource', {
      knowledgeBaseId: kb.attrKnowledgeBaseId,
      name: 'quality-standards-docs',
      description: 'Rubric documents and labeled sample assessments',
      dataSourceConfiguration: {
        type: 'S3',
        s3Configuration: {
          bucketArn: props.kbBucketArn,
        },
      },
    });

    // Agent
    const agent = new bedrock.CfnAgent(this, 'QualityAgent', {
      agentName: 'shirt-quality-agent',
      description: 'Evaluates graphic design t-shirt print quality against established standards',
      agentResourceRoleArn: props.agentRoleArn,
      foundationModel: 'us.anthropic.claude-sonnet-4-6',
      instruction: cdk.Fn.sub(
        'You are a Graphic Design T-Shirt Quality Assessment Agent. Evaluate print quality by analyzing images against quality standards from the knowledge base. Use fetchImage, storeDecision, and routeToReview actions.'
      ),
      idleSessionTtlInSeconds: 600,
      knowledgeBases: [{
        knowledgeBaseId: kb.attrKnowledgeBaseId,
        description: 'Quality standards rubrics, labeled examples, and past quality decisions',
        knowledgeBaseState: 'ENABLED',
      }],
      actionGroups: [{
        actionGroupName: 'QualityAssessmentActions',
        description: 'Actions for fetching images, storing decisions, and routing to human review',
        actionGroupExecutor: {
          lambda: props.actionGroupLambdaArn,
        },
        apiSchema: {
          s3: {
            s3BucketName: props.kbBucketName,
            s3ObjectKey: 'schemas/action-group.json',
          },
        },
      }],
    });

    // Outputs
    new cdk.CfnOutput(this, 'KnowledgeBaseId', { value: kb.attrKnowledgeBaseId });
    new cdk.CfnOutput(this, 'DataSourceId', { value: dataSource.attrDataSourceId });
    new cdk.CfnOutput(this, 'AgentId', { value: agent.attrAgentId });
  }
}
