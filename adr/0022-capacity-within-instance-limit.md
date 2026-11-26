# ADR 0022: Capacity within the instance limit

## Context

M5 asks the store to add a shard when it is slow and remove one when it is quiet. The Learner Lab allows 9
instances, and stopped ones count too.

Today the stack runs 7 nodes: the coordinator and 2 shards of 3 replicas (N = 3, W = 2, R = 2, [ADR 0007](0007-n-w-r-values.md)).
The YCSB client makes 8, and the M5 benchmark needs it while scaling. So only 1 instance is free. A new shard of 3
replicas needs 3, so it does not fit.

## Alternatives considered

- **Start with 1 shard, grow to 2.** The stack starts with the coordinator and shard A (4 nodes, 5 with YCSB). A
  scale-up adds shard B with 3 replicas (7 nodes, 8 with YCSB). Every shard keeps N = 3, W = 2, R = 2, so the
  replication and quorum code does not change. However, the store starts smaller than in M2 to M4, and a scale-up moves
  about half of the keys, not a third.
- **Keep 2 shards, add a shard with 1 replica.** 8 nodes, 9 with YCSB, exactly at the limit. The added shard has no
  copy, so a failed node loses the records moved there. N, W and R would have to differ per shard: one shared setting
  today in `ReplicationProperties`, the read quorum in `QuorumReader`, the replica limit in `ReplicaSet`, the leader's
  wait for follower acks, the expected replicas of [ADR 0019](0019-expected-replicas.md), and the lag alarms.
  Rejected.
- **Every shard has 2 replicas.** 2 shards of 2 at the start, 3 of 2 at the maximum (7 nodes, 8 with YCSB). One
  shared setting is enough, but it changes ADR 0007. With N = 2, R + W > N forces W = 2 or R = 2, so one replica down
  stops all writes or all reads of its shard. Rejected.
- **Add followers instead of shards, or use a bigger instance type.** More followers go over 9 instances, and neither
  is related to the shard rebalancing or the "new nodes join" concept. Rejected.

## Decision

The store runs **1 to 2 shards, each with 3 replicas** (N = 3, W = 2, R = 2, as in ADR 0007).

- **Minimum: 1 shard** (`shard-a`). The stack starts with it, and scale-down never removes it.
- **Maximum: 2 shards** (`shard-a` and `shard-b`). Scale-up adds `shard-b`, scale-down removes it.
- **Placement** stays as in M3: each shard has replicas in both private subnets, and the two leaders are in
  different subnets. `shard-a`: leader and replica 3 in subnet A, replica 2 in subnet B. `shard-b`: leader and
  replica 3 in subnet B, replica 2 in subnet A.

Instances in every state:
- 1 shard: 4, or 5 with YCSB.
- While `shard-b` starts or stops, and with 2 shards: at most 7, or 8 with YCSB.
- A stopped `shard-b` node counts too, so the count is the same whether its nodes are stopped or terminated.
The total never goes above 8, so 1 instance is always free under the limit of 9.

## Consequences

- No change to replication, quorums or the replica limit. Every shard is as durable as in M3.
- A scale-up moves about 50% of the records to `shard-b` (ADR 0005 shows a 52.8% to 47.2% split for 2 shards). This
  is the largest move a ring change can cause, so it is a good test of the migration, but it takes longer than adding
  a third shard would.
- The store can only grow once. Under load that 2 shards can't handle, autoscaling stops at the maximum, and the
  scaling ADR must say what happens then.
- The final benchmark is compared with M2 while the store runs 2 shards, because M2 also had 2 shards. M2's shards
  were single nodes with no replicas, so the cost of replication still shows in the M5 numbers.
- The M3 and M4 checks that assume 2 shards at the start (for example 6 registered replicas after a deploy) must be
  run after a scale-up, or read with 1 shard.
