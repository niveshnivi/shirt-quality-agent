#!/usr/bin/env node
import * as cdk from 'aws-cdk-lib';
import { StorageStack } from '../lib/storage-stack';
import { AgentStack } from '../lib/agent-stack';
import { ApiStack } from '../lib/api-stack';

const app = new cdk.App();

const env = {
  account: process.env.CDK_DEFAULT_ACCOUNT,
  region: process.env.CDK_DEFAULT_REGION || 'us-east-1',
};

const storage = new StorageStack(app, 'ShirtQualityStorageStack', { env });

const agent = new AgentStack(app, 'ShirtQualityAgentStack', {
  env,
  decisionsTable: storage.decisionsTable,
  auditTrailTable: storage.auditTrailTable,
  reviewQueue: storage.reviewQueue,
  sourceBucketName: storage.sourceBucket.bucketName,
  kbBucketName: storage.kbBucket.bucketName,
  imageBucketName: storage.imageBucket.bucketName,
});

new ApiStack(app, 'ShirtQualityApiStack', {
  env,
  agentFunction: agent.agentInvokerFunction,
  feedbackFunction: agent.feedbackFunction,
});
