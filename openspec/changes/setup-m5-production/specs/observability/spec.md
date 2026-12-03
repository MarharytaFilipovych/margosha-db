# Spec Delta

## MODIFIED Requirements

### Requirement: Node availability is detectable
The monitoring backend chosen in the monitoring stack ADR SHALL be able to tell, for each node, whether it is up, also
when the node itself has stopped and cannot report anything. This SHALL cover the coordinator and the replicas of the shards
in the ring: at the start the coordinator and `shard-a`, and the replicas of `shard-b` while it is in the ring. The
nodes of `shard-b` that are stopped while it is out of the ring SHALL NOT be shown as down.

#### Scenario: Stopped replica
- **WHEN** a replica's instance is stopped
- **THEN** within the time set in the SLO ADR the monitoring backend shows that node as down, while the other nodes stay up

#### Scenario: Replica that never registers after the coordinator starts
- **WHEN** the coordinator starts and an expected replica does not register within the time set in the expected-replicas ADR
- **THEN** the monitoring backend shows that replica as down, while it shows no value for it before that time

#### Scenario: Stopped replica of an added shard
- **WHEN** a replica of a shard added by scaling is stopped while the shard is in the ring
- **THEN** within the time set in the SLO ADR the monitoring backend shows that node as down

#### Scenario: Shard removed on purpose
- **WHEN** a shard is removed by scaling down and its nodes are stopped
- **THEN** its nodes are not shown as down and no node-down alert fires for them

### Requirement: Dashboard
A dashboard SHALL show cluster health (each node up or down, replicas per shard and role), latency p50 / p95 / p99,
throughput and error rate for the coordinator and the replicas, replication lag per follower, and shard distribution.
It SHALL also show the number of active nodes and shards over time, the records held by each shard, and whether a
migration is running. It SHALL be defined as code in the repository.

#### Scenario: Dashboard from the repository
- **WHEN** the dashboard is created from its definition in the repository on a freshly deployed stack
- **THEN** it shows all of these panels with data from the running store, with no manual panel editing

#### Scenario: Failure visible on the dashboard
- **WHEN** a follower is stopped while records are written
- **THEN** the dashboard shows that node as down and its replication lag growing

#### Scenario: Scaling visible on the dashboard
- **WHEN** a shard is added by scaling and its records are moved
- **THEN** the dashboard shows the number of active nodes going up, the migration running and then done, and the record count of each shard before and after

## ADDED Requirements

### Requirement: A migration that does not end is reported
An alert SHALL fire when a migration has been running for 15 minutes, because while it runs no scaling happens and a
deploy does not restart the nodes. It SHALL be sent like the other alerts.

#### Scenario: Migration still running after 15 minutes
- **WHEN** the coordinator reports a running migration in each of 15 minutes in a row
- **THEN** the migration-stuck alert fires and an email is sent

#### Scenario: Migration that ends in time
- **WHEN** a migration ends within 15 minutes
- **THEN** the migration-stuck alert does not fire
