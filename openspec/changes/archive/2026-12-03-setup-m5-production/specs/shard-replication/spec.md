# Spec Delta

## MODIFIED Requirements

### Requirement: Replica set per shard
Each shard SHALL be served by a replica set of N replicas: exactly one leader and N − 1 followers. Every replica of a
shard SHALL hold a copy of all of that shard's records. N SHALL be the replication factor chosen in the N/W/R ADR. A
shard added by scaling SHALL have the replica set the capacity ADR decides, with the write and read quorums that ADR
sets for it, and R + W > N SHALL hold for every shard.

#### Scenario: Three replicas per shard
- **WHEN** the deployed store is running with only the shards the stack starts with
- **THEN** each of its shards has 3 registered replicas: 1 leader and 2 followers

#### Scenario: Shard added by scaling
- **WHEN** a shard has been added by scaling
- **THEN** it has the number of registered replicas and the quorums the capacity ADR sets, with exactly one leader
