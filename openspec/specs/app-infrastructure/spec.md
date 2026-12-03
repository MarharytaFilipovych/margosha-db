# app-infrastructure Specification

## Purpose
Describes the application's infrastructure as code: where the coordinator, the shards and the benchmark client run, how they reach each other, and how the application gets onto them in the AWS Academy Learner Lab.

## Requirements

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

### Requirement: Instance settings within the Learner Lab limits
All instances SHALL use `LabInstanceProfile`, Amazon Linux 2023, an 8 GiB gp3 root volume and T3 CPU credits in standard mode. The coordinator and the shards SHALL be `t3.micro`; the YCSB client SHALL be `t3.small`.

#### Scenario: Standard credits
- **WHEN** a reviewer inspects any deployed instance
- **THEN** its credit specification is `standard`, its instance profile is `LabInstanceProfile`, and its type matches its role

### Requirement: Network access between nodes
Replicas SHALL accept API traffic only from the coordinator's security group and from the other replicas, and SSH only from the coordinator's security group. The coordinator SHALL accept API traffic from inside the VPC and from the CIDR given in the `OperatorCidr` parameter, and SSH only from that CIDR.

#### Scenario: Shard not reachable from the client
- **WHEN** the YCSB client tries to connect to a replica's API port directly
- **THEN** the connection is refused or times out

#### Scenario: Coordinator reachable from the client
- **WHEN** the YCSB client connects to the coordinator's private address on the API port
- **THEN** the connection succeeds

#### Scenario: Replicas of a shard reach each other
- **WHEN** a follower and its leader connect to each other's private address on the API port for replication
- **THEN** the connection succeeds

### Requirement: Application delivered through S3
The application SHALL be published as a jar in the artifacts bucket. Each node SHALL download the jar from the bucket every time it boots, and SHALL retry until the jar is there.

#### Scenario: New version deployed
- **WHEN** a new jar is uploaded to the artifacts bucket and the nodes are rebooted
- **THEN** every node runs the new jar

### Requirement: Coordinator address for shards
Each replica SHALL learn the coordinator's private address from the stack, and each follower its leader's private address, so they can register and replicate without manual configuration. These private addresses SHALL stay the same when the Learner Lab stops and starts the instances.

#### Scenario: Lab session restart
- **WHEN** a Learner Lab session ends and a new one starts the instances again
- **THEN** every replica registers with the coordinator again and every follower resumes replicating from its leader, with no change to the template

### Requirement: Benchmark client only while benchmarking
The YCSB client SHALL be created in the public subnet only when the application stack's `BenchClient` parameter is `true`, so it exists only while benchmarking.

#### Scenario: Client removed after a benchmark
- **WHEN** `BenchClient` is set back to `false`
- **THEN** the YCSB client instance and its volume are gone, and the coordinator and the shards are not replaced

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

### Requirement: Monitoring does not widen access to the nodes
Metrics endpoints SHALL be reachable only by the monitoring collector and from inside the stack, with the
coordinator's endpoints also reachable from the `OperatorCidr` CIDR. Replicas SHALL stay unreachable from outside the VPC.
No secret used by the monitoring stack SHALL be kept in the repository.

#### Scenario: Replica metrics not public
- **WHEN** someone outside the VPC tries to reach a replica's metrics endpoint
- **THEN** the connection is refused or times out

#### Scenario: Monitoring secrets
- **WHEN** a reviewer searches the repository for the monitoring stack's credentials or API keys
- **THEN** none are found, and the documentation says where they are set instead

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
