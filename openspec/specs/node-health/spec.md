# node-health Specification

## Purpose
Lets the pipeline, the autoscaling mechanism and manual checks ask any node whether it is ready to serve and which build
it runs, without reading its logs.

## Requirements

### Requirement: Health endpoint
The coordinator and every replica SHALL answer a health endpoint on the API port. It SHALL return status UP with HTTP
200 when the node can serve requests, and DOWN with HTTP 503 when it cannot. It SHALL NOT return records, keys,
addresses of other nodes or secrets.

#### Scenario: Healthy node
- **WHEN** a running coordinator or replica is asked for its health
- **THEN** it answers 200 with status UP

#### Scenario: Follower still catching up
- **WHEN** a follower that started with an empty log has not yet caught up with its leader
- **THEN** its health endpoint answers 503 with status DOWN until it has caught up

#### Scenario: Nothing sensitive in the answer
- **WHEN** a health answer is read
- **THEN** it contains no record, key, other node's address or credential

### Requirement: Build version endpoint
The coordinator and every replica SHALL answer an endpoint that returns the version of the build it runs (the commit
it was built from, as in the pipeline's versioned releases) and the time it was built.

#### Scenario: Version after a deploy
- **WHEN** a commit is deployed by the pipeline and a node is asked for its build version
- **THEN** it answers with that commit and the build time

#### Scenario: Local build
- **WHEN** the jar is built on a laptop without the pipeline
- **THEN** the endpoint still answers, with a version that shows it is a local build

### Requirement: Access to health and version endpoints
The health and version endpoints SHALL be reachable by the same callers as each node's API port, and SHALL NOT widen
access to the replicas. No other management endpoint SHALL be opened by this change.

#### Scenario: Replica health from outside the VPC
- **WHEN** someone outside the VPC tries to reach a replica's health endpoint
- **THEN** the connection is refused or times out
