# The ops agent on a real alert

This check shows that the ops agent runs by itself when an alert fires, without anyone starting it. 
Its proposal arrives by email with its reasons, and its log keeps the proposal with its inputs. 
How the agent works is in [../ops_agent.md](../ops_agent.md).

Checked on 2026-12-02, during [scale_up.md](scale_up.md) and [scale_down.md](scale_down.md). All times are UTC.

## How the alerts were triggered

The alerts came from the load of the scaling tests ([scale_up.md](scale_up.md), [scale_down.md](scale_down.md)): the
latency alerts (`create-p99`, `read-p99`, `update-p99`), the node-down alerts while the replicas were overloaded, and
the `availability` alert. Each one woke the agent through the alerts topic, at the same moment as the alert email.

## 1. Every run of the agent

The agent's log lines, one line per run (`madeBy` is only in a proposal's line):

Windows (PowerShell):
```powershell
aws logs tail /aws/lambda/margosha-app-ops-agent --since 6h --format short | Select-String '"madeBy"' | ForEach-Object {
  $e = $_.Line.Substring($_.Line.IndexOf('{')) | ConvertFrom-Json
  $alarm = if ($e.alarm) { "$($e.alarm.name) $($e.alarm.state)" } else { 'by hand' }
  "$($e.time.Substring(11,8)) | $alarm | $($e.action) | $($e.madeBy) | tools: $(@($e.toolCalls).Count) | allowed: $($e.allowed -join ',')"
}
```

macOS / Linux (needs `jq`):
```bash
aws logs tail /aws/lambda/margosha-app-ops-agent --since 6h --format short | grep '"madeBy"' | sed 's/^[^{]*//' \
  | jq -r '[.time[11:19], (if .alarm then .alarm.name + " " + .alarm.state else "by hand" end), .action, .madeBy, "tools: \(.toolCalls | length)", "allowed: \(.allowed | join(","))"] | join(" | ")'
```

The output:
```
19:07:14 | create-p99 ALARM | scale_up | gemini-3.5-flash-lite | tools: 2 | allowed: scale_up,no_action
19:27:15 | update-p99 ALARM | no_action | gemini-3.5-flash-lite | tools: 1 | allowed: no_action
19:27:20 | read-p99 ALARM | no_action | gemini-3.5-flash-lite | tools: 1 | allowed: no_action
19:32:34 | shard-b-1-down ALARM | no_action | gemini-3.5-flash-lite | tools: 1 | allowed: no_action
19:32:42 | shard-a-2-down ALARM | no_action | gemini-3.5-flash-lite | tools: 2 | allowed: no_action
19:33:12 | availability ALARM | no_action | gemini-3.5-flash-lite | tools: 2 | allowed: no_action
19:33:11 | shard-b-2-down ALARM | no_action | gemini-3.5-flash-lite | tools: 3 | allowed: no_action
19:34:29 | shard-a-3-down ALARM | no_action | gemini-3.5-flash-lite | tools: 2 | allowed: no_action
19:34:59 | shard-b-3-down ALARM | no_action | gemini-3.5-flash-lite | tools: 1 | allowed: no_action
20:05:20 | read-p99 ALARM | no_action | gemini-3.5-flash-lite | tools: 1 | allowed: no_action
20:12:31 | shard-a-3-down ALARM | scale_up | gemini-3.5-flash-lite | tools: 2 | allowed: scale_up,no_action
20:42:20 | read-p99 ALARM | no_action | gemini-3.5-flash-lite | tools: 2 | allowed: no_action
21:21:20 | read-p99 ALARM | no_action | gemini-3.5-flash-lite | tools: 2 | allowed: no_action
```

The agent ran 13 times, each time on an alert and with nobody starting it.
Every proposal was made by Gemini, none by the rules alone, and none has notes, so no call to Gemini failed. 
Gemini used 1 to 3 tool calls each time, under the limit of 8. 
Every proposal is one of the actions the rules allowed at that moment.

14 more log lines say `"skipped": "the alarm went to OK"`. When an alert ends, the agent stops at once and sends nothing.

## 2. Three runs in detail

**19:07:14, `create-p99`: scale_up.** This was during the record load on 1 shard ([scale_up.md, step 2](scale_up.md#2-load-the-records)). 
Gemini asked for `p99_ms` and `requests_per_minute` for the last 5 minutes. 
Its reasons: "p99_ms create was 569.4 ms at 19:05 UTC", "804.8 ms at 19:06 UTC", "requests_per_minute create was 3962.0 at 19:05 UTC". 
The rules refused `scale_down` ("The store already runs its minimum of 1 shard") and `rebalance` ("There are not two shards with records to balance").

The scaling Lambda had already started this scale-up 2 minutes earlier, at 19:05:04.
The agent reads CloudWatch, where the newest minute arrives late, so it did not see that `shard-b` was being added. 
The same happened at 20:12:31. Its proposal is only advice for a person, so it changed nothing.

**19:32:34, `shard-b-1-down`: no_action.** This was under the 32-thread load on 2 shards. Gemini asked for
`replica_up` and wrote: "replica_up for shard-b-1 dropped to 0.0 at 2026-12-02T19:31Z" and "scale_up and other
actions are not allowed because shard-b-1 is down". The rules refused `scale_up` ("The store already runs its maximum
of 2 shards"), and `scale_down` and `rebalance` ("shard-b-1 is down. The node must be brought back first."), as the
spec's node-down scenario asks.

**21:21:20, `read-p99`: no_action.** 5 minutes after the last scale-down. Gemini called `get_alarm_states` and
`get_metric` for `p99_ms`. Its reasons: the alarm state, "The read p99 metric was 603.85 ms at 2026-12-02T21:20Z", and
"All scaling actions are currently in cooldown". All three actions were refused with "The last scaling action is less
than 10 minutes old (cooldown)". So even with a high p99 it did not propose a scale-up during the cooldown.

## 3. The proposal email

Every proposal arrived by email from the topic `margosha-app-proposals`, a minute or less after the alert email. The
inbox shows them next to the alerts, for example "[margosha] Proposal: scale_up" for `create-p99` and "[margosha] Proposal: no_action" for `availability`.

The email of the 21:21 run has:
- "Proposal: no_action" and "Nothing was changed. A person decides and acts."
- "Alert: read-p99 (ALARM, 2026-12-02T21:21:17Z)" and "Proposed by: gemini-3.5-flash-lite".
- The 3 reasons above.
- "Not possible now", with the cooldown for each action.
- The latest values: p99 and requests per operation (603.85 ms and 2,115 reads at 21:20), lag and `up` for every
  replica, records per shard (70,000 on `shard-a`), 1 active shard, 4 active nodes, and no migration.

![Inbox](images/ops-agent/inbox.png)

![The read-p99 proposal](images/ops-agent/proposal-read-p99.png)

## Summary

The agent ran by itself on 13 real alerts and sent 13 proposals by email, each with its reasons, the actions the rules
refused, and the latest values. Its log keeps each proposal with the alert, the allowed actions and Gemini's tool calls.
All proposals followed the rules: no scale-down while a node was down, nothing during the cooldown, and no scale-up at 2 shards. 
Twice it proposed a scale-up that the Lambda had just started, because CloudWatch's newest minute arrives late.
A person reading the email sees that, and nothing is changed by the agent itself.
