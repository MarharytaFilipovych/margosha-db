# Scale-down test

This check shows that with no load the store removes `shard-b` by itself.
After 15 quiet minutes (p99 below 30 ms, [ADR 0024](../../adr/0024-scaling-metric-and-thresholds.md)) the scaling
Lambda takes `shard-b` out of the ring, its records move to `shard-a`, and only then its nodes stop.
Every record stays readable, and no node-down alert fires for the stopped nodes.

Checked on 2026-12-02, right after [scale_up.md](scale_up.md). All times are UTC.
The helpers come from [setup.md](setup.md).

## 1. The load stops

YCSB was stopped at 19:33:18:

```bash
bench "pkill -f site.ycsb.Client"
```

The store was not quiet yet.
From 19:34 to 19:43 a one-time read of the 20,000 check records ran (`keys.py read 20000`).
It sent about 2,000 reads a minute.
A minute with 600 requests or more and a p99 of 30 ms or more is not quiet.
So the 15 quiet minutes started only at 19:44.

## 2. Watch the scale-down

Windows (PowerShell):
```powershell
$start = Get-Date
do {
  $alarm = aws cloudwatch describe-alarms --alarm-names margosha-app-scale-down --query "MetricAlarms[0].StateValue" --output text
  $ring = Invoke-RestMethod "$API/ring"
  $move = Invoke-RestMethod "$API/migration"
  $nodes = aws ec2 describe-instances --filters "Name=tag:Name,Values=margosha-shard-b-*" --query "Reservations[].Instances[].State.Name" --output text
  "$(Utc) scale-down $alarm, shards $($ring.shards -join ','), migration $($move.running) copied $($move.copied) left $($move.left), shard-b nodes $nodes"
  $done = (@($ring.shards).Count -eq 1) -and (-not $move.running)
  if (-not $done) { Start-Sleep 30 }
} until ($done -or ((Get-Date) - $start).TotalMinutes -gt 60)
```

macOS / Linux:
```bash
start=$(date +%s)
while true; do
  alarm=$(aws cloudwatch describe-alarms --alarm-names margosha-app-scale-down --query "MetricAlarms[0].StateValue" --output text)
  ring=$(curl -s "$API/ring")
  move=$(curl -s "$API/migration")
  nodes=$(aws ec2 describe-instances --filters "Name=tag:Name,Values=margosha-shard-b-*" --query "Reservations[].Instances[].State.Name" --output text)
  echo "$(utc) scale-down $alarm, ring $ring, migration $move, shard-b nodes $nodes"
  if [[ "$ring" == *'"shards":["shard-a"]'* && "$move" == *'"running":false'* && ! "$nodes" =~ running|pending|stopping ]]; then break; fi
  [ $(( $(date +%s) - start )) -gt 3600 ] && break
  sleep 30
done
```

The loop printed `scale-down OK` with both shards in the ring until 19:59:26. Then:
```
20:00:00 scale-down ALARM, shards shard-a, migration True copied 8000 left 24964, shard-b nodes running running running
20:00:33 scale-down ALARM, shards shard-a, migration True copied 16500 left 16464, shard-b nodes running running running
20:01:08 scale-down ALARM, shards shard-a, migration True copied 28500 left 4464, shard-b nodes running running running
20:01:41 scale-down ALARM, shards shard-a, migration False copied 32964 left 0, shard-b nodes stopping stopping stopping
```

`shard-b` left the ring first, while its nodes were still running.
Its 32,964 records were copied back to `shard-a` in about 1.5 minutes, at about 20,000 a minute.
Only after `left` reached 0 did its nodes go to `stopping`.

![The watch loop](images/scale-down/2-watch-loop.png)

## 3. What the Lambda did, and the state after

Windows (PowerShell):
```powershell
steps 3h
curl.exe -s "$API/ring"; ""
curl.exe -s "$API/migration"; ""
instances
```

macOS / Linux:
```bash
steps 3h
curl -s "$API/ring"; echo
curl -s "$API/migration"; echo
instances
```

The two lines of this scale-down have the same `traceId` (`1ee3d0fd…`):
- 19:59:50 `remove-shard`, with the alarm's reason "15 out of the last 15 datapoints were less than the threshold
  (30.0)". All of them were 0.0, from 19:44 to 19:58.
- 20:01:27 `stop-nodes`, with `"migrationRunning": false`.
  Its reason: "the records of shard-b moved to the other shard, stopping its nodes".

The ring and the migration after it:
```
{"shards":["shard-a"],"replicas":{"shard-a":3,"shard-b":0}}
{"running":false,"shardId":"shard-b","copied":32964,"left":0,"completedAt":"2026-12-02T20:01:22.994123598Z"}
```

The migration ended at 20:01:22.99, and the Lambda stopped the nodes 4 seconds later, at its next run.
The instance list shows `shard-b-1` … `-3` stopped and 8 instances, with the bench client.
The scale-down alarm's history shows `OK → ALARM` at 19:59:49.

- 19:33:18: YCSB stopped.
- 19:43: the last minute with load (the one-time read).
- 19:59:49: the scale-down alarm went to `ALARM`.
- 19:59:50: `remove-shard`, and the migration started.
- 20:01:22: the migration ended, with 32,964 records copied.
- 20:01:27: `stop-nodes`, and the cooldown started.
- Before 20:05: the 3 nodes were stopped.

![Steps](images/scale-down/3-steps.png)

![Ring, migration and instances](images/scale-down/3-ring-migration-instances.png)

![Scaling alarms' history](images/scale-down/3-scaling-alarm-history.png)

## 4. Every record is still readable

At 20:05 `shard-a` held 70,000 records: the 50,000 of YCSB and the 20,000 check records.
So every record came back from `shard-b`.
The reads of the check records during and after a removal are in
[rebalancing.md](rebalancing.md#2-reads-during-the-migrations): no read was ever "not found".

## 5. No node-down alert for the stopped nodes

Windows (PowerShell):
```powershell
foreach ($n in 1,2,3) { "--- shard-b-$n"; aws cloudwatch describe-alarm-history --alarm-name margosha-app-shard-b-$n-down --history-item-type StateUpdate --max-records 10 --query "AlarmHistoryItems[].[Timestamp,HistorySummary]" --output table }
```

macOS / Linux:
```bash
for n in 1 2 3; do echo "--- shard-b-$n"; aws cloudwatch describe-alarm-history --alarm-name margosha-app-shard-b-$n-down --history-item-type StateUpdate --max-records 10 --query "AlarmHistoryItems[].[Timestamp,HistorySummary]" --output table; done
```

The 3 alarms changed state only from 19:32 to 19:35, while the nodes were running and overloaded by YCSB.
That load is described in [scale_up.md, step 5](scale_up.md#5-more-load-on-2-shards).
None changed when the nodes were stopped at 20:01, 20:37 or 21:16.
When `shard-b` leaves the ring, the coordinator stops sending its replicas' `up` values, and the alarms get no data.
"No data" is not "down" for these alarms ([ADR 0013](../../adr/0013-monitoring-stack.md)), so they stay `OK`.
The inbox, looked at 20:27, also has no node-down email for `shard-b` after 19:35.

![shard-b node-down alarms](images/scale-down/5-shard-b-down-alarms.png)

![Cluster health](images/scale-down/4-cluster-health.png)

## 6. The cycles after it

The read checks after the scale-down sent about 2,000 reads a minute to the single shard.
On one `t3.micro` shard that gives a p99 of 600–800 ms.
So each time the store scaled up again, as soon as the 10-minute cooldown allowed it.
Over the evening the store went through 4 scale-ups and 4 scale-downs:

- Scale-up at 19:05 (the record load). Scale-down at 19:59.
- Scale-up at 20:11:27 because of a one-time read, exactly 10 minutes after the last `stop-nodes`. Scale-down at
  20:36:50, and the read check during it is in [rebalancing.md](rebalancing.md#2-reads-during-the-migrations).
- Scale-up at 20:48:27, because of the last pass of the read check. Scale-down at 21:15:50.
- At 21:20 another read sent the scale-up alarm to `ALARM` again.
  Scaling was paused at 21:27, and the bench client was removed.
  Scaling was turned on again at 21:28, after the alarm went back to `OK`. So the store ended with 1 shard.

Every scale-down went the same way: `remove-shard`, the migration, then `stop-nodes` with
`"migrationRunning": false`, about 40 seconds to 1.5 minutes later.
Every scale-up started exactly when the cooldown ended.
So the cooldown is what kept the store from flipping every minute.

The dashboard over the 3 hours shows the cycles clearly:
- "Scaling: shards in the ring and nodes serving the store" went 4 times from 1 shard and 4 nodes to 2 and 7.
- "Scaling: migration" has a short `running = 1` at each change.
  `copied` goes to 8,781 at the first add and to 32,964 at each removal.
- "Coordinator throughput" shows 4 waves of about 2,000 reads a minute, the read checks, each 9 to 21 minutes long.
  The one at 19:35 came while 2 shards were in the ring.
  The ones from 20:01 and 20:38 caused the second and third scale-ups.
  The one from 21:17 sent the scale-up alarm to `ALARM` again.
- "Requests per shard" shows `shard-b` getting half of those reads whenever it was in the ring.

![Scaling panels over 3 hours](images/overview/3h-scaling-panels.png)

![Coordinator throughput over 3 hours](images/overview/3h-coordinator-throughput.png)

![Requests per shard over 3 hours](images/overview/3h-lag-and-requests-per-shard.png)

![Steps, part 1](images/scale-down/5-steps-final-1.png)

![Steps, part 2](images/scale-down/5-steps-final-2.png)

![Scale-up alarm history](images/scale-down/5-scale-up-alarm-history.png)

![Scale-down alarm history](images/scale-down/5-scale-down-alarm-history.png)

## 7. Turn off the bench client

```bash
aws cloudformation deploy --stack-name margosha-app --template-file cfn/margosha-app.yaml --s3-bucket "margosha-artifacts-$(aws sts get-caller-identity --query Account --output text)" --s3-prefix templates --parameter-overrides BenchClient=false --no-fail-on-empty-changeset
```

After it, the account has 7 instances: the coordinator and `shard-a`'s 3 nodes running, `shard-b`'s 3 nodes stopped.

## Summary

The store removed `shard-b` by itself 15 quiet minutes after the last load.
Its records moved back to `shard-a` before its nodes stopped, and all 70,000 records were on `shard-a` afterwards.
No node-down alert fired for the stopped nodes. This happened 3 times in the evening, the same way each time.

The test also showed a weakness of the thresholds.
On `t3.micro` nodes, one shard can't serve about 2,000 reads a minute under 60 ms, so a simple read of all keys
scales the store up again. The cooldown keeps this to one change every 10 minutes or more.
