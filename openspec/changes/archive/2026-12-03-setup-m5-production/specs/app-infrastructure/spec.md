# Spec Delta

## ADDED Requirements

### Requirement: Autoscaling resources in IaC
Every AWS resource the autoscaling mechanism needs (alarms, scaling policies, groups, functions, permissions) SHALL be
defined in the CloudFormation templates and deployed by the pipeline. It SHALL use only what `LabRole` allows, and
SHALL keep no secret in the repository.

#### Scenario: Autoscaling after a fresh deploy
- **WHEN** the stacks are deployed by the pipeline into an account where only `margosha-vpc` exists
- **THEN** the autoscaling mechanism exists and works, with no manual console steps beyond those the autoscaling ADR documents

### Requirement: Nodes added by scaling
A node added by scaling SHALL use the same settings as the other replicas (instance profile, AMI, volume, credits,
security group, no public IP), run in a private subnet, and run the version of the jar the stack names.

#### Scenario: Added node inspected
- **WHEN** a reviewer inspects a node added by scaling
- **THEN** it is in a private subnet with no public IPv4 address, uses `LabInstanceProfile` and standard credits, is in the shard security group, and runs the stack's `AppVersion`

## MODIFIED Requirements

### Requirement: Application defined in IaC
The artifacts bucket, the coordinator, the shard replicas, their security groups and the YCSB client SHALL be defined in a CloudFormation template in the repository. The application stack SHALL import the network IDs from the `margosha-vpc` stack exports instead of hardcoding them.

#### Scenario: Deploy from templates alone
- **WHEN** the application stack is deployed into a Learner Lab account where only `margosha-vpc` exists, and the jar is uploaded
- **THEN** the coordinator and the replicas of the minimum number of shards set in the capacity ADR come up, every replica registers, and the store accepts requests, with no manual console steps

### Requirement: Placement of nodes
The coordinator SHALL run in the public subnet. Each shard's 3 replicas SHALL run in the private subnets, with at least one replica of every shard in each private subnet (`us-east-1a` and `us-east-1b`); the two shards' leaders SHALL be in different private subnets. No replica SHALL have a public IP address. The replicas of a shard added by scaling SHALL be placed as the capacity ADR decides, in the private subnets only.

#### Scenario: Shards are private
- **WHEN** the application stack is deployed
- **THEN** every replica is in private subnet A or B with no public IPv4 address, each shard has replicas in both subnets, and the leaders of shard A and shard B are in different subnets

### Requirement: Monitoring within the instance limit
The monitoring stack chosen in the monitoring stack ADR SHALL run on the existing nodes or on managed or external
services, and SHALL add no EC2 instance. Every AWS resource it needs SHALL be defined in the CloudFormation templates
and deployed by the pipeline, and its configuration SHALL be kept in the repository. The only instances added in M5
SHALL be the nodes of shards added by scaling, within the bounds of the capacity ADR.

#### Scenario: Instance count
- **WHEN** the stack is deployed with `BenchClient` set to `false` and no shard has been added by scaling
- **THEN** it runs the number of instances the capacity ADR sets for the minimum number of shards, and never more than 9 in total with `BenchClient` set to `true` and the maximum number of shards

#### Scenario: Monitoring after a fresh deploy
- **WHEN** the stacks are deployed by the pipeline into an account where only `margosha-vpc` exists
- **THEN** metrics from every node reach the monitoring backend, and the dashboard and alerts exist, with no manual console steps beyond those the monitoring stack ADR documents
