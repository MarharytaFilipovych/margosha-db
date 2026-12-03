# AI design review — Margosha DB, Milestone 5

Dec 3, 2026

**Reviewed:** `openspec/changes/archive/2026-12-03-setup-m5-production/` (proposal, design, specs, tasks), ADR 0022–0027, `M5.md`,
`cfn/margosha-app.yaml` (scaling alarms, Lambdas, boot script, dashboard), `.github/workflows/pipeline.yml`,
`lambdas/scaling`, `lambdas/ops_agent`, `app/ring` (`HashRing`), `app/node` (`MigrationService`, `RingMembership`,
`RingController`, `RecordCopyService`, `ReplicaStorage`, `FollowerReplicator`, `LastWriteWins`), `m5/autoscaling.md`,
`m5/rebalancing.md`, `m5/ops_agent.md`, `m5/checks/`, `m5/benchmark/`

## 1. The scaling rule watches a number that is above its threshold even at rest (high)

ADR 0024 scales up when the coordinator's p99 is above 60 ms for 3 minutes, and down when it is below 30 ms for 15
minutes. The M5 measurements show that the store never gets under 60 ms when it has any traffic:
- At 5 ops/s on 1 shard, p99 was 62–73 ms (`results.md`, spike phase, step 1).
- The capacity test found no rate where p99 was under 60 ms, not even 20 ops/s. The procedure's rule for C could not
  be met.
- One read loop of about 2,000 reads a minute gave a p99 of 600–800 ms on one shard (`scale_down.md`, step 6).

So the alarm's real meaning is "at least 600 requests a minute", because that guard is the only thing that keeps the
value under 60 ms. In the same way, the scale-down alarm can never see a minute with traffic under 30 ms, so it only
means "fewer than 600 requests a minute for 15 minutes". The rule is a traffic switch, not a latency rule. The reasons
in ADR 0024 (40 ms of headroom below the SLO, 30 ms as half of 60 against flapping) don't hold for this store.

The cost is visible in the checks. In one evening the store went through 4 scale-ups and 4 scale-downs, caused by a
simple read of 20,000 keys, and only the 10-minute cooldown stopped it from changing every minute. Each cycle copies
33,000 to 47,000 records, and the benchmark lost requests during those copies (finding 4). The SLO of 100 ms is also
broken at almost any load, which is why the latency alerts and the ops agent fired so often.

Fix: the thresholds can only be set after finding 2 is solved, from new measurements. Until then, write in ADR 0024
that the thresholds are below the store's p99 at rest, so the rule acts on the request count. Show this in the defence
instead of letting the question find it.

> **Response: accepted, not changed.** With today's slowdown the store's p99 is above 60 ms at any load of at least
> 600 requests a minute, so in practice the rule adds `shard-b` when the store gets traffic and removes it after 15
> minutes without traffic. Scaling still worked as designed on AWS: no shard was added for a 1-minute spike, and the
> 10-minute cooldown kept the store from changing every minute.

## 2. The slowdown that M4's review warned about is now 16 times, and nobody knows why (high)

The M4 review (finding 2) noticed that a quiet read took 27–30 ms on the coordinator while the replicas needed 2–4 ms,
and asked for one test before raising the limit. M4 raised the limit instead. In M5 the M2-comparable runs reached
63 ops/s on 2 shards, against 1,015 ops/s in M3 on the same nodes, with the same 2 shards of 3 and the same W = 2.
`results.md` shows where the time goes: the coordinator stops answering for 5 to 10 seconds at a time, at only 8
threads, while the replicas stay fast. It ends with "the exact cause needs more investigation". Control question 8
asks for the reason behind each difference from M2, and this is not an answer yet.

Two causes can be checked cheaply:
- **Logging to the serial console.** M4 added a log line per request and per replica call, and the boot script still
  sends the service's output to `journal+console` (`cfn/margosha-app.yaml`, line 365). Writing to a serial console is
  slow, and if it blocks, request threads wait. Changing the boot script means changing the launch template, which
  replaces every node. Lowering the per-request log level in the jar's properties does not.
- **Memory.** Every record lives in memory on a 1 GB `t3.micro`, and `shard-a` keeps its old copies (finding 6). Long
  garbage-collection pauses also look like "the coordinator stops for seconds".

Fix: during one short M2-comparable run, take two thread dumps of the coordinator during a stall (`jcmd <pid>
Thread.print`) and its GC log. Then run once with the per-request log line turned off. One of these will very likely
name the cause. Also, the M2-comparable runs had 20,000 operations instead of 200,000, and the sustained phase had a
second YCSB client in its last 15 minutes. Both are written down, but a rerun after the fix should use the M2 numbers.

> **Response: accepted, not changed.** The cause is not found, as `results.md` already says. The two likely causes
> are the log lines written to the serial console and memory pauses on the 1 GB nodes.

## 3. A migration that never ends blocks everything, and nothing reports it (medium–high)

`rebalancing.md` says "the removed shard's leader must stay up until the copy ends. If it stops, the pull keeps trying
again and the migration doesn't end." Follow what happens then:
- `GET /migration` says `running: true` forever.
- The scaling Lambda waits during a migration, so no scaling happens at all.
- The pipeline waits up to 20 minutes for the migration, then fails before it reboots any node. So a deploy can't be
  used to repair it.
- The ops agent allows only `no_action` during a migration.
- No alarm watches `margosha.migration.running`. It is only a dashboard panel.

The node-down check of the Lambda runs only before a scale-down starts, not during it. And the pull reads only from
the old owner's leader, even though its two followers hold the same records and keep answering client reads.

Fix: an alarm when `margosha.migration.running` stays at 1 for more than 15 minutes (the longest copy on AWS took
about 3 minutes), sent to the alerts topic. Let the pull use any caught-up replica of the old owner. Write down the
manual way out (which endpoint to call, or which node to start) in `rebalancing.md`.

> **Response: partly fixed.** A new alarm, `margosha-app-migration-stuck`, fires when the coordinator reports a
> running migration in 15 minutes in a row, and sends to the alerts topic like the other alerts. So the email and the
> ops agent both see it. The agent's list of known alarms has it too, and its test that this list equals the template
> passes. The spec `observability` has the requirement. Not changed: the pull still reads only from the old owner's
> leader, because reading from a follower is beyond what M5 asks. Not checked on AWS yet.

## 4. Each page of the copy reads and sorts every record of the old leader (medium)

`ReplicaStorage.recordsAfter` builds one page like this: it walks every record of every table, keeps those with a
later log position whose key hashes into the moving ranges, sorts them all by log position, and then takes 500. It
does this again for every page. Moving 47,000 of 100,000 records takes about 95 pages, so the old leader walks about
9.5 million records and computes as many ring hashes, while it also serves client requests on a `t3.micro`. The 50 ms
pause between pages doesn't help, because the cost is inside each page.

This fits what the benchmark saw: the failures gather around the migrations (34 updates in gradual step 2, most of
the 376 in the long spike). It is not proven that this is the cause, but it is the most expensive part of a
migration. Fix: read the moving records from the log, which is already in order, starting at the last position, or
keep the records ordered by log position. Then measure the time of one page on AWS.

> **Response: accepted, not changed.** It is a likely part of the failures during migrations, but it is not proven.
> On AWS a full copy
> of 47,225 records took about 3 minutes, and no key was "not found" during 3 migrations.

## 5. A follower that missed the clear can't catch up, and it keeps old records (medium)

`rebalancing.md` says: "A replica that was not registered when `shard-b` was added is not cleared. It catches up from
its leader, which was cleared." The code says otherwise. After `clear()` the leader has no log ID and makes a new one.
A follower that was not cleared still has its old entries and the old log ID, and `ReplicaStorage.adoptLogId` refuses a
new log ID when the log already has entries. So `FollowerReplicator` fails on every batch, and the follower never
catches up. It still holds `shard-b`'s records from its last time in the ring.

If that follower answers reads, its old version can make the coordinator think that `shard-b` already has the key.
Then the read doesn't fall back to `shard-a`, and it can return an old record or an old delete. This was found by
reading the code. It was not tested, and it needs a node to restart in the short time between registering and the
clear, so it is rare. But the document promises the opposite of what the code does.

Fix: a follower whose leader has a different log ID clears itself and starts again from an empty log, or the
coordinator clears every `shard-b` replica that registers while `shard-b` is being added. Add a test for it, and fix
the sentence in `rebalancing.md`.

> **Response: accepted, not changed.** It is rare on AWS. The scaling Lambda adds `shard-b` only when all 3 of its
> replicas registered in the last 30 s, and the coordinator clears every registered replica before `shard-b` joins
> the ring. So a follower is left out only if it stops in the few seconds between its registration and the clear. In
> every scale-up on AWS all 3 replicas were cleared, and no key was "not found" during the migrations.

## 6. Old copies are never deleted, and the logs only grow (medium)

After a scale-up, `shard-a` keeps the copies of all records that moved. After a scale-down, every record of `shard-b`
is written back to `shard-a` as a new log entry. After the benchmark, `shard-a` had `lastVersion` 243,475 for
100,000 records. Every scale cycle adds tens of thousands of entries, and the store had 4 cycles in one evening. All
records live in memory on 1 GB nodes, and the log is replayed on every start, so every start gets slower.

ADR 0025 accepts this ("old copies take disk space"), but it says nothing about memory or about how many cycles the
store survives. Fix: measure the heap of `shard-a`'s leader after a few cycles and write the limit in ADR 0025. A
cheap improvement is to drop the old copies from memory after the switch-over, because they are never read again. A
real fix is log compaction, which the store has never had.

> **Response: accepted, not changed.** Log compaction is not part of M5. The store keeps working, because a copy is
> stored only when it is newer, so old copies never win. The cost is memory and a slower start, and both grow with
> every scale cycle. After the benchmark, with 4 cycles in one evening, no node ran out of memory or logged an error
> (`results.md`, "The nodes after the benchmark").

## 7. The ring endpoints are open to anyone who can reach the API (medium)

`RingController` accepts `PUT` and `DELETE /ring/shards/{shardId}` on the public API port, with no check. Every safety
rule of ADRs 0023 and 0024 (the cooldown, no scale-down while a node is down, one action at a time) lives in the
scaling Lambda, not in the coordinator. So a `curl` from the operator's IP, or an AI agent with a shell (M4 review,
finding 5), can remove `shard-b` while a node is down. The Lambda would then see `shard-b` out of the ring with no
migration running, and stop its nodes.

The Lambda already calls the coordinator with `curl` on the coordinator itself (`http://localhost:8080`). Fix: accept
the ring endpoints only from the loopback address. That is a few lines in the coordinator and needs no template
change.

> **Response: accepted, not changed.** The API port is open only to the operator's IP (`OperatorCidr`), as since M3.
> So only the operator, or a program on the operator's laptop, can call these endpoints. This is the same trust as
> for the other endpoints, which ADR 0015 accepts (M4 review, finding 5).

## 8. The ops agent adds noise more than advice (low–medium)

In the checks the agent sent 13 proposals in about 2 hours, each next to its alert email, so 26 emails. 11 of them
said `no_action`. The 2 `scale_up` proposals came after the Lambda had already started the scale-up, because the
newest CloudWatch minute arrives late. The agent can't see the Lambda's last action, because ADR 0027 allows no other
SSM parameter, so it guesses the cooldown from the metrics.

None of this is unsafe, because the agent only proposes. But an operator who gets two emails for every alert, mostly
saying "nothing to do", soon stops reading them. Fix: let the agent read `/margosha/scaling/last-action` (it holds no
secret), or let the Lambda send its state as a metric. Send no proposal when the action is `no_action` for the same
reason as the last one in the past 10 minutes.

> **Response: accepted, not changed.** ADR 0027 limits what the agent reads on purpose, and its proposals are only
> advice. Every `no_action` proposal says why, so the person reading it learns that the store is already scaling or in
> its cooldown. A late `scale_up` proposal changes nothing, because the agent can't act.

## 9. Smaller points (low)

- **Two Lambda runs at the same time.** `finish` was logged twice for two scale-ups. Every step is safe to repeat
  today, but a later step that is not would break. `ReservedConcurrentExecutions: 1` on the scaling Lambda prevents
  it with one line in the template.
- **"Down" mixes "slow" and "dead".** Under load, the node-down alarms of running replicas fired for 1–2 minutes,
  because they were too busy to answer the status check. These false alarms block a scale-down and turn the agent to
  `no_action`.
- **The coordinator is now also the control path.** It was already the single point of failure for clients. Now the
  Lambda needs it to scale too, and the agent can't tell "coordinator down" from "no traffic".
- **No direct proof that scaling helped.** The capacity test (1 shard) and the gradual phase (2 shards) ran at the same
  rates, so they can be compared: at 40 ops/s read p99 was 480 ms on 1 shard and 349 ms on 2. A small table with this
  in `results.md` would answer "did the second shard help?" with numbers.
- **Open items from M4.** The monotonic-reads problem (M4 review, finding 7) and "the agent key limits a request, it
  doesn't let it in" (finding 5) are still open, and M5 doesn't mention them.

> **Response:**
> - **Two Lambda runs:** not changed. `ReservedConcurrentExecutions: 1` can't be used in the Learner Lab. The lab
>   allows only 10 Lambda runs at the same time, and AWS refuses any reserved concurrency that leaves fewer than 10
>   unreserved, so the stack update would fail. Every step of the Lambda is safe to repeat, and the double `finish`
>   changed nothing.
> - **"Down" mixes "slow" and "dead":** accepted. A replica that can't answer its status check in time can't answer
>   clients in time either, so for the store it is down. The alarms cleared by themselves when the load ended.
> - **The coordinator is the control path:** accepted, as in ADR 0023. When the coordinator is down, clients can't use
>   the store either, and the coordinator-down alarm reports it.
> - **No direct proof that scaling helped:** accepted. At 40 ops/s read p99 was 480 ms on 1 shard and 349 ms on 2.
> - **Open items from M4:** still open. They are not part of what M5 asks.
