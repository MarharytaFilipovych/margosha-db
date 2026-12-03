# Scale-up test

This check shows that under load the store adds `shard-b` by itself.
The scale-up alarm fires ([ADR 0024](../../adr/0024-scaling-metric-and-thresholds.md): p99 above 60 ms in 3 minutes
in a row, with at least 600 requests in each), and the scaling Lambda starts `shard-b`'s nodes.
They register, `shard-b` joins the ring, its records are copied to it, and it takes traffic.
The instance count stays at or under 9.

Checked on 2026-12-02, version `1184706`. All times are UTC.
The helpers (`instances`, `records`, `steps`, `bench`, `$API`) come from [setup.md](setup.md).
The bench client was on.

## 1. The state before

Windows (PowerShell):
```powershell
instances
curl.exe -s "$API/ring"; ""
records
aws ssm get-parameter --name /margosha/scaling/last-action --query Parameter.Value --output text
```

macOS / Linux:
```bash
instances
curl -s "$API/ring"; echo
records
aws ssm get-parameter --name /margosha/scaling/last-action --query Parameter.Value --output text
```

At 19:00 the store ran 1 shard. Only `shard-a` was in the ring, with 3 replicas.
`shard-b`'s 3 nodes were stopped, and there were 8 instances: the 7 of the store and the bench client.
The store was empty (`shard-a 0`), and `shard-b` had no count, because a shard outside the ring sends none.
The last scaling action was a scale-down at 13:02, long before, so no cooldown was running.

![The state before](images/scale-up/1-state-before.png)

## 2. Load the records

```bash
bench "RECORDS=50000 OPERATIONS=1000 THREADS=16 LABEL=m5-load MIN_CREDITS=0 ./run-benchmark.sh"
bench "source /etc/profile.d/margosha-bench.sh && python3 keys.py write 20000"
```

The YCSB load started at 19:01:29.
It wrote 50,000 records with 16 threads in 784 s (64 records a second), with no failed operation.
A write's p99 was 639 ms.
Then `keys.py` wrote the 20,000 records of the read check from 19:15 to 19:20, all of them `201`.

**This load scaled the store up.** All writes went to the one shard.
The coordinator's p99 for `create` was 486, 570 and 486 ms from 19:02 to 19:04, with about 3,900 requests a minute.
That is well above 60 ms with far more than 600 requests, so the scale-up alarm fired at 19:05:03, while the load was
still running. The alarm ran with its template threshold of 60 ms.

![YCSB load](images/scale-up/2-ycsb-load.png)

![Keys and records](images/scale-up/2-keys-and-records.png)

## 3. What the Lambda did, and when

```bash
steps 2h
```

The three lines of this scale-up have the same `traceId` (`0f128c7f…`):
- 19:05:04 `start-nodes`. The alarm's values were 486.0 (19:04), 569.9 (19:03) and 486.0 (19:02), all above 60.0.
- 19:06:27 `add-shard`: "all 3 replicas of shard-b registered".
  So the 3 nodes started and registered in less than 1.5 minutes.
- 19:07:27 `finish`: "shard-b is in the ring and its records are copied". The migration had ended at 19:07:01.

The migration copied 8,781 records.
That is about half of what `shard-a` held at 19:06, when about 17,500 of the 50,000 records were loaded.
The records written after 19:06 went straight to the shard that owns them.

Windows (PowerShell):
```powershell
curl.exe -s "$API/migration"; ""
```

macOS / Linux:
```bash
curl -s "$API/migration"; echo
```

The answer:
```
{"running":false,"shardId":"shard-b","copied":8781,"left":0,"completedAt":"2026-12-02T19:07:01.765264237Z"}
```

The scale-up alarm's own history shows the same times: `OK → ALARM` at 19:05:03, back to `OK` at 19:22:03.

- 19:01:29: the YCSB load started.
- 19:05:03: the scale-up alarm went to `ALARM`.
- 19:05:04: `start-nodes`.
- Before 19:06:27: the 3 replicas of `shard-b` registered.
- 19:06:27: `add-shard`, and the migration started.
- 19:07:01: the migration ended, with 8,781 records copied.
- 19:07:27: `finish`, and the 10-minute cooldown started.

The instance count was 8 the whole time.
Starting `shard-b` only starts instances that already exist, so the count never changes. The lab allows 9.

![Migration and steps](images/scale-up/5-migration-and-steps.png)

![Alarm history](images/scale-up/4-alarm-history.png)

![Alarm graph](images/scale-up/4-alarm-graph-2h.png)

## 4. The new shard takes traffic

From 19:07 the dashboard's "Shard distribution: requests per shard" shows `shard-b` taking about half of the requests.
Before, all of them went to `shard-a`.
The scaling panels show the same change: 1 shard and 4 nodes until 19:06, then 2 shards and 7 nodes.
The migration panel shows `copied` jumping to 8,781 at 19:06, so the migration metrics reach CloudWatch.

![Requests per shard](images/scale-up/6-requests-per-shard.png)

![Scaling panels](images/scale-up/6-scaling-panels.png)

## 5. More load on 2 shards

```bash
bench "nohup env SKIP_LOAD=1 RECORDS=50000 OPERATIONS=100000000 THREADS=32 LABEL=m5-scale-up MIN_CREDITS=0 ./run-benchmark.sh > scale-up.out 2>&1 &"
```

The YCSB run (`workloada`: half reads and half updates, 32 threads, no rate limit) started at 19:21:17.
It was stopped with `bench "pkill -f site.ycsb.Client"` at 19:33, before it could print its summary.

On 2 shards, this load was still too much for `t3.micro` nodes.
The coordinator's p99 rose to 1.5–6 s, at about 1,000 reads and 1,000 updates a minute. So:
- The scale-up alarm fired again at 19:25:03.
  The Lambda did nothing, because the store already runs its maximum of 2 shards.
- The `read-p99` and `update-p99` alarms fired at 19:27.
- From 19:32 to 19:35 the node-down alarms of `shard-b-1`, `-2`, `-3` and `shard-a-2` fired for 1–2 minutes each,
  and the `availability` alarm too.
  The replicas were running, but too busy to answer the coordinator's status checks in time.
  All of them went back to `OK` by themselves when the load stopped.
- **Requests failed.** From 19:22 the coordinator answered some reads and updates with `SHARD_UNAVAILABLE` (a shard
  didn't answer in time) and `INTERNAL_ERROR`.
  The failures grew with the load to about 200 a minute at 19:32, close to half of all requests in that minute.
  They stopped when the load stopped.
  Under this load the store needed more than 2 shards of `t3.micro` nodes.
  ADR 0022 allows only 2 shards within the lab's 9 instances.

![Coordinator errors](images/overview/3h-coordinator-errors.png)

![Cluster health](images/overview/3h-cluster-health.png)

![Coordinator p99](images/scale-up/6-coordinator-p99.png)

![Coordinator throughput](images/scale-up/6-coordinator-throughput.png)

![Latency alarms](images/scale-up/6-latency-alarms.png)

![YCSB output](images/scale-up/6-ycsb-output.png)

## Summary

The store added `shard-b` by itself under load. The alarm fired at 19:05:03.
The nodes started and registered in under 1.5 minutes, and the migration copied 8,781 records in under a minute.
`shard-b` took about half of the traffic from 19:07.
The instance count stayed at 8, under the lab's 9. The whole scale-up took 2.5 minutes from the alarm to `finish`.

The load that triggered it was the record load itself, not the later YCSB run.
During that later run, 2 shards were still not enough: p99 went to seconds, up to half of the requests failed at the
peak, and some node-down alarms fired for a minute or two while the replicas were overloaded.
The scale-ups and scale-downs later in the evening are in [scale_down.md](scale_down.md).
