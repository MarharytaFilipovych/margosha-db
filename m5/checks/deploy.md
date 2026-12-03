# The first M5 deploy

This check shows that the pipeline deployed M5 and that the store came up the way
[ADR 0022](../../adr/0022-capacity-within-instance-limit.md) says: 1 shard, 4 nodes running, 7 instances in all. It
also covers what earlier tasks could only check on AWS: the pipeline's new steps, the scaling panels of the dashboard,
and the ops agent.

Checked on 2026-12-02, version `1184706`. The helpers (`Instances`, `Ip`, `Coord`, `$API`) come from
[setup.md](setup.md).

## 1. The pipeline run

Nothing was started by hand. 
[Run #44](https://github.com/MarharytaFilipovych/margosha-db/actions/runs/46860623358/job/143390923551) of the pipeline started after `git push origin`.
Both jobs passed: `check` in 3m 46s and `deploy` in 8m 11s.

The deploy summary shows what the run did. The VPC stack had no changes, so it was left as it was. The app stack was
updated to `1184706`. All 7 nodes reported that version, `shard-b`'s 3 nodes too, because right after the deploy they
were still running. The scaling Lambda stopped them a few minutes later.

![The pipeline run](images/deploy/1-pipeline-run.png)

![The deploy summary](images/deploy/1-deploy-summary.png)

## 2. Instances

```powershell
Instances
```
```bash
instances
```

The coordinator and `shard-a-1` … `-3` run, and `shard-b-1` … `-3` are stopped.
That makes 7 instances, 4 of them running. The bench client was off, so there was no 8th.
The lab allows 9, so there is still a room for it.

`shard-b`'s nodes are stopped because `shard-b` is not in the ring yet.
Nodes outside the ring only cost money, so the scaling Lambda stops them.

![Instances](images/deploy/2-instances.png)

## 3. Ring and registered replicas

Windows (PowerShell):
```powershell
curl.exe -s "$API/ring"; ""
curl.exe -s "$API/migration"; ""
```

macOS / Linux:
```bash
curl -s "$API/ring"; echo
curl -s "$API/migration"; echo
```

What the coordinator answered:
```
{"shards":["shard-a"],"replicas":{"shard-a":3,"shard-b":0}}
{"running":false,"shardId":null,"copied":0,"left":0,"completedAt":null}
```

Only `shard-a` is in the ring, and all 3 of its replicas registered. `shard-b` has 0 replicas, because stopped nodes
can't register. No migration runs, and none has run yet (`completedAt` is empty).

![Ring and migration](images/deploy/3-ring-and-migration.png)

## 4. Health and version of every running node

The coordinator asks each running node on its private IP. The nodes are found by name, and stopped ones are left out.

Windows (PowerShell):
```powershell
$RUNNING = 'coordinator','shard-a-1','shard-a-2','shard-a-3','shard-b-1','shard-b-2','shard-b-3' | ForEach-Object { Ip $_ } | Where-Object { $_ -ne 'None' }
Coord "for ip in $($RUNNING -join ' '); do echo `$ip `$(curl -s -m 5 http://`$ip:8080/actuator/health) `$(curl -s -m 5 http://`$ip:8080/actuator/info); done"
```

macOS / Linux:
```bash
RUNNING=$(for n in coordinator shard-a-1 shard-a-2 shard-a-3 shard-b-1 shard-b-2 shard-b-3; do node_ip $n; done | grep -v None | tr '\n' ' ')
coord "for ip in $RUNNING; do echo \$ip \$(curl -s -m 5 http://\$ip:8080/actuator/health) \$(curl -s -m 5 http://\$ip:8080/actuator/info); done"
```

The version the stack deployed:
```bash
aws cloudformation describe-stacks --stack-name margosha-app --query "Stacks[0].Parameters[?ParameterKey=='AppVersion'].ParameterValue" --output text
```

All 4 running nodes (`10.0.0.14`, `10.0.1.167`, `10.0.2.30`, `10.0.1.145`) answered `{"status":"UP"}` and
`"version":"1184706"`. The stack's `AppVersion` is `1184706` too. So every running node runs the jar that was just
deployed, and none was left on an old one.

![Health and version](images/deploy/4-health-and-version.png)

![AppVersion](images/deploy/4-app-version.png)

## 5. A replica's health endpoint from outside the VPC

From the laptop, to a replica's private IP:

Windows (PowerShell):
```powershell
$A1 = Ip shard-a-1
try { Invoke-WebRequest -UseBasicParsing -TimeoutSec 5 "http://${A1}:8080/actuator/health" | Out-Null; "$A1 ANSWERED" } catch { "$A1 no answer" }
```

macOS / Linux:
```bash
A1=$(node_ip shard-a-1)
if curl -s -m 5 -o /dev/null "http://$A1:8080/actuator/health"; then echo "$A1 ANSWERED"; else echo "$A1 no answer"; fi
```

The answer was `10.0.1.167 no answer`. In step 4 the same IP answered `UP` when the coordinator asked it. So the
replica is healthy, but it can only be reached from inside the VPC.

![A replica from outside](images/deploy/5-replica-from-outside.png)

## 6. The scaling Lambda after the deploy

```bash
aws logs tail /aws/lambda/margosha-app-scaling --since 30m --format short
```
```bash
aws ssm get-parameter --name /margosha/scaling/paused --query Parameter.Value --output text
```

The Lambda writes a `wait` line every minute. Each one says `"inRing": false`, `"nodes": ["stopped", "stopped",
"stopped"]` and `"migrationRunning": false`, with the reason "p99 is low, but the store already runs its minimum of 1
shard".

The scale-down alarm is in `ALARM` in these lines. That is normal here. With no load every minute counts as 0 ms, so
the alarm keeps saying "remove a shard". The Lambda doesn't, because only 1 shard is left. The alarm only goes to the
scaling topic, so no email is sent for it.

The pause flag is `false`. The pipeline pauses scaling during a deploy and turned it on again at the end.

The `stop-nodes` line was older than 30 minutes, so it was found with a longer tail:
```powershell
aws logs tail /aws/lambda/margosha-app-scaling --since 4h --format short | Select-String stop-nodes
```
```bash
aws logs tail /aws/lambda/margosha-app-scaling --since 4h --format short | grep stop-nodes
```
```
2026-12-02T10:35:30 {"time": "2026-12-02T10:35:27.573031+00:00", "traceId": "804bf184b5ee4586a2b3b82400b85fac", "step": "stop-nodes", "action": null, "shard": "shard-b", "reason": "shard-b is not in the ring, so its running nodes are idle", "alarm": "", "inRing": false, "nodes": ["running", "running", "running"], "migrationRunning": false}
```

It is the only `stop-nodes` line. Right after the deploy `shard-b`'s 3 nodes were running, but `shard-b` was not in the
ring and no migration ran. So the Lambda saw idle nodes and stopped them once.

![stop-nodes line](images/deploy/6-stop-nodes.png)

![Scaling Lambda log](images/deploy/6-scaling-log.png)

![Pause flag](images/deploy/6-scaling-paused.png)

## 7. The dashboard's scaling panels

The dashboard's link is the stack output `DashboardUrl`:
```bash
aws cloudformation describe-stacks --stack-name margosha-app --query "Stacks[0].Outputs[?OutputKey=='DashboardUrl'].OutputValue" --output text
```

The scaling panels are at the bottom. They came from the template, with no manual edits:
- "Scaling: shards in the ring and nodes serving the store" shows 1 shard and 4 nodes all the time.
- "Scaling: records per shard" has one line, for `shard-a`, at 10 records. They are left from the M4 checks.
- "Scaling: migration" stays at 0 for `copied`, `left` and `running`, because no migration has run yet.

The cluster health panels show the 3 `shard-a` replicas up, and 1 leader and 2 followers registered for `shard-a`.
`shard-b` has no lines there, because its nodes are stopped.

The alarms page shows the scale-down alarm in `ALARM` and the scale-up alarm `OK`, for the reason in step 6.

![Scaling panels](images/deploy/7-scaling-panels.png)

![Cluster health panels](images/deploy/7-cluster-health-panels.png)

![Records per replica](images/deploy/7-records-per-replica.png)

![Scaling alarms](images/deploy/7-scaling-alarms.png)

## 8. The ops agent

The agent was run by hand, with no alert (same command on both systems):
```bash
aws lambda invoke --function-name margosha-app-ops-agent --cli-read-timeout 130 answer.json
```
```bash
aws logs tail /aws/lambda/margosha-app-ops-agent --since 15m --format short
```

`answer.json`:
```json
{"action": "no_action", "madeBy": "gemini-3.5-flash-lite"}
```

So Gemini made the proposal, not the fallback rules. Its log line from 11:46 UTC shows how:
- `"alarm": null`, because no alert woke the agent.
- `"action": "no_action"`, with reasons like "p99 was 0.0 ms at 11:43 UTC". There was no load, so the coordinator sent
  no latency values. The rules count a minute with no requests as 0 ms, the same way the alarms do.
- `"allowed": ["no_action"]`. The rules refused the rest: `scale_up` because p99 was not above 60 ms, `scale_down`
  because the store already runs its minimum of 1 shard, and `rebalance` because there are not two shards.
- `toolCalls`: Gemini asked for `get_metric` (`p99_ms` for 5 minutes), `get_alarm_states`, and `get_metric`
  (`requests_per_minute` for 5 minutes). That is 3 calls, well under the limit of 8.
- `"notes": []`, so nothing went wrong. The run took 20.4 s.

The first run sent no email. AWS had sent a confirmation email for the topic `margosha-app-proposals` at the deploy,
and a topic only delivers to confirmed addresses. After the subscription was confirmed, the agent was run again, and
the proposal email arrived at 12:00 UTC. It has:
- The subject "[margosha] Proposal: no_action", and "Nothing was changed. A person decides and acts."
- "Alert: none, the agent was run by hand" and "Proposed by: gemini-3.5-flash-lite".
- 3 reasons: p99 was 0.0 ms at 11:57, 11:58 and 11:59 UTC.
- "Not possible now", with the same 3 refusals as the log.
- The latest values: lag 0 on both followers, the 3 `shard-a` replicas up, 10 records on `shard-a`, 1 shard, 4 nodes,
  and no migration.

![Ops agent log](images/deploy/8-ops-agent-log.png)

![answer.json](images/deploy/8-answer-json.png)

![Subscription confirmation](images/deploy/8-subscription-email.png)

![Proposal email](images/deploy/8-proposal-email.png)

## Summary

A push to `main` deployed M5 (`1184706`) through the pipeline. The store runs 1 shard: 4 nodes running and 7 instances
in all. The 3 replicas of `shard-a` are registered. Every running node answers `UP` with the deployed version, and a
replica can't be reached from outside the VPC. The scaling Lambda stopped `shard-b`'s idle nodes once and now waits.
Scaling is not paused. The dashboard shows the scaling panels with no manual edits. The ops agent runs with Gemini,
logs its proposal and emails it with its reasons.
