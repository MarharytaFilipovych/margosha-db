# Autoscaling: how the store adds and removes a shard

This page describes how M5 adds `shard-b` when the store is slow and removes it when the store is quiet. The decisions
behind it:
- [ADR 0022](../adr/0022-capacity-within-instance-limit.md): 1 to 2 shards, each with 3 replicas.
- [ADR 0023](../adr/0023-autoscaling-mechanism.md): a Lambda function starts and stops `shard-b`'s stopped nodes.
- [ADR 0024](../adr/0024-scaling-metric-and-thresholds.md): the p99 rule and its numbers.

How the records move when `shard-b` joins or leaves is in [rebalancing.md](rebalancing.md).

## The rule

The rule watches **the coordinator's p99, the highest of its five operations** (create, read, exists, update,
delete), one value per minute. It never looks at CPU.

| What | Value | Why (ADR 0024) |
|---|---|---|
| Scale up | p99 above **60 ms** in **3 minutes in a row** | 40 ms below the 100 ms SLO, so there is time to start `shard-b` and move the records. 3 minutes is shorter than the latency alert's 5, so scaling starts first. |
| Scale down | p99 below **30 ms** for **15 minutes in a row** | Half of 60 ms, so p99 doesn't jump back over 60 ms right after `shard-b` leaves. 15 minutes, so a short pause in traffic doesn't move records back. |
| Minimum traffic | at least **600 requests** in the minute (10 a second) | A quiet store has slow first requests (M3: p99 33 to 75 ms at 4 reads a second). A minute with less traffic doesn't count toward a scale-up, and counts as quiet for a scale-down. |
| Cooldown | **10 minutes** after the last action finished | The store settles after a migration before the next action. |
| Shards | **1 to 2** (`shard-a` always, `shard-b` when needed) | ADR 0022: a third shard of 3 replicas doesn't fit in 9 instances. |

## The two alarms

The rule lives in two CloudWatch alarms in `cfn/margosha-app.yaml`: `margosha-app-scale-up` and
`margosha-app-scale-down`. They send to their own SNS topic, `margosha-app-scaling`, which only calls the Lambda. They
send no e-mail.

Both alarms compute the same value each minute with metric math:
1. `p99`: the highest of the five `margosha.requests.percentile.value` metrics of the coordinator (`role=coordinator`,
   `phi=0.99`).
2. `requests`: the sum of the five `margosha.requests.count` metrics of the coordinator.
3. The value the alarms watch: `IF(requests >= 600, p99, 0)`. A minute with fewer than 600 requests gives 0.

So:
- The scale-up alarm fires when this value is above 60 in 3 minutes out of 3. A minute with no data does not count
  as high.
- The scale-down alarm fires when it is below 30 in 15 minutes out of 15. A minute with no data counts as low.

The alarms check the coordinator's metrics only. The replicas' own latency, which the coordinator also sends, has
`role=leader` or `role=follower`, so it is not part of the rule.

## The scaling Lambda

Code: [lambdas/scaling/scaling.py](../lambdas/scaling/scaling.py). Python 3.12, runs as `LabRole`.

It runs when a scaling alarm fires (through the topic), and once a minute (an EventBridge schedule). The minute runs
finish the steps that take longer than one run: nodes starting, replicas registering, records moving.

Each run:
1. Reads the state:
   - the pause flag and the last action, from SSM Parameter Store
   - the state of `shard-b`'s 3 nodes, from EC2
   - whether `shard-b` is in the ring, how many of its replicas registered, and whether a migration runs. The
     coordinator is in the VPC, so the Lambda asks it through SSM Run Command (`curl` on the coordinator, on
     `GET /ring` and `GET /migration`).
   - the state of the two scaling alarms, and whether any node-down alarm fires, from CloudWatch
2. Decides one step.
3. Does it, and writes one log line.

It keeps nothing in memory between runs. What it needs to remember is in two SSM parameters:
- `/margosha/scaling/last-action`: the last action (`scale-up` or `scale-down`), its time, whether it finished, and
  its trace ID. The cooldown is counted from it.
- `/margosha/scaling/paused`: `true` while the pipeline deploys.

### Adding `shard-b` (scale up)

| Run | What the Lambda sees | What it does |
|---|---|---|
| 1 | The scale-up alarm fires, `shard-b` is not in the ring, no cooldown | Starts the 3 nodes and saves "scale-up started" |
| 2 to 3 | The nodes are starting, or fewer than 3 replicas registered | Waits |
| about 3 | All 3 replicas registered in the last 30 s (a stopped node doesn't count) | Tells the coordinator `PUT /ring/shards/shard-b`. The coordinator clears `shard-b`'s old data, adds it to the ring, and starts the migration |
| next ones | A migration runs | Waits |
| last | `shard-b` is in the ring and no migration runs | Saves "scale-up finished". The cooldown starts |

A node gets its shard ID, role and leader IP from its EC2 tags when it starts, as in M3. Its replicas register with
the coordinator on their own. `shard-b` is an extra shard, so it joins the ring only when the Lambda adds it.

### Removing `shard-b` (scale down)

| Run | What the Lambda sees | What it does |
|---|---|---|
| 1 | The scale-down alarm fires, `shard-b` is in the ring, no node-down alarm, no cooldown | Tells the coordinator `DELETE /ring/shards/shard-b` and saves "scale-down started". `shard-a`'s leader starts copying `shard-b`'s records |
| next ones | A migration runs | Waits. The nodes keep running, because the copy reads from them |
| last | `shard-b` is out of the ring and no migration runs | Stops the 3 nodes and saves "scale-down finished". The cooldown starts |

So `shard-b`'s nodes stop only after its records moved to `shard-a`.

### When the Lambda waits

- **During a deploy:** the pipeline sets `/margosha/scaling/paused` to `true` before it deploys, and back to `false`
  at the end, also when the deploy fails.
- **During a migration:** one action at a time.
- **During the cooldown:** 10 minutes after the last action finished.
- **At the minimum:** the scale-down alarm fires but only `shard-a` runs.
- **At the maximum:** the scale-up alarm fires but `shard-b` is already in the ring.
- **While a node-down alarm fires** (`margosha-app-<node>-down`): no scale-down, because moving all records to a
  shard with a node down is not safe.

`shard-b`'s nodes that run while `shard-b` is not in the ring (after a fresh deploy, when CloudFormation starts
every node) are idle, so the Lambda stops them.

## Instances in every state

The lab allows 9 instances, and stopped ones count too. `shard-b`'s 3 nodes always exist, stopped or running.

| State | Running | Counted for the limit of 9 | With the YCSB client |
|---|---|---|---|
| 1 shard (`shard-b` stopped) | 4 | 7 | 8 |
| `shard-b` starting, copying or stopping | 7 | 7 | 8 |
| 2 shards | 7 | 7 | 8 |

The count never goes above 8, so 1 instance is always free (ADR 0022).

## What is recorded

**Every run of the Lambda writes one log line** to `/aws/lambda/margosha-app-scaling`, for example:

```json
{"time": "2026-11-28T12:00:00+00:00", "traceId": "3f1c9a2e4b7d4e1a9c3f2a8b6d0e5f71", "step": "start-nodes",
 "action": "scale-up", "shard": "shard-b", "reason": "the scale-up alarm fires, starting the nodes of shard-b",
 "alarm": "Threshold Crossed: 3 datapoints [72.5, 66.1, 61.8] were greater than the threshold (60.0).",
 "inRing": false, "nodes": ["stopped", "stopped", "stopped"], "migrationRunning": false}
```

- `traceId` is the same in every step of one action (start the nodes, add the shard, finish). The Lambda sends it to
  the coordinator as `X-Trace-Id`, so the coordinator's log lines about the add or remove carry it too.
- `alarm` holds the p99 values that made the alarm fire.
- The time the shard started taking traffic is the `finish` line of a scale-up. The time the nodes stopped is the
  `stop-nodes` line of a scale-down.

**The coordinator sends these metrics** every minute, so the dashboard and the benchmark show the scaling over time:
- `margosha.cluster.shards`: the shards in the ring (1 or 2).
- `margosha.cluster.nodes`: the coordinator and the replicas of the shards in the ring that registered in the last
  30 s (4 or 7 when every node is up).
- `margosha.migration.running`, `margosha.migration.copied` and `margosha.migration.left` (see
  [rebalancing.md](rebalancing.md)).

To follow the Lambda's log (the same command on Windows and macOS):

```bash
aws logs tail /aws/lambda/margosha-app-scaling --follow --region us-east-1
```

## The pipeline

- The check job runs the Lambda's tests (`python -m unittest discover -s lambdas/scaling`).
- The deploy job:
  - zips `scaling.py` and uploads it to `s3://<bucket>/releases/<version>/scaling.zip`, next to the jars
  - passes that key to the stack as `ScalingCodeKey`
  - waits up to 20 minutes while a scaling action is not finished or records are moving, and fails before it reboots
    any node if that doesn't end
  - then pauses scaling, checks once more after a minute, and turns scaling on again at the end
  - reboots `shard-b`'s running nodes like the others, and leaves its stopped or stopping nodes alone. They run the
    new version when the Lambda starts them, because a node downloads the version in its tags on every start
  - waits until each node it rolled out answers `/actuator/info` with the new version and `/actuator/health` with
    `UP`. It asks them from the coordinator through SSM Run Command. A version from before M5 has no such endpoint, so
    on a rollback to it the pipeline reads the node's console output, as before
  - waits for `shard-b`'s replicas to register only when its nodes run

If the coordinator can't be asked about a migration (it is down, or it runs a version from before M5), the deployment goes
on with a warning. Otherwise, a broken coordinator could not be repaired by a deployment. A copy that was running starts
again after the restart.

On the very first deploy the bucket doesn't exist yet, so the stack is created without the Lambda
(`ScalingCodeKey` empty). The next deploy creates it, and until then `shard-b`'s nodes run idle.

## The tests

The decision part is tested with fake EC2, SSM and CloudWatch clients in
[lambdas/scaling/test_scaling.py](../lambdas/scaling/test_scaling.py). The 3-minute and 15-minute windows and the
600-requests guard are in the alarms, so in these tests "a long high p99" is the scale-up alarm in ALARM, and "a
short spike" is that alarm still OK.

| What is checked | Test |
|---|---|
| A long high p99 starts `shard-b`'s nodes | `test_long_high_p99_starts_shard_b_nodes` |
| A short spike does not scale up | `test_short_spike_does_not_scale_up` |
| No scale-up at the maximum | `test_no_scale_up_at_maximum` |
| No scale-up during a migration | `test_no_scale_up_during_migration` |
| No scale-up during the cooldown, and one after it | `test_no_scale_up_during_cooldown`, `test_scale_up_once_cooldown_has_passed` |
| No scale-up during a deploy | `test_no_scale_up_during_deploy` |
| `shard-b` is added only when all 3 replicas registered | `test_shard_b_is_not_added_before_all_its_replicas_registered`, `test_shard_b_is_added_once_all_its_replicas_registered` |
| A scale-up finishes when the records are copied | `test_scale_up_finishes_when_records_are_copied` |
| 15 quiet minutes remove `shard-b` | `test_fifteen_quiet_minutes_remove_shard_b` |
| No scale-down at the minimum | `test_no_scale_down_at_minimum` |
| No scale-down while a node-down alarm fires | `test_no_scale_down_while_node_down_alarm_fires` |
| The nodes stop only after the records moved | `test_nodes_are_not_stopped_while_records_move`, `test_nodes_stop_once_records_moved` |
| Idle `shard-b` nodes are stopped | `test_running_nodes_of_shard_outside_ring_are_stopped` |
| An action writes the log line with a trace ID and the alarm's values | `test_action_writes_log_line_with_trace_id_and_alarm_values` |
| Later steps keep the action's trace ID and send it to the coordinator | `test_later_step_of_action_keeps_its_trace_id_and_sends_it_to_coordinator` |

The coordinator's side is tested in Java:
- `ShardRegistryServiceTest.addingShardChangesActiveShardsAndNodesMetrics`: adding `shard-b` changes
  `margosha.cluster.shards` from 1 to 2 and `margosha.cluster.nodes` from 4 up.
- `ShardRegistryServiceTest.replicaThatStoppedRegisteringIsNotCounted` and
  `ShardRegistryServiceTest.replicaThatRegistersAgainIsCountedAgain`: `GET /ring` counts only running replicas.
- `ShardRegistryServiceTest.registeredReplicasIncludeExtraShardOutsideRing`: `GET /ring` lists `shard-b`'s replicas
  before `shard-b` is in the ring.
- `ExtraShardsReaderTest`: the coordinator reads the extra shards from SSM.

To run the Lambda's tests, from the repository root:

Windows PowerShell:
```powershell
python -m unittest discover -s lambdas/scaling -v
```

macOS/Linux:
```bash
python3 -m unittest discover -s lambdas/scaling -v
```

## Limits to know about

- **Two runs at the same time.** An alarm and the minute schedule can start the Lambda at almost the same moment.
  Both then see the same state and may do the same step twice. Every step can be done twice safely: starting running
  nodes or stopping the stopped ones changes nothing, and the coordinator answers 204 for a shard already added or
  already removed.
- **The coordinator is down.** The Lambda can't read the ring, so the run fails and nothing scales. Clients can't use
  the store then anyway (ADR 0023).
- **The store can grow only once.** At 2 shards a long high p99 changes nothing. The final benchmark shows what
  happens then.
