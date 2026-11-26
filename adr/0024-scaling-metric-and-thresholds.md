# ADR 0024: Scaling metric and thresholds

## Context

M5 asks for a scaling rule on p99 latency, not on CPU: add a shard when p99 is above a threshold, and remove one when
it stays below for N minutes. [ADR 0022](0022-capacity-within-instance-limit.md) allows 1 or 2 shards, and
[ADR 0023](0023-autoscaling-mechanism.md) puts the rule in two CloudWatch alarms.

What we know about p99:
- The SLO is 100 ms for reads and writes on the coordinator ([ADR 0014](0014-slo-values.md),
  [ADR 0018](0018-read-latency-limit.md)). The latency alert fires after 5 minutes above it.
- Busy store (M3 benchmark, about 1,000 requests a second, 2 shards): read p99 about 15 ms, update p99 about 28 ms (26 to 34 ms between runs).
- Quiet store (about 4 reads a second): read p99 33 to 75 ms, because the first request after a pause can take more
  than 100 ms. So p99 can be higher when the store is quiet than when it is busy.
- Starting `shard-b` takes about 1 to 2 minutes, and then about half of the records move.

## Alternatives considered

Which p99:
- **The coordinator's calls to each shard.** Rises when a shard is slow, which a new shard fixes.
  However, that brings lots of new changes, and most importantly that is not what clients feel. Rejected.
- **The replicas' own p99.** Leaves out the network and the coordinator, so it can stay low while clients wait. Rejected.
- **The coordinator's p99.** It already exists and it is what clients feel. 
  However, it also grows when the coordinator itself is the limit, and then a new shard does not help.

Thresholds:
- **Scale up near the SLO (above 90 ms for 5 minutes).** Fewer actions, but the SLO breaks while `shard-b` starts and the records move. Rejected.
- **Scale up early (above 40 ms for 2 minutes).** Busy minutes for writes are close to 40 ms, so it could scale up with nothing wrong. Rejected.
- **Scale up above 60 ms for 3 minutes, down below 30 ms for 15 minutes.**

## Decision

The rule watches **the coordinator's p99, the highest of its operations** (read, exists, create, update, delete), one value per minute.

- **Scale up:** p99 above **60 ms** in **3 minutes in a row**. 40 ms below the SLO leaves time to start `shard-b`
  and move the records, and 3 minutes are shorter than the latency alert's 5, so scaling starts first.
- **Scale down:** p99 below **30 ms** for **15 minutes in a row**. Half of 60 ms, so p99 doesn't jump back over
  60 ms right after `shard-b` is removed, and 15 minutes so a short pause in traffic doesn't move records back.
- **Cooldown:** no new action for **10 minutes** after the last one has finished, so the store settles after a
  migration.
- **Minimum traffic:** a minute counts toward a scale-up only with at least **600 requests** (10 a second), more than
  twice the quiet traffic of ADR 0018, so slow first requests in a quiet store don't count as load. A minute with
  less traffic, or none, counts as quiet for a scale-down.

## Consequences

- The M4 latency alerts stay as they are (100 ms for 5 minutes).
- If the coordinator is the limit, a scale-up won't lower p99. The final benchmark will show it, and the result is accepted.
- The numbers come from the M3 benchmark with 2 shards. With 1 shard p99 is higher under the same load. 
  They are checked again after the scale test on AWS, as ADR 0018 did for reads.
- Both alarms are in `cfn/margosha-app.yaml`. No instance is replaced.
