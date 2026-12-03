# shard-routing Specification

## Purpose
Describes how the coordinator decides where data lives: single-node mode, shard registration, the consistent hashing ring with virtual nodes, and routing of record writes and reads to shards.

## Requirements

### Requirement: Single-node mode
The coordinator SHALL be able to run in single-node mode, selected when it starts. In single-node mode it SHALL serve the whole API and store all records itself, without any shards.

#### Scenario: Records stored on the coordinator
- **WHEN** the coordinator runs in single-node mode and a client creates and then reads a record
- **THEN** both operations succeed and no request is sent to any shard

### Requirement: Shard registration
In sharded mode, the coordinator SHALL offer an API operation to register a replica with its shard ID, replica ID, role (leader or follower) and address. Each replica SHALL call it when it starts, retrying until the coordinator accepts it, and SHALL then call it again at a fixed interval, so a coordinator that restarted gets its replicas back. A shard SHALL join the ring when its first replica registers, except an extra shard named in the autoscaling ADR, which SHALL join only when it is added. A removed shard SHALL NOT join again by registering. Registering a replica again with the same details SHALL change nothing.

#### Scenario: Shard registers on start
- **WHEN** the replicas of a shard start while the coordinator is running
- **THEN** each replica is registered with its shard ID, replica ID, role and address, and the shard owns part of the ring

#### Scenario: Coordinator not reachable yet
- **WHEN** a replica starts before the coordinator is up
- **THEN** the replica keeps retrying and is registered once the coordinator is up

#### Scenario: Coordinator restarts
- **WHEN** the coordinator restarts while the replicas keep running
- **THEN** each replica is registered again within the re-registration interval, without restarting the replica, and requests are routed to the shard again

#### Scenario: Follower that starts with an empty log
- **WHEN** a follower starts with an empty log while its leader holds entries
- **THEN** it registers only once it has caught up with its leader, as set by the shard replication rules

#### Scenario: Extra shard registers
- **WHEN** the replicas of an extra shard register
- **THEN** they are registered, but the shard owns no part of the ring and gets no requests until it is added

### Requirement: Registration limits per shard
A shard SHALL accept at most N replica IDs and exactly one leader. A registration that breaks either rule SHALL fail with a validation error and change nothing. A replica that is already registered MAY register again at a new address.

#### Scenario: Registered replica moves
- **WHEN** a registered replica registers again with the same replica ID at a new address
- **THEN** the coordinator uses the new address for that replica

#### Scenario: More replicas than N
- **WHEN** N is 3, a shard has 3 registered replicas, and a replica with a fourth replica ID registers for it
- **THEN** the registration fails with a validation error and the shard keeps its 3 replicas

#### Scenario: Second leader for a shard
- **WHEN** a replica registers as leader of a shard that already has a different registered leader
- **THEN** the registration fails with a validation error and the registered leader is kept

### Requirement: Consistent hashing ring
In sharded mode, the coordinator SHALL map record keys to shards with a consistent hashing ring in which each shard owns several virtual nodes. The hash function and the number of virtual nodes per shard SHALL be the ones chosen in the hash function ADR, and SHALL be configurable.

#### Scenario: Keys are spread across shards
- **WHEN** 100,000 distinct partition keys are placed on a ring with 2 shards
- **THEN** each shard owns between 40% and 60% of them

#### Scenario: Adding a shard moves only part of the keys
- **WHEN** a third shard is added to a ring of 2 shards holding 100,000 keys
- **THEN** the only keys that change owner are the ones that move to the new shard, and they are at most 45% of all keys

### Requirement: Routing is deterministic
The shard for a record SHALL be decided only by the record's routing key (derived from its primary key as set by the partition key strategy ADR) and the current ring. The same key SHALL always go to the same shard while the ring does not change and no migration runs. While a migration runs, the shards a key goes to SHALL be decided by the rebalancing rules.

#### Scenario: Same key, same shard
- **WHEN** the same primary key is written and later read with no change to the registered shards
- **THEN** both requests are handled by the same shard

### Requirement: Shard writes
In sharded mode, CREATE, UPDATE and DELETE SHALL be forwarded to the leader of the shard that owns the record's key, and the coordinator SHALL return the leader's result to the client. While a migration runs, a write for a moving key SHALL be handled as the rebalancing ADR decides.

#### Scenario: Write lands on one shard
- **WHEN** a client creates a record in sharded mode while no migration runs
- **THEN** the record is stored by exactly one shard, the owner of its key: written by that shard's leader and copied to its followers, and no other shard holds it

### Requirement: Shard reads
In sharded mode, READ and EXISTS SHALL be sent to R replicas of the shard that owns the record's key, as set by the shard replication rules, and the coordinator SHALL return the newest result among their answers. While a migration runs, a read for a moving key SHALL also use the old shard, as the rebalancing rules set.

#### Scenario: Read from the owning shard
- **WHEN** a client reads a record that was created in sharded mode while no migration runs
- **THEN** the coordinator asks only replicas of the owning shard and returns the stored record

### Requirement: Shard unavailable
In sharded mode, a record operation SHALL fail with a service-unavailable error when no shard is registered; a write SHALL also fail this way when the owning shard's leader is not registered or does not answer within a configured timeout, and a read when fewer than R replicas of the owning shard answer within it. The coordinator SHALL NOT send the request to another shard instead, except to the old shard of a moving key while a migration runs.

#### Scenario: No shard registered
- **WHEN** a client creates a record in sharded mode while no shard is registered
- **THEN** the request fails with a service-unavailable error

#### Scenario: Owning shard is down
- **WHEN** all replicas of the shard that owns a key are stopped and a client reads that key
- **THEN** the request fails with a service-unavailable error after the timeout, and requests for keys owned by the other shard still succeed

#### Scenario: Owning shard's leader is down
- **WHEN** the leader of the shard that owns a key is stopped and a client updates that key
- **THEN** the update fails with a service-unavailable error after the timeout, and requests for keys owned by the other shard still succeed

### Requirement: Shard addition
In sharded mode, the coordinator SHALL offer an operation to add a registered shard to the ring. The records the
shard now owns SHALL then be moved to it, as the rebalancing rules set. Adding a shard that is already in the ring
SHALL change nothing.

#### Scenario: Extra shard added while records are stored
- **WHEN** the autoscaling mechanism adds a registered extra shard while the other shard holds records
- **THEN** the shard joins the ring and the records it now owns are moved to it

#### Scenario: Adding a shard with no registered leader
- **WHEN** an addition is asked for a shard whose leader has not registered
- **THEN** it fails with a validation error and the ring does not change

### Requirement: Shard removal
In sharded mode, the coordinator SHALL offer an operation to take a shard out of the ring. Its records SHALL first
move to the shards that own them on the new ring, as the rebalancing rules set. Only then SHALL the shard and its
replicas be dropped from the coordinator, and stop getting requests.

#### Scenario: Shard taken out of the ring
- **WHEN** a removal of `shard-b` is asked for while 2 shards are in the ring
- **THEN** its records move to `shard-a`, then the shard owns no part of the ring and gets no requests, and every record can still be read

#### Scenario: Removing the last shard
- **WHEN** a removal is asked for while only one shard is in the ring
- **THEN** it fails with a validation error and nothing changes

#### Scenario: Removed shard's replicas keep registering
- **WHEN** the replicas of a removed shard are still running and register again
- **THEN** the shard is not added back to the ring
