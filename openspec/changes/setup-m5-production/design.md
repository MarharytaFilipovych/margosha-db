# Design

## Context

M4 state (see the archived change `2026-11-22-setup-m4-operations`, `M4.md` and ADRs 0012–0021):
- One jar, two roles, Spring Boot 4.1 / Java 21. The coordinator routes writes to each shard's fixed leader and reads
  to R = 2 of its 3 replicas, and picks the Last-Write-Wins winner by the record's HLC version (ADR 0016).
- The ring (`HashRing`, MurmurHash3, 128 virtual nodes, ADR 0005) can only add shards. A shard joins it when its
  first replica registers (`ShardRegistryService.register`). Registrations live only in memory, and replicas register
  again every 10 s. ADR 0005 already showed that adding a third shard moves about 33% of the keys, all to the new
  shard.
- A replica keeps its records in memory and in its `replication.log` (ADR 0009). Followers find their leader through
  a fixed private IP from the template (`margosha.replica.leader-url`).
- Monitoring is CloudWatch (ADR 0013). Every node computes its own percentiles. The coordinator sends its own metrics
  and relays the replicas'. Alarms (node down per replica, p99 per operation on the coordinator, lag, availability)
  and the dashboard are static resources in `cfn/margosha-app.yaml`. The coordinator expects the replicas of
  `margosha.metrics.expected-shards` (ADR 0019), a fixed list.
- Infrastructure: 7 `t3.micro` nodes, each a separate `AWS::EC2::Instance` with a fixed private IP, all from one
  launch template. 8 with the YCSB client. The lab limit is 9 instances, and stopped instances count.
  **Changing the launch template replaces every node** and loses their logs (`M2.md`, "Before pushing a template
  change"). No NAT gateway, so the replicas reach only S3.
- The pipeline reboots the nodes it finds in the stack outputs and waits for 6 registrations by reading console
  output.
- In the Learner Lab, `LabRole` is the only role we can use. We cannot create a narrower role (M1), so least
  privilege for a new component must come from its code, not from IAM.

## Goals / Non-Goals

**Goals:**
- Every requirement in the delta specs can be shown on AWS: a scale-up under YCSB load, a migration with reads
  succeeding all the time, the before and after shard sizes on the dashboard, a scale-down, and an agent proposal for
  a real alert.
- Never more than 9 instances, counted in every state, including the moment a shard is added while YCSB runs.
- A migration never loses a record and never brings back a deleted one. The M4 LWW version decides between copies.
- Every significant choice is made in an ADR. This design lists the options and implements what the ADRs decide.
- No launch-template change, if the chosen options allow it.

**Non-Goals:**
- The agent executing anything.
- Leader failover, rolling deploys, vertical scaling.
- Scaling the coordinator. It stays one node.
- More than one migration at a time, splitting one shard into many, or moving keys between shards without a ring change.
- Changing the number of virtual nodes or the hash function.

## Decisions required first (ADRs)

The capacity ADR comes first, because the scaling metric, the mechanism and the rebalancing all depend on how many
shards are possible. The order in the tasks is 0022, 0023, 0024, 0025, 0026, 0027.

All six are now written. The options below are kept as they were before the ADRs. The chosen ones are: 0022 option A
(1 to 2 shards of 3), 0023 a Lambda with stopped nodes, 0024 the coordinator's p99, 0025 the new leader pulls and
writes go to the new owner at once, 0026 rules and Claude in a Lambda, 0027 CloudWatch-only reads through read-only
tools. The sections under "Decisions" implement them.

### ADR 0022: capacity within the instance limit
The limit is 9 instances, stopped ones included. The coordinator and the YCSB client take 2, so at most 7 are left for
replicas while benchmarking. A shard of 3 replicas next to the current 2 × 3 needs 10. Options:

| Option | Start | Maximum | Instances at the maximum with YCSB | What it gives up |
|---|---|---|---|---|
| **A. Start with 1 shard of 3** | 1 × 3 = 4 nodes | 2 × 3 | 1 + 6 + 1 = 8 | The start differs from M2–M4 (one shard), so the M2 comparison starts from another layout. Scale-up moves about 50% of the keys, not 33% |
| **B. Added shards have 1 replica** | 2 × 3 | 2 × 3 + 1 × 1 | 1 + 7 + 1 = 9 | The added shard has no copy (N = 1, W = 1, R = 1), so a lost node loses its records. Different N per shard means new code in quorums and alarms |
| **C. Every shard has 2 replicas** | 2 × 2 | 3 × 2 | 1 + 6 + 1 = 8 | Changes ADR 0007 for all shards: R + W > N with N = 2 forces W = 2 (a write fails when one replica is down) or R = 2 (a read fails when one replica is down) |
| **D. Grow by adding followers, not shards** | 2 × 3 | 2 × 4 | 1 + 8 + 1 = 10 | Over the limit, and it is not shard rebalancing. Rejected before the ADR |
| **E. Vertical: a bigger instance type** | 2 × 3 | 2 × 3 on `t3.small` | 8 | Not "new nodes join" concept, and it replaces the instances. Rejected before the ADR |

The ADR states the minimum and maximum number of shards, N / W / R for every shard, where an added shard's replicas
are placed (subnets, leader subnet), and the instance count in every state (start, during scale-up, at the maximum,
with and without YCSB).

### ADR 0023: autoscaling mechanism
The question: what starts and stops the nodes of a shard when the scaling rule fires, and how a new node learns its
shard ID, its role and its leader's address. Options:

| Option | How it works | For | Against |
|---|---|---|---|
| **EC2 Auto Scaling group** with a step scaling policy on a CloudWatch alarm | One group for the added shard, desired 0 or N. The alarm changes the desired count. A lifecycle hook delays termination until the records have moved | The "classic" AWS answer, scaling policies in CloudFormation | A group launches identical nodes with new IPs, so leader and followers need a way to tell who they are (coordinator or tags). Scale-in needs a lifecycle hook plus something that calls the coordinator. Must check `LabRole` allows groups and hooks |
| **Stopped nodes started on demand** (a warm pool we manage) | The added shard's nodes are in the template with fixed IPs, stopped. Scaling starts or stops them | Fixed IPs, so the leader address comes from the template as today. Fast start. Fits the 9-instance count, because stopped nodes count anyway | The nodes and their EBS volumes exist all the time (small cost). A started node holds old data, which must be thrown away first. Something still has to start and stop them |
| **The coordinator scales** | A scaler in the coordinator watches its own p99 (or the CloudWatch alarm state) and calls the EC2 API through `LabRole` (it has internet) | Sees the metric first hand, already drives the migration, no new AWS service | Control and data path on one node: if it is down, there is no scaling. Adds the AWS EC2 SDK to the jar |
| **A Lambda function on the alarm** | Alarm → SNS → Lambda. It starts or stops nodes, and tells the coordinator through SSM Run Command (a Lambda outside the VPC cannot reach the private coordinator address, and the VPC has no NAT for a Lambda inside it) | Scaling logic outside the nodes, defined in CloudFormation | One more runtime and language, SSM permissions, harder to test locally |
| **The pipeline on a schedule** | A scheduled GitHub Actions run checks the alarm and deploys more nodes | Reuses the pipeline | Schedules run at most every 5 minutes and often late. Not autoscaling. Rejected before the ADR |

The ADR must also say: where the scaling policy (thresholds, durations) is defined so that it is in the repository,
how scale-down waits for the migration before stopping nodes, what keeps two actions from overlapping, what a deploy
does during an action, and whether the launch template changes (and the migration if so).

### ADR 0024: scaling metric and thresholds (mandatory)
Which p99:
- **The coordinator's p99 per operation**, the one the M4 latency alarms use. It sees every client request. But it
  also grows when the coordinator itself is the bottleneck, and then a new shard does not help.
- **The coordinator's p99 of its calls to each shard.** Shows which shard is slow, still measured where clients feel
  it. Needs a new timer with a `shard` tag (small cardinality).
- **Each replica's own p99.** Only the handling time inside the replica, without the network and the coordinator's
  queue. Leaves out part of what clients feel.

Thresholds and durations:
- **Scale up at the SLO (100 ms, ADR 0014):** the SLO is already broken when scaling starts.
- **Scale up below the SLO (for example 50–70 ms for 3 minutes):** starts before the SLO breaks, with time left for
  the new shard to start and the migration to run. The migration time measured in the scaling test decides how early.
- **Scale down:** for example p99 below 20–30 ms for N = 10–15 minutes. Far enough below the scale-up threshold, so
  that removing a shard does not push p99 back over it (flapping).
- **Cooldown** after an action: at least the time a migration takes, so the next decision sees the new layout.
The ADR gives each number with its reason, based on the M3 and M4 benchmarks and the `t3.micro` CPU credit
behaviour (when credits run out, p99 grows, and a new shard brings fresh credits).

### ADR 0025: rebalancing algorithm (mandatory)
The ADR answers these questions:
- **Who copies:** the coordinator reads the moving records from the old shard and writes them to the new leader
  (simple, everything already goes through it, but the copy competes with client traffic on one `t3.micro`), versus
  the new leader pulls from the old leaders (less load on the coordinator, replicas can already reach each other, but
  a new replica-to-replica API across shards).
- **How moving keys are found:** the old shard lists its records whose routing key hashes into the ranges the new
  ring gives away (the coordinator sends the ranges, or the shard builds the new ring itself), versus a full scan of
  every record by the coordinator.
- **Writes during the copy:**
  - *Writes go to the new owner at once,* reads ask the new owner and fall back to the old shard. A copied record is
    stored only if its version is newer than what the new shard has (LWW, ADR 0016), so an older copy never
    overwrites a newer write. A delete on the new shard must leave a version (a tombstone) so the fallback does not
    bring the record back.
  - *Writes keep going to the old owner until the copy is done,* then a short catch-up copies what changed during the
    copy (from the old leader's log position), then the ring switches. Reads stay on the old owner until the switch.
  - *Writes go to both* during the copy. Twice the write cost, and a write that fails on one side is hard to explain.
- **After the switch-over:** delete the old copies (frees memory, more log entries) versus keep them and never read
  them (if the shard comes back later, stale data could appear, so they would need wiping on re-add).
- **Shard removal:** the same algorithm with the old and new ring swapped, run before the nodes stop.
- **Restart:** the coordinator saves the migration state (old ring, new ring, progress) in its data folder, versus
  starting the copy again from the beginning (possible because a copy that is not newer is ignored).
- **Pace:** a batch size and a pause between batches, so the copy does not push p99 up and trigger another scale-up.

### ADR 0026: form of the ops agent
- **Rules only:** a program applies the scaling rules and fills a text template with the numbers. Fully predictable,
  but the "reasoning" is a template, and it is not really an agent.
- **A language model (Claude) with read-only tools:** the model gets the alerts and metrics, calls read tools
  (alarm states, metric values over the last minutes, cluster and migration status) and must answer in a fixed
  shape: one action from the list, plus the reasons. Needs an Anthropic API key, kept as a GitHub secret and an SSM
  parameter, never in the repository. The model is one of the current Claude models, set in configuration.
- **Amazon Bedrock:** a model inside AWS, no outside key. Must check that the Learner Lab allows it in `us-east-1`.
- **A mix:** rules compute the facts and the allowed actions, the model picks one of the allowed actions and writes
  the reasons. The model cannot propose something the rules forbid.

Where it runs and what wakes it up:
- **A Lambda function on the alarm topic** (event-driven, outside the VPC, so it can call the model and CloudWatch,
  and it sends the proposal by e-mail through SNS).
- **A command on my machine** (run when an alert e-mail arrives, prints the proposal, or as MCP tools
  used from Claude Code, reusing the M4 MCP setup).
- **Inside the coordinator** (rejected before the ADR: an outside call and a secret on the data path).

### ADR 0027: limits of the ops agent's autonomy (mandatory)
The ADR decides:
- **What it may propose:** scale up, scale down, rebalance, no action. Nothing else (no restarts, no deletes, no
  alarm changes).
- **What it may read:** the tools or inputs it gets, all read-only, and nothing with record contents.
- **That it never executes,** and how that is enforced. `LabRole` can do everything, so IAM cannot limit it here. The
  limit comes from the code: the agent gets no write tool and no client that can write, and its answer is checked
  against the fixed list before it is shown.
- **Where proposals go** and how they are kept (e-mail, a file, CloudWatch Logs).
- **Prompt injection:** alert texts come from our template, metric names from our code, but values such as shard IDs
  come from registrations. The ADR says what is treated as data and what happens when an input looks like an
  instruction.
- **Why execution sits behind a human** (control question 7): what a wrong scale-down costs, and what the agent cannot
  see.

## Decisions

These implement what the ADRs decide. The alternatives are in the ADRs.

### 1. Ring changes
`HashRing` gets `removeShard` and a way to list the key ranges that change owner between two rings. The coordinator
keeps a current ring and, while a migration runs, the previous one. The shards in the ring and the removed shard IDs
are saved in `ring.properties` in the coordinator's data folder. So an added extra shard is still in the ring after
a coordinator restart, and a registration from a removed shard's still-running replicas does not add it back. The expected
replicas of ADR 0019 follow the shards in the ring instead of a fixed list.

### 2. Migration job
Implemented as ADR 0025 decides: the new owner's leader pulls the moving records from the old owner's leader. The
coordinator starts the pull, reads its progress, and reports it as metrics (`migration running`, `records copied`,
`records left`) and in a status endpoint.

Add `shard-b`: the coordinator first clears `shard-b`'s old data, then adds it to the ring. From then on, writes for
keys that move go to `shard-b`. The coordinator tells `shard-b`'s leader to pull, from `shard-a`'s leader, the
records the new ring gives to `shard-b`.

Remove `shard-b`: the same in reverse. The coordinator takes `shard-b` out of the ring, and `shard-a`'s leader pulls
all of `shard-b`'s records.

The copy: pages of 500 records with a short pause between them, each record with its HLC version, deletes included.
The receiving leader stores a record only if it is newer than its own copy, through the normal replicated write, so
its followers get it too.

Reads during the copy: the coordinator asks the new owner first. If it has no version of the key, it asks the old
owner. A key deleted on the new owner has a version, so it does not come back from the old owner.

Writes during the copy: if the new owner has no version of a moving key yet, the coordinator first copies that one
key from the old owner, then sends the write. So an update finds the record, and a create of an existing key still
fails.

Done: when the pull ends, the coordinator marks the migration done, and requests go only to the new owner.

Restart: the coordinator saves which shards are in the ring and whether the migration is done in its data folder.
After a restart of the coordinator or of a leader taking part, the copy starts again from the beginning.

New internal endpoints: on the replicas, list the records of the moving ranges (paged), store a record if newer, and
clear the replica's data. On the coordinator, add a shard, remove a shard, and the migration status. Replicas
already reach each other, so the network doesn't change.

### 3. Scaling
Implemented as ADRs 0024, 0022 and 0023 decide: a Lambda function starts and stops `shard-b`'s stopped nodes. The
scaling alarms are separate from the M4 alert alarms and do not send e-mails. The coordinator publishes active shards
and active nodes as metrics, so the dashboard and the benchmark can show them over time.

How the Lambda works:
- It runs when a scaling alarm changes state (through an SNS topic), and every minute (EventBridge schedule). The
  minute runs finish steps that take longer than one run can last (15 minutes). Each run looks at the current state
  and does at most one step. It keeps no state of its own, and logs every step to its CloudWatch log.
- It reaches the coordinator through SSM Run Command (a few seconds per call), asks it for the shard and migration
  status, and tells it to add or remove `shard-b`.
- After a fresh deploy CloudFormation starts all nodes. `shard-b` is an extra shard, so it is not in the ring, and
  the Lambda stops its idle nodes on its next run.

Scale up: the scale-up alarm fires, `shard-b` is not in the ring, and no action or cooldown is running. The Lambda
starts the 3 nodes. Later runs wait until they have registered, then tell the coordinator to add `shard-b`. The
coordinator moves the records (ADR 0025).

Scale down: the scale-down alarm fires, `shard-b` is in the ring, and no action or cooldown is running. The Lambda
tells the coordinator to remove `shard-b`, and the coordinator moves its records back. When the status says the move
is done, a later run stops the 3 nodes.

One action at a time: the Lambda acts only when no migration runs and the cooldown (ADR 0024) has passed since the
last action. The time of the last action is kept in an SSM parameter. While a node-down alarm fires, it does not
scale down.

Deploys: the pipeline pauses scaling through another SSM parameter before it deploys, and turns it back on
afterwards, also when the deploy fails. It does not deploy while a migration runs. Stopped nodes are not rebooted.
They run the new version when they are next started, because they read it from their tags.

### 4. Health and build version
Spring Boot Actuator `health` and `info`, exposed on the API port with no details shown. `info` shows the build
version and time from Maven's build info, with the version set by the pipeline to the commit (as `AppVersion`) and
`local` otherwise. A follower that is still catching up reports DOWN. The pipeline waits on these endpoints instead of
searching console output, where it can.

### 5. Monitoring for added shards
Alarms are static resources, so the node-down and lag alarms are defined in the template for every replica that can
exist (the maximum from ADR 0022 is small). The coordinator reports `up` only for replicas of shards in the ring, so
the alarms of a shard that is not running get no data and stay quiet ("no data" is not "down" for replica alarms,
ADR 0013). The dashboard gets active nodes, active shards, records per shard (from `margosha.replica.records`) and
the migration state.

### 6. Ops agent
Implemented as ADRs 0026 and 0027 decide: a second Lambda function (Python, `LabRole`), subscribed to the M4 alerts
topic. Each run:
1. Takes the alarm that fired from the SNS message. Only its name (checked against our list of alarms), state and
   numbers are kept. A description that differs from our template is dropped and noted.
2. The rules read alarm states and the last 15 minutes of metrics from CloudWatch (p99, error rate, lag, nodes up,
   records per shard, active shards, migration state) and work out the allowed actions: no scale-up at the maximum,
   no scale-down at the minimum or while a node-down alarm fires, nothing during a migration or the cooldown.
   Rebalance is allowed when no migration runs and a shard in the ring holds less than 40% or more than 60% of the
   records (the limit of the rebalancing spec).
3. Sends Claude (Anthropic API, model from configuration) the alarm, the allowed actions and read-only tools:
   `get_metric(name, minutes)` and `get_alarm_states()`, both built on CloudWatch reads and returning only names and
   numbers. Claude calls them as it needs, at most 8 times, and answers with one action and its reasons in a fixed
   JSON shape.
4. Checks the answer: one of the allowed actions, with reasons. Anything else, an API error or going over the tool
   limit is replaced by the rules' own proposal, marked as made without the model.
5. E-mails the proposal through its own SNS topic (not the alerts topic, so it doesn't wake itself up), and logs it
   with its inputs and the tool calls.

The function's AWS clients are wrapped so that only CloudWatch `GetMetricData` and `DescribeAlarms`, SSM
`GetParameter` for the key, and SNS `Publish` to the proposals topic can be called (ADR 0027). A unit test checks
this list. The coordinator sends the migration state as a metric (section 5), so the agent needs no SSM Run Command.

The Anthropic API key is the GitHub secret `ANTHROPIC_API_KEY`. The pipeline saves it as the SSM `SecureString`
parameter `/margosha/anthropic-key`, and the function reads it when it starts. The key is never logged.

### 7. Benchmark
YCSB runs from the bench client in three phases, using YCSB's `-target` rate: a gradual increase in steps, a sudden
jump, and a long run at high rate. The time series (p99, throughput, active nodes) come from CloudWatch, exported to
a CSV and a chart in `m5/benchmark/`. The comparable part uses the M2 workload and record count
(`m2/benchmark/procedure.md`).

## Risks / Trade-offs

- [A new shard pushes the account over 9 instances] → ADR 0022 counts every state. The mechanism refuses to start a
  node when the count would go over 9, and the scaling test checks the count.
- [A launch-template change replaces all 7 nodes and loses their data] → Prefer options that keep the launch
  template as it is. If it must change, plan it as `M2.md` says and run the change-set preview first.
- [The migration itself raises p99 and triggers another scale-up] → Copy in small batches with a pause, and a
  cooldown that covers the whole migration (ADRs 0024 and 0025).
- [A deleted record comes back from the old shard] → Deletes leave a version on the new owner, reads use LWW across
  old and new, and old copies are never read after the switch-over. Tested on its own.
- [The coordinator is the bottleneck, so adding shards does not lower p99] → ADR 0024 accepts this. The benchmark
  write-up says honestly if the coordinator was the limit.
- [Flapping between scale-up and scale-down] → Scale-down threshold well below scale-up, a long N, and a cooldown.
- [Scale-down during a node failure loses the only copy] → No scale-down while a node-down alarm fires, and the
  removed shard's nodes stop only after its records have moved.
- [A started node holds old data from an earlier time in the ring] → The coordinator clears `shard-b`'s data before
  adding it again (ADR 0025).
- [The agent proposes a harmful action, or is steered by text in its input] → Its code can't call anything that
  changes the store, its answer must be an allowed action, and free alarm text never reaches the model (ADR 0027).
- [The model API key leaks] → Kept as a secret and an SSM parameter, never logged, never in the repository.
- [`LabRole` denies something an option needs] → Checked with the CLI in `m5/checks/permissions.md`. Bedrock was
  refused, so the agent uses the Anthropic API (ADR 0026).

## Migration Plan

1. ADRs 0022–0027 first, after the permission check (done). ADR 0023 keeps the launch template as it is.
2. Application changes (ring removal, migration, health, scaling metrics) ship in one version. They do not change the
   log format, so replicas keep their data.
3. Template changes (scaling resources, alarms for added replicas, dashboard panels) deploy through the pipeline after
   a change-set preview that shows no `Replacement: True` or `Conditional` for the existing nodes.
4. Rollback: revert the commit and deploy. Before that, scale down to the starting shards, so that no records stay
   only on a shard the old version does not know.

## Open Questions

- Exact versions of the AWS SDK and the model SDK, fixed when they are added. They do not change the design.
