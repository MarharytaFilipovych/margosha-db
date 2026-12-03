# M5 benchmark results

The benchmark ran on 2026-12-03, from 10:19 to 14:09 UTC, on version `c95691d`, as [procedure.md](procedure.md)
describes. All times are UTC.
The dashboard screenshots show local time (UTC+2), so 12:30 on them is 10:30 here.

**Words used here:**
- **ops/s:** operations a second. **Throughput** is how many operations a second the store really handled.
- **p99:** 99 out of 100 requests were faster than this time. p95 is the same for 95 out of 100.
- **avg:** the average time of a request.
- **Target:** the rate YCSB tried to send. **Reached:** the rate it really got.
- **Migration:** copying records to the shard that owns them now, after a shard is added or removed.
- **W=2:** a write counts as done only when the leader and one follower have it.

**In short:**
- **Autoscaling worked in every phase.** The store added `shard-b` under load, and removed it 15 quiet minutes after
  the load ended, 3 times each. Records were copied both ways while the load ran.
  A 1-minute spike did not add a shard, and a 10-minute spike did.
- **The store is much slower than in M3.** The M2-comparable runs reached 63 ops/s on 2 shards.
  M3 reached 1,015 ops/s on the same kind of nodes and the same 2 shards.
  A read's p99 was 310 ms (M3: 15 ms), and about 0.6% of the operations failed.
  The numbers show that the coordinator stops answering for seconds at a time.
  The exact cause needs more investigation.
- **Two bugs in the test tools were found and fixed during the run.** In a load, a YCSB thread stops for good after
  one failed insert. And YCSB 0.17 crashes at very low rates.

The YCSB outputs, the CloudWatch exports and the charts are in [raw/](raw). The screenshots are in [images/](images).

## Starting state

At 10:19 the store ran 1 shard: `shard-a` with 3 replicas in the ring, and `shard-b`'s 3 nodes stopped.
There were 8 instances, the bench client included. Every running node had at least 195 CPU credits.

![Starting state](images/02-start-state-and-instances.png)

![Starting credits](images/02-start-credits.png)

The store was emptied as in step 3. All 3 replicas came back, registered, with `lastVersion` 0.

![Store emptied](images/03-store-emptied.png)

## The load

Scaling was paused during the load. So the load ran on 1 shard and could not add a shard.

| | M3 | M5 |
|---|---|---|
| Records | 100,000 | 100,000 |
| Time | 174 s | 1,297 s |
| Inserts a second | 574 | **77** |
| Insert avg / p95 / p99 | 13.8 / 23.8 / 40.2 ms | **103 / 196 / 305 ms** |
| Failed | 0 | 1 insert got a 503, and its retry was saved |

All 100,000 records arrived. YCSB counted `Return=OK, 100000`, and `shard-a`'s leader counted 100,000.

![Load output](images/04-load-output.png)

![Insert counts](images/04-load-insert-counts.png)

![Records after the load](images/04-records-after-load.png)

This was the third load. The first two stopped early, at 75,442 and then at 34,207 records.
In both, an insert got a `503`, because the leader answered after the coordinator's 2-second limit.
YCSB then stopped that thread for good. The fix is in [What went differently](#what-went-differently).

## Capacity of one shard (step 5)

Scaling was still paused. 5 steps of 2 minutes each, on 1 shard:

| Target (ops/s) | Reached | Read p99 | Update p99 | Failed |
|---|---|---|---|---|
| 20 | 19.8 | 255 ms | 287 ms | 0 |
| 40 | 39.5 | 480 ms | 660 ms | 0 |
| 80 | 79.0 | 452 ms | 715 ms | 0 |
| 160 | 45.7 | 486 ms | 727 ms | 112 |
| 320 | 47.1 | 522 ms | 524 ms | 112 |

The procedure's rule for C asks for a p99 under 60 ms. **No step met it, not even 20 ops/s.**
One shard kept up with its target up to 80 ops/s. Above that it fell to about 46 ops/s, and some requests failed.
C was set to 40, in the middle of what one shard can do.
p99 was far above 60 ms at any rate, so the scale-up alarm could fire at any rate above 10 ops/s.
Below that rate a minute has fewer than 600 requests, and the alarm ignores it.
So the phases added a shard earlier than planned.

![Capacity steps 1 to 4](images/05-capacity-steps-1-4.png)

![Capacity step 5](images/05-capacity-step-5-and-table.png)

![C set and scaling on](images/05-c-set-and-scaling-on.png)

## Phase 1: gradual load increase

6 steps of 5 minutes, from 11:00:40 to 11:31:09, then no load.

| Step | Target (ops/s) | Reached | Read p99 | Update p99 | Failed | Shards |
|---|---|---|---|---|---|---|
| 1 | 20 | 19.9 | 145 ms | 249 ms | 0 | 1 |
| 2 | 30 | 29.9 | 525 ms | 1,701 ms | 34 | 1 → 2 |
| 3 | 40 | 39.8 | 349 ms | 529 ms | 0 | 2 |
| 4 | 50 | 49.8 | 402 ms | 733 ms | 0 | 2 |
| 5 | 60 | 59.6 | 388 ms | 553 ms | 0 | 2 |
| 6 | 80 | 68.0 | 325 ms | 447 ms | 128 | 2 |

**The shard was added already in step 1**, at 20 ops/s, because p99 was above 60 ms from the start:
- 11:05:25 `start-nodes`, after 3 minutes above 60 ms.
- 11:06:27 `add-shard`. The 3 replicas of `shard-b` started and registered in about 1 minute.
- 11:06:27 to 11:09:18: the migration copied 47,225 records to `shard-b`, while the load ran.
- 11:09:27 `finish`.

The 34 failed updates of step 2 came during that copy.
On 2 shards the store kept up with its target up to 60 ops/s.
At 80 ops/s it reached only 68, and 128 operations failed.
The scale-up alarm stayed `ALARM` until the load stopped.
The store already had its maximum of 2 shards, so the Lambda did nothing.

The failures were of two kinds:
- "Write N was stored by the leader but not confirmed by 1 follower(s) in time; its outcome is unknown" (503).
  The leader didn't get a follower's answer within 1 second, so the write was not confirmed (W=2).
  The record is on the leader, so the store honestly says it doesn't know if the write counts.
- "I/O error … Request cancelled" or "… null". The coordinator did not answer within YCSB's 10 seconds.

**The shard was removed** 16 minutes after the load stopped at 11:31:09:
- 11:47:19 `remove-shard`, after 15 quiet minutes.
- 11:47:19 to 11:48:07: the migration copied the 47,225 records back to `shard-a`.
- 11:48:27 `stop-nodes`, after the copy had ended. At 11:49:55 all 3 nodes were stopped.

![Gradual steps 1 to 5](images/06-gradual-steps-1-5.png)

![Gradual step 6](images/06-gradual-step-6-and-table.png)

![Scale-up in the second window](images/06-w2-scale-up.png)

![End of the load in the second window](images/06-w2-load-end.png)

![Scale-down in the second window](images/06-w2-scale-down.png)

![Failure counts](images/06-gradual-failure-counts.png)

![Failure messages](images/06-gradual-failure-messages.png)

The phase's CloudWatch charts. The red lines are the scaling steps, and the grey lines are the rate changes:

![Gradual latency](raw/20261203T110040Z-gradual/latency.png)

![Gradual throughput](raw/20261203T110040Z-gradual/throughput.png)

## Phase 2: sudden spike

With C = 40, the planned base rate of 0.5C (20 ops/s) would have added a shard by itself, as in phase 1.
So the base rate was set to 5 ops/s, which the alarm ignores (under 600 requests a minute).
The spikes were set to 80 ops/s, which is about all that 1 shard can handle.
The steps: 5 ops/s for 5 minutes, 80 for 1 minute, 5 for 5 minutes, 80 for 10 minutes, and 5 for 5 minutes.

**The first try (12:06 to 12:17) did not test the 1-minute spike.**
YCSB 0.17 crashed after 1 second in every 5 ops/s step (see [What went differently](#what-went-differently)).
So the two spikes ran almost one after the other, as one 80 ops/s stretch from 12:06:09 to 12:17:30.
It still showed a shard being added under a long spike:
- 12:11:27 `start-nodes`. At 12:14:59 `shard-b` was in the ring, and its migration was running.
- 12:16:27 `finish`. The store reached 53 of 80 ops/s, and 483 operations failed.

![First try](images/07-spike-first-try-output.png)

![YCSB crash](images/07-spike-first-try-ycsb-crash.png)

**The redo (13:42 to 14:09), after the fix, ran as planned:**

| Step | Target (ops/s) | Reached | Read p99 | Update p99 | Failed | Shards |
|---|---|---|---|---|---|---|
| 1 | 5 | 5.0 | 73 ms | 62 ms | 0 | 1 |
| 2 | **80 for 1 minute** | 78.7 | 614 ms | 841 ms | 0 | 1 |
| 3 | 5 | 5.0 | 592 ms | 564 ms | 0 | 1 |
| 4 | **80 for 10 minutes** | 51.8 | 521 ms | 1,434 ms | 376 | 1 → 2 |
| 5 | 5 | 5.0 | 199 ms | 201 ms | 20 | 2 |

- **The 1-minute spike did not add a shard.** It touched at most 2 minutes, and the alarm needs 3 in a row above
  60 ms. The second window showed the scale-up alarm `OK` from 13:50 to 13:58.
- **The 10-minute spike did.** It started at 13:53:54. `start-nodes` came at 13:58:25, 4.5 minutes in.
  `add-shard` came at 14:00:27.
  The migration copied 47,225 records from 14:00:27 to about 14:04, and `finish` came at 14:04:26.
- During that spike the store reached only 52 of 80 ops/s, and 376 operations failed.
  Most of them failed while `shard-b` was being added and its records copied.
- Even at 5 ops/s on 1 shard, p99 was 62–73 ms.
  With M3's code, the same nodes had a p99 of 15–28 ms at 1,000 ops/s.

![Spike redo start](images/07b-spike-redo-start.png)

![Spike redo steps 1 and 2](images/07b-spike-redo-steps-1-2.png)

![Spike redo steps 3 to 5](images/07b-spike-redo-steps-3-5-and-table.png)

![Spike latency](raw/20261203T134240Z-spike/latency.png)

![Spike throughput](raw/20261203T134240Z-spike/throughput.png)

## Phase 3: sustained high load

60 ops/s for 30 minutes, from 12:17:35 to 12:47:43. It came right after the first spike try, so it ran on 2 shards.

| Target (ops/s) | Reached | Read avg / p99 | Update avg / p99 | Failed |
|---|---|---|---|---|
| 60 | 42.9 | 81 / 478 ms | 188 / 802 ms | 1,910 (2.5%) |

The store kept 2 shards for the whole phase, and no shard was removed.
In the last 10 to 15 minutes of the phase another YCSB client sent extra load at the same time.
So the 42.9 ops/s and the 1,910 failures come partly from that extra load.
The store did a bit better at 60 ops/s on 2 shards than these numbers show.

![Sustained phase](images/07-sustained-output.png)

![Sustained latency](raw/20261203T121735Z-sustained/latency.png)

![Sustained throughput](raw/20261203T121735Z-sustained/throughput.png)

## The M2-comparable runs

Workload A, 8 threads, no rate limit, on 2 shards, from 12:52 to 13:11.
**Each run had 20,000 operations, not M2's 200,000.**
At this store's speed, 200,000 operations would take about 40 minutes a run, and the lab session didn't have 2 more
hours. The comparison below is about speed and request times, and these don't depend on the number of operations.

| Run | Throughput | Read avg | Read p95 | Read p99 | Update avg | Update p95 | Update p99 | Failed |
|---|---|---|---|---|---|---|---|---|
| 1 | 60.6 ops/s | 51.2 | 181.8 | 309.8 | 107.0 | 302.8 | 497.4 | 112 |
| 2 | 64.4 ops/s | 42.9 | 153.3 | 305.4 | 94.9 | 265.0 | 494.8 | 115 |
| 3 | 62.7 ops/s | 54.2 | 160.8 | 317.7 | 88.7 | 212.2 | 361.0 | 112 |
| **Median** | **62.7 ops/s** | **51.2** | **160.8** | **309.8** | **94.9** | **265.0** | **494.8** | **112** |

The times are in ms. The 3 runs give almost the same numbers, so the median (the middle value) sums them up well.

![Before the runs](images/08-state-before-m2-runs.png)

![Run 1](images/08-m2-run1.png)

![Run 1 failures](images/08-m2-run1-failures.png)

![Run 2](images/08-m2-run2.png)

![Run 3](images/08-m2-run3.png)

![After the runs](images/08-credits-and-state-after-m2-runs.png)

### Compared with M2 and M3

| | M2 | M3 | M5 | M5 against M3 |
|---|---|---|---|---|
| Nodes | coordinator + 2 shards of 1 | coordinator + 2 shards of 3 | coordinator + 2 shards of 3 | same |
| Throughput | 1,531 ops/s | 1,015 ops/s | 62.7 ops/s | **16 times lower** |
| Read avg | 4.3 ms | 3.73 ms | 51.2 ms | 14 times higher |
| Read p99 | 21.6 ms | 14.56 ms | 309.8 ms | 21 times higher |
| Update avg | 6.0 ms | 11.88 ms | 94.9 ms | 8 times higher |
| Update p99 | 29.2 ms | 28.27 ms | 494.8 ms | 18 times higher |
| Failed | 0 | 0 | 0.56% | |

The M2 and M3 numbers come from [M3's results](../../m3/benchmark/results.md).
M3 already explains why it was slower than M2: each write waits for a follower to confirm it (W=2).

**M5 ran on the same kind of nodes as M3, with the same 2 shards of 3 replicas and the same W=2.**
Its CPU credits stayed high: the lowest node still had 143 at the end.
So the difference doesn't come from the machines or from how the nodes are set up.
It comes from code added in M4 or M5, and the exact cause is not known yet. What the run shows about it:
- **The coordinator stops answering for seconds at a time.**
  Almost every failure in the M2-comparable runs was a timeout after 5 to 10 seconds ("Request cancelled" or "null").
  That happened at only 8 threads and 63 ops/s.
  On the dashboard, the "Coordinator latency" panel has p50 and p99 spikes of more than a minute.
- **These stops also lower the throughput.** With 8 threads, the throughput is about 8 divided by the average time
  of a request. 8 / 73 ms gives about 110 ops/s, but the store reached only 63.
  In each run, about 112 operations held a thread for about 9.4 seconds before they failed.
  That is about 1,050 of the 2,560 thread-seconds of a run, so about 40% of the time.
- **The store is slow even without load.** At 5 ops/s, p99 was 62–73 ms. M3 had 15 ms at 1,000 ops/s.
- **The replicas are much faster than the coordinator.** Their p99 stayed mostly under 500 ms, with short spikes up
  to 2 s, and their p50 mostly under 100 ms.
  At the same time the coordinator's p99 went over a minute ([dashboard](#the-whole-benchmark-on-the-dashboard)).
  So most of the time is lost in the coordinator, or between the coordinator and the replicas.

**The exact cause of this slowdown needs more investigation.**
When it is found and fixed, the benchmark will be run again, and this file will compare both runs.

## Shard removed after the runs

The last M2 run ended at about 13:11. The shard was removed 16 minutes later:
- 13:27:19 `remove-shard`, and the migration copied the 47,225 records back.
- 13:29:28 `stop-nodes`.

![Scale-down after the runs](images/08-w2-scale-down-after-m2-runs.png)

## The nodes after the benchmark

No node logged an error or ran out of memory. Each follower had all of its leader's entries.
`lastVersion` was 243,475 on all 3 replicas of `shard-a`, and 49,472 on all 3 of `shard-b`.

![Node check](images/09-node-check.png)

After the bench client was turned off, a record was written and read back, so the store still worked.

![Record after the benchmark](images/12-record-after-benchmark.png)

![Export](images/11-export.png)

## Alerts and proposals

The latency alerts (`create-p99`, `read-p99`, `update-p99`) and the `availability` alert fired several times during
the phases. For each one, the ops agent sent a proposal by itself.
For example, "Proposal: scale_up" for the `update-p99` alert at 10:55:50, during the capacity test, while scaling was
paused. Later proposals were `no_action`, because the store was already adding a shard, already had 2, or was in the
10-minute pause after a change.
The `coordinator-down` alert at 14:18 came when the lab session ended and stopped all the instances.

![Inbox](images/inbox-alerts-and-proposals.png)

## The whole benchmark on the dashboard

These panels show 10:20 to 14:35 UTC (12:20 to 16:35 local time).

![Scaling panels](images/dashboard-scaling-panels.png)

![Records per replica](images/dashboard-records-per-replica.png)

![Coordinator latency](images/dashboard-coordinator-latency.png)

![Coordinator throughput](images/dashboard-coordinator-throughput.png)

![Lag and requests per shard](images/dashboard-lag-and-requests-per-shard.png)

![Coordinator errors](images/dashboard-coordinator-errors.png)

![Replica errors](images/dashboard-replica-errors.png)

![Replica throughput](images/dashboard-replica-throughput.png)

![Replica p99](images/dashboard-replica-p99.png)

![Cluster health](images/dashboard-cluster-health.png)

## What went differently

**1. The load stopped early twice.** In a load, a YCSB thread whose insert fails stops for good.
The first load wrote 75,442 records, after 4 inserts got a `503`.
The second load tried failed inserts again, but wrote only 34,207.
The `503` inserts had in fact been saved. So each retry got `409 already exists`, the binding called that an
error, and the threads stopped anyway.
Fixed in `c95691d`: the load tries a failed insert again up to 5 times, and the YCSB binding counts an insert answered
with `409` as saved. YCSB inserts every key only once, so `409` can only mean that an earlier try was saved.

**2. YCSB 0.17 crashes at very low rates.** YCSB shares the target rate between its threads.
At 5 ops/s on 16 threads, each thread waits about 3.2 seconds between its operations.
Counted in nanoseconds, that number is too big for a Java `int`.
It turns negative, and every thread fails with `bound must be positive`.
Fixed in `run-phase.sh`: a step with a rate lower than the number of threads uses as many threads as its rate.

**3. The spike phase used fixed rates:** 5 ops/s as the base and 80 ops/s for the spikes, instead of 0.5C and 3C.
That's because p99 was above 60 ms at any rate (see [phase 2](#phase-2-sudden-spike)).

**4. The M2-comparable runs had 20,000 operations,** not 200,000 (see [above](#the-m2-comparable-runs)).

**5. The scaling Lambda logged `finish` twice** for two of the added shards (12:16:27 and 12:16:52, 14:04:26 and
14:04:28). Most likely two runs of the Lambda met: the one started every minute and the one started by the alarm.
It changed nothing, because both found the same finished change.

**6. The laptop's connection dropped several times** (`client_loop: send disconnect: Connection reset`).
The phases kept running, because they were started with `nohup` on the bench client.
