# autoscaling Specification

## Purpose
Lets the store add and remove shards by itself when p99 latency is too high or stays low, within the Learner Lab
instance limit, so that it handles more load without a human starting nodes.

## Requirements

### Requirement: Scale up on p99 latency
The store SHALL add one shard when the p99 latency chosen in the scaling ADR stays above its scale-up threshold for
the duration that ADR sets. The decision SHALL NOT use CPU.

#### Scenario: Load drives p99 above the threshold
- **WHEN** load keeps the watched p99 above the scale-up threshold for longer than the scale-up duration, and the store has fewer shards than its maximum
- **THEN** one shard is added, without a human starting any node

#### Scenario: Short spike
- **WHEN** the watched p99 goes above the threshold for less than the scale-up duration and then falls again
- **THEN** no shard is added

#### Scenario: Slow requests in a quiet store
- **WHEN** the watched p99 is above the scale-up threshold, but each minute has fewer requests than the minimum traffic the scaling ADR sets
- **THEN** no shard is added, and those minutes count as quiet for a scale-down

#### Scenario: CPU alone does not scale
- **WHEN** the nodes' CPU is high but the watched p99 stays below the scale-up threshold
- **THEN** no shard is added

### Requirement: Scale down after a quiet period
The store SHALL remove one shard when the watched p99 stays below the scale-down threshold for the N minutes set in
the scaling ADR. A shard SHALL be removed only after its records have moved to the remaining shards, as the
rebalancing rules set.

#### Scenario: Load stays low
- **WHEN** the store has more shards than its minimum and the watched p99 stays below the scale-down threshold for N minutes
- **THEN** one shard is removed, and no record is lost

#### Scenario: Load goes up during the quiet period
- **WHEN** the watched p99 rises above the scale-down threshold before N minutes have passed
- **THEN** no shard is removed

### Requirement: Scaling bounds
The number of shards SHALL stay between the minimum and the maximum set in the capacity ADR. The total number of
EC2 instances in the account SHALL never go above 9, also while the YCSB client runs.

#### Scenario: Already at the maximum
- **WHEN** the store runs its maximum number of shards and the watched p99 stays above the scale-up threshold
- **THEN** no shard is added, and the instance count stays at or under 9

#### Scenario: Already at the minimum
- **WHEN** the store runs its minimum number of shards and the watched p99 stays low
- **THEN** no shard is removed

### Requirement: One scaling action at a time
A new scaling action SHALL NOT start while a shard is being added or removed or its records are moving, nor during
the cooldown the scaling ADR sets after the last action.

#### Scenario: High latency during a migration
- **WHEN** the watched p99 stays above the threshold while records are still moving to a newly added shard
- **THEN** no second shard is added until the move is done and the cooldown has passed

### Requirement: New nodes join and take traffic
The nodes of an added shard SHALL get their shard ID, role and leader address without manual steps, register with the
coordinator, and start handling requests for the keys they own once those keys have been copied to them.

#### Scenario: Added shard handles traffic
- **WHEN** a shard is added while clients keep reading and writing
- **THEN** its replicas register with the coordinator, the shard joins the ring, and after the copy its leader handles writes and its replicas handle reads for the keys it owns

### Requirement: Scaling actions are recorded
Every scaling action SHALL be visible afterwards: when it started, whether it added or removed a shard, which shard,
the metric value that caused it, and when the new shard took traffic or the removed shard's nodes stopped.

#### Scenario: Looking back at a scale-up
- **WHEN** the store is checked after a scale-up
- **THEN** the logs and metrics show the time of the action, the shard added, the p99 value that triggered it, and the time the shard started handling traffic
