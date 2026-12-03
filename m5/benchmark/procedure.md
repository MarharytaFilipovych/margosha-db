# M5 benchmark procedure

**Spec:** `benchmarking` in `openspec/changes/archive/2026-12-03-setup-m5-production`.

**Words used here:**
- **ops/s:** operations a second. **Throughput** is how many operations a second the store really handled.
- **p99:** 99 out of 100 requests were faster than this time.
- **Target rate:** the rate YCSB tries to send. **Reached rate:** the rate it really gets.
- **Phase:** one part of the benchmark, made of several steps. Each step sends one target rate for a set time.
- **C:** the highest rate one shard handles with a p99 under 60 ms. The phases' rates are written as parts of C.
- **Migration:** copying records to the shard that owns them now, after a shard is added or removed.
- **Cooldown:** the 10 minutes after a scaling change, when the Lambda makes no new change.

**Scripts** (in this folder):
- [run-benchmark.sh](run-benchmark.sh): one YCSB run on the bench client. It is the M3 script with two additions:
  a target rate (`TARGET`, YCSB's `-target`) and a time limit (`DURATION`, YCSB's `maxexecutiontime`).
- [run-phase.sh](run-phase.sh): one phase on the bench client, with its steps run one after the other.
  It writes `steps.txt` with the UTC start and end of every step.
- [export_metrics.py](export_metrics.py): runs on the laptop after a phase.
  It takes the phase's minutes from CloudWatch and saves them as CSV files and two charts.
  They show the coordinator's p99, throughput, active nodes and the scaling steps.

**What M5 is compared with:** the [M2 procedure](../../m2/benchmark/procedure.md) and the [M2 results](../../m2/benchmark/results.md).
This procedure follows the M2 one and its M3 version ([m3/benchmark/procedure.md](../../m3/benchmark/procedure.md)).
The section [How this follows the M2 procedure](#how-this-follows-the-m2-procedure) shows which step is which.

YCSB runs on the bench client and talks to the coordinator's private address, as in M2.
What is new is that the number of shards changes during the benchmark.
The store starts with 1 shard. [ADR 0024](../../adr/0024-scaling-metric-and-thresholds.md) decides when it grows:
the scaling Lambda adds `shard-b` when the coordinator's p99 stays above 60 ms.

```
laptop ──ssh/scp──► margosha-bench (YCSB 0.17.0 + binding jar)
                        │ HTTP, coordinator's private IP:8080
                        ▼
                    coordinator ──► shard-a: leader + 2 followers         (always)
                                └─► shard-b: leader + 2 followers         (only after a scale-up)
                        ▲
   scaling Lambda ──────┘ starts and stops shard-b, adds and removes it (SSM Run Command)
```

## The parts of the benchmark

Four parts, all on the same 100,000 records:

1. **Gradual load increase.** The rate grows in 6 steps of 5 minutes. The store should add a shard somewhere in the
   middle. After the phase the load stops, and the store should remove the shard by itself.
2. **Sudden spike.** A short spike of 1 minute, which must not add a shard.
   Then a long spike of 10 minutes, which must.
3. **Sustained high load.** 30 minutes at a rate that 1 shard can't handle.
   It comes right after the spike, so it runs on 2 shards.
4. **M2-comparable runs.** The M2 workload with M2's settings, 3 times, on 2 shards, with autoscaling on.

The rates of parts 1 to 3 are written as parts of **C**.
C is measured in [step 5](#5-measure-c-the-capacity-of-one-shard), before the phases.
It is not fixed in advance, because it depends a lot on the nodes' CPU credits.
A `t3.micro` with 0 credits can use only 10% of its CPU.
The M5 checks saw a p99 of 600 ms on one shard at only about 33 reads a second
([scale_down.md](../checks/scale_down.md#6-the-cycles-after-it)). M3 handled about 1,000 ops/s on 2 shards.

| Phase | Steps (rate × length) | Total | What should happen |
|---|---|---|---|
| Gradual | 0.5C, 0.75C, 1C, 1.25C, 1.5C, 2C, each 5 min. Then no load for 40 min | 30 min + 40 min | Scale-up at about 1.25C to 1.5C. Scale-down about 15 minutes after the load stops |
| Spike | 0.5C 5 min, **3C 1 min**, 0.5C 5 min, **3C 10 min**, 0.5C 5 min | 26 min | No scale-up on the 1-minute spike. A scale-up on the 10-minute one |
| Sustained | 1.5C for 30 min, right after the spike | 30 min | Stays on 2 shards. p99 under 60 ms if 2 shards are enough. No scale-down |
| M2-comparable | 3 runs of 200,000 operations, 8 threads, no rate limit | about 15 min | Stays on 2 shards. Numbers for the M2 table |

Why these numbers:
- **5-minute steps.** The scale-up alarm needs 3 minutes in a row above 60 ms.
  Adding the shard then took 2.5 minutes in [scale_up.md](../checks/scale_up.md).
  So one step is long enough to see the alarm, and the next steps show the store on 2 shards.
- **The 1-minute spike.** The alarm looks at one value a minute.
  A 60-second spike touches at most 2 of those minutes, so it can't give 3 high minutes in a row.
  This shows that a short spike doesn't move records around.
- **The 10-minute spike.** It is longer than the alarm's 3 minutes plus the 2.5 minutes of adding a shard.
  So the store has 2 shards in its last minutes.
- **1.5C for the sustained phase.** It is more than 1 shard can handle, but only about 0.75C for each of 2 shards.
  So the phase shows whether 2 shards really handle what 1 shard can't.
- **The lowest rate is 0.5C, and it must be at least 10 ops/s.**
  The alarms ignore a minute with fewer than 600 requests: it doesn't count for adding a shard, and it counts as quiet
  for removing one (ADR 0024). So C must be at least 20.
- **40 minutes after the gradual phase.** That is 15 quiet minutes for the scale-down alarm, about 2 minutes to copy
  the records back and stop the nodes, then the 10-minute cooldown. Only then can the spike add a shard again.

How a step runs: YCSB with `-target <rate>` and `-p maxexecutiontime=<seconds>`, with **16 threads**.
It runs workload A on the loaded records.
With a target rate, YCSB waits between operations to keep to that rate.
When the store is slower, each thread waits for its answer, so YCSB sends less than the target.
So a reached rate lower than the target means the store was overloaded. Both numbers go into the results.

## What stays the same in every run

| | Value | Same as M2? |
|---|---|---|
| YCSB | 0.17.0 release (`/opt/ycsb` on the bench client) | yes |
| Workload | **A** (`workloada`): 50% read, 50% update, some keys chosen much more often than others (zipfian) | yes ([why A](../../m2/benchmark/procedure.md#workload)) |
| Table | `usertable`, partition key `ycsb_key`, no sort key | yes |
| Record | 10 fields × 100 bytes (YCSB default) | yes |
| `recordcount` | **100,000** | yes |
| M2-comparable runs | `operationcount` **200,000**, **8** threads, no rate limit | yes |
| Phases | 16 threads, a target rate per step, a time limit per step | **new** |
| Nodes | coordinator + 1 or 2 shards of 3 replicas (leader + 2 followers), `t3.micro`, standard credits | **new** (M2: coordinator + 2 single-node shards) |
| Replication | N = 3, W = 2, R = 2 (written to `params.txt`) | **new**, as in M3 |
| Autoscaling | on, 1 to 2 shards (ADRs 0022 to 0024). Paused only while emptying the store, loading it and measuring C | **new** |
| Bench client | `t3.small`, **unlimited** credits during the benchmark | as in M3 (M2: standard) |
| Instances | 8 the whole time: the coordinator, 6 replicas (3 of them stopped at times), the bench client | M2: 4 |

M2 had a single run right after the load.
Here the M2-comparable part is 3 runs and their median (the middle value), as in M3.
That is because p99 changes a lot from one run to the next ([M3 results](../../m3/benchmark/results.md)).

---

## Steps

One terminal window runs the steps. A second window shows the scaling state while the phases run ([step 0](#0-session-setup)).

PowerShell doesn't care about capital letters in names, so `bench` runs `Bench` there.
That's why a helper is written in small letters when the command is the same on both systems.

### 0. Session setup

Run sections 1 and 2 of [m5/checks/setup.md](../checks/setup.md) as they are.
They define the helpers (`Ip`, `Out`, `Coord`, `Show-Log`, `Wait-Log`, `Utc`, `Instances`, `Records`, `Steps`,
`Bench` and the bash versions), open the API to your IP, turn on the bench client and switch it to unlimited credits.

Then add the helpers of this benchmark:
- `Via-Coord` / `via_coord`: runs a command on a replica over SSH, through the coordinator (as in M3).
- `Status` / `status`: a replica's replication status.
- `Credits` / `credits`: the CPU credits of every running node.
- `State` / `state`: one line with the two scaling alarms, the ring, the migration, `shard-b`'s nodes, the pause flag and the last scaling action.

Windows (PowerShell):
```powershell
function Via-Coord($ip) {
  ssh -i $PEM -o StrictHostKeyChecking=accept-new `
    -o "ProxyCommand=ssh -i $PEM -o StrictHostKeyChecking=accept-new -W %h:%p ec2-user@$COORD_PUB" "ec2-user@$ip" @args
}
function Status($ip) { Coord "curl -s -m 5 http://${ip}:8080/replication/status; echo" }
function Credits {
  foreach ($name in 'coordinator', 'shard-a-1', 'shard-a-2', 'shard-a-3', 'shard-b-1', 'shard-b-2', 'shard-b-3') {
    $id = Ip $name InstanceId
    if ($id -eq 'None') { "$name not running"; continue }
    $value = aws cloudwatch get-metric-statistics --namespace AWS/EC2 --metric-name CPUCreditBalance `
      --dimensions "Name=InstanceId,Value=$id" --statistics Minimum --period 300 `
      --start-time (Get-Date).ToUniversalTime().AddMinutes(-15).ToString("s") --end-time (Get-Date).ToUniversalTime().ToString("s") `
      --query "sort_by(Datapoints,&Timestamp)[-1].Minimum" --output text
    "$name $value"
  }
}
function State {
  $alarms = aws cloudwatch describe-alarms --alarm-names margosha-app-scale-up margosha-app-scale-down --query "MetricAlarms[].[AlarmName,StateValue]" --output text
  $ring   = curl.exe -s "$API/ring"
  $move   = curl.exe -s "$API/migration"
  $nodes  = aws ec2 describe-instances --filters "Name=tag:Name,Values=margosha-shard-b-*" --query "Reservations[].Instances[].State.Name" --output text
  $paused = aws ssm get-parameter --name /margosha/scaling/paused --query Parameter.Value --output text
  $last   = aws ssm get-parameter --name /margosha/scaling/last-action --query Parameter.Value --output text
  "$(Utc) $($alarms -join ' ') | ring $ring | migration $move | shard-b $nodes | paused $paused | last $last"
}
$VERSION   = aws cloudformation describe-stacks --stack-name margosha-app --query "Stacks[0].Parameters[?ParameterKey=='AppVersion'].ParameterValue" --output text
$SHARD_A   = 'shard-a-1', 'shard-a-2', 'shard-a-3' | ForEach-Object { Ip $_ }
"version $VERSION, shard-a replicas $SHARD_A"
```

macOS / Linux:
```bash
via_coord() {
  ssh -i "$PEM" -o StrictHostKeyChecking=accept-new \
    -o "ProxyCommand=ssh -i $PEM -o StrictHostKeyChecking=accept-new -W %h:%p ec2-user@$COORD_PUB" "ec2-user@$1" "$2"
}
status() { coord "curl -s -m 5 http://$1:8080/replication/status"; echo; }
credits() {
  for name in coordinator shard-a-1 shard-a-2 shard-a-3 shard-b-1 shard-b-2 shard-b-3; do
    id=$(node_ip "$name" InstanceId)
    if [ "$id" = "None" ]; then echo "$name not running"; continue; fi
    value=$(aws cloudwatch get-metric-statistics --namespace AWS/EC2 --metric-name CPUCreditBalance \
      --dimensions "Name=InstanceId,Value=$id" --statistics Minimum --period 300 \
      --start-time "$(date -u -v-15M +%Y-%m-%dT%H:%M:%S 2>/dev/null || date -u -d '-15 min' +%Y-%m-%dT%H:%M:%S)" \
      --end-time "$(date -u +%Y-%m-%dT%H:%M:%S)" --query "sort_by(Datapoints,&Timestamp)[-1].Minimum" --output text)
    echo "$name $value"
  done
}
state() {
  alarms=$(aws cloudwatch describe-alarms --alarm-names margosha-app-scale-up margosha-app-scale-down --query "MetricAlarms[].[AlarmName,StateValue]" --output text | tr '\n\t' '  ')
  ring=$(curl -s "$API/ring")
  move=$(curl -s "$API/migration")
  nodes=$(aws ec2 describe-instances --filters "Name=tag:Name,Values=margosha-shard-b-*" --query "Reservations[].Instances[].State.Name" --output text)
  paused=$(aws ssm get-parameter --name /margosha/scaling/paused --query Parameter.Value --output text)
  last=$(aws ssm get-parameter --name /margosha/scaling/last-action --query Parameter.Value --output text)
  echo "$(utc) $alarms | ring $ring | migration $move | shard-b $nodes | paused $paused | last $last"
}
VERSION=$(aws cloudformation describe-stacks --stack-name margosha-app --query "Stacks[0].Parameters[?ParameterKey=='AppVersion'].ParameterValue" --output text)
SHARD_A=$(for n in shard-a-1 shard-a-2 shard-a-3; do node_ip $n; done | tr '\n' ' ')
echo "version $VERSION, shard-a replicas $SHARD_A"
```
The last line must print the version and 3 private IPs.

Copy the two bench scripts to the bench client.
Then mark them as "can be run" again, because a copy from Windows loses that mark:

```bash
scp -i "$PEM" m5/benchmark/run-benchmark.sh m5/benchmark/run-phase.sh "ec2-user@${BENCH_IP}:"
```
```bash
bench "chmod +x run-benchmark.sh run-phase.sh"
```

**The second window.** Open a new terminal in the repository root.
Run section 1 of [setup.md](../checks/setup.md) and the `State` / `state` function above there.
During the phases, keep this loop running in it. Ctrl+C stops it.

Windows (PowerShell):
```powershell
while ($true) { state; Start-Sleep 60 }
```

macOS / Linux:
```bash
while true; do state; sleep 60; done
```

### 1. Deploy the commit to benchmark

As in [M3, step 1](../../m3/benchmark/procedure.md#1-deploy-the-commit-to-benchmark): push it to `main` or start the
pipeline by hand. Then run step 0 again so that `$VERSION` is the new version.
Check that its jars are in the bucket. It must list `margosha.jar` and `margosha-ycsb-binding.jar`:

```bash
aws s3 ls "s3://$(out ArtifactsBucketName)/releases/$VERSION/"
```

### 2. Check the starting state

```bash
state
instances
credits
```

Expected:
- Both scaling alarms are `OK`.
  The scale-down alarm may be `ALARM` while the store has no load. With 1 shard, that does nothing.
- The ring is `{"shards":["shard-a"],"replicas":{"shard-a":3,"shard-b":0}}`, and the migration is `"running":false`.
- `shard-b`'s 3 nodes are `stopped`, and the pause flag is `paused false`.
- The last action has `"done": true` and is more than 10 minutes old, so no cooldown runs.
- There are 8 instances: the coordinator, 6 replicas and the bench client.
- Every running node has **at least 50 credits**. The phases keep `shard-a`'s leader busy for about 2 hours.
  If a node has fewer, wait (a `t3.micro` earns 12 credits an hour) or write it into the results.

### 3. Start from an empty store

This is done as in [M3, step 3](../../m3/benchmark/procedure.md#3-start-from-an-empty-store), but only for the
coordinator and `shard-a`'s 3 replicas.
`shard-b`'s nodes are stopped. [ADR 0025](../../adr/0025-rebalancing-algorithm.md) says who clears their old records:
the coordinator does it when `shard-b` is added again.
The coordinator's data folder also holds `ring.properties`.
Without it, the coordinator starts with only `shard-a` in the ring, which is the starting state.

**This deletes all data in the store.**

First pause scaling, so the Lambda doesn't act while the nodes restart. It stays paused until the end of step 5:

```bash
aws ssm put-parameter --name /margosha/scaling/paused --type String --value true --overwrite
```

Then stop the service, empty the data folder and start it again on the 4 nodes:

Windows (PowerShell):
```powershell
$WIPE = "sudo systemctl stop margosha && sudo find /var/lib/margosha -mindepth 1 -delete && echo stopped and emptied"
Coord $WIPE
foreach ($ip in $SHARD_A) { Via-Coord $ip $WIPE }
Coord "sudo systemctl start --no-block margosha"
foreach ($ip in $SHARD_A) { Via-Coord $ip "sudo systemctl start --no-block margosha" }
```

macOS / Linux:
```bash
WIPE="sudo systemctl stop margosha && sudo find /var/lib/margosha -mindepth 1 -delete && echo stopped and emptied"
coord "$WIPE"
for ip in $SHARD_A; do via_coord "$ip" "$WIPE"; done
coord "sudo systemctl start --no-block margosha"
for ip in $SHARD_A; do via_coord "$ip" "sudo systemctl start --no-block margosha"; done
```
Each of the 4 nodes prints `stopped and emptied`.

Wait 90 seconds, then check that `shard-a`'s 3 replicas registered again and are empty:

Windows (PowerShell):
```powershell
Start-Sleep 90
curl.exe -s "$API/ring"; ""
foreach ($ip in $SHARD_A) { Status $ip }
```

macOS / Linux:
```bash
sleep 90
curl -s "$API/ring"; echo
for ip in $SHARD_A; do status "$ip"; done
```
Expected: `{"shards":["shard-a"],"replicas":{"shard-a":3,"shard-b":0}}` and `"lastVersion":0` on every replica.
If not, wait 30 s and run them again.

### 4. Load the 100,000 records

Scaling is still paused, so the load runs on 1 shard and doesn't scale the store up.
The load is not one of the phases. It only prepares the records.
In the M5 checks a load scaled the store up by itself ([scale_up.md, step 2](../checks/scale_up.md#2-load-the-records)),
and then the gradual phase would start on 2 shards.

```bash
bench "LABEL=load OPERATIONS=1000 ./run-benchmark.sh"
```
It loads with 8 threads (as M2), then does a short run of 1,000 operations. It ends with `No failed operations.`
Write down the load's throughput and duration from the `== load ==` lines.
The `[INSERT], Operations` line must say 100000.

In the load, a YCSB thread whose insert fails stops for good, and its other records are never written.
The first try of this benchmark wrote only 75,442 records that way, after 4 inserts got a `503` from a busy leader.
The leader had saved those records, but answered after the coordinator's 2-second limit.
So the script tries a failed insert again up to 5 times, 3 seconds apart.
The YCSB binding counts an insert answered with `409` ("already exists") as saved, because YCSB inserts every key
once, so `409` means an earlier try of that insert was saved.

Then check the record count on `shard-a`. It must show `shard-a 100000`.
The count reaches CloudWatch within 2 minutes:

```bash
records
```

### 5. Measure C, the capacity of one shard

Scaling is still paused. Run 5 steps of 2 minutes on 1 shard, about 10 minutes:

```bash
bench "PHASE=capacity STEPS=20:120,40:120,80:120,160:120,320:120 ./run-phase.sh"
```

For each step it prints the reached throughput and the p99 of reads and updates in µs.
**C is the highest target where the reached throughput is at least 95% of the target.**
**Both p99 values must also be at most 60,000 µs (60 ms) at that target.**
- If even the 320 step passes, take C from a second, faster test:
  `bench "PHASE=capacity2 STEPS=480:120,640:120,960:120 ./run-phase.sh"`.
- If C is under 20, the lowest phase rate would be under 10 operations a second.
  The 600-requests rule of ADR 0024 would then ignore it.
  Check `credits`: a node at 0 credits is held at 10% CPU.
  Wait for credits, or write the low C into the results and use C = 20.

Write C down, and set it in both windows. 40 is only an example, so use the measured value:

Windows (PowerShell):
```powershell
$C = 40
function Rate($factor) { [int][math]::Round($factor * $C) }
```

macOS / Linux:
```bash
C=40
rate() { awk -v f="$1" -v c="$C" 'BEGIN { printf "%d", f * c + 0.5 }'; }
```

**Turn scaling on again.** Measuring C pushed p99 over 60 ms.
So first wait until the scale-up alarm is `OK`, which takes about 3 minutes without load.
Otherwise the Lambda would add `shard-b` at once, before the gradual phase.

```bash
aws cloudwatch describe-alarms --alarm-names margosha-app-scale-up --query "MetricAlarms[0].StateValue" --output text
```
```bash
aws ssm put-parameter --name /margosha/scaling/paused --type String --value false --overwrite
```
Run the first command until it prints `OK`, then the second one. Then check `state`: `paused false`, 1 shard.

### 6. Phase 1: gradual load increase

Start it in the background on the bench client, so that it goes on if the SSH connection drops. It takes 30 minutes:

Windows (PowerShell):
```powershell
$GRADUAL = "$(Rate 0.5):300,$(Rate 0.75):300,$(Rate 1):300,$(Rate 1.25):300,$(Rate 1.5):300,$(Rate 2):300"
$GRADUAL
Bench "nohup env PHASE=gradual STEPS=$GRADUAL ./run-phase.sh > gradual.out 2>&1 < /dev/null &"
```

macOS / Linux:
```bash
GRADUAL="$(rate 0.5):300,$(rate 0.75):300,$(rate 1):300,$(rate 1.25):300,$(rate 1.5):300,$(rate 2):300"
echo "$GRADUAL"
bench "nohup env PHASE=gradual STEPS=$GRADUAL ./run-phase.sh > gradual.out 2>&1 < /dev/null &"
```

Follow it. Ctrl+C stops only the `tail`, not the phase:
```bash
bench "tail -f gradual.out"
```

Watch the second window. Write down the times you see:
- the step where the scale-up alarm goes to `ALARM`
- `shard-b`'s nodes `pending` → `running`, the ring with 2 shards, the migration `running` and then `false`

When `gradual.out` ends with `Phase gradual done.`, **don't send any load for 40 minutes**.
In the second window, the scale-down alarm goes to `ALARM` after about 15 minutes.
Then the ring goes back to `shard-a` only, the migration copies `shard-b`'s records back, and `shard-b`'s nodes stop.
The phase is ready for the next step when the last action is a `scale-down` with `"done": true`.
That action must also be more than 10 minutes old.

Then get the scaling steps of the whole window, as in the checks:

```bash
steps 2h
```

If the store didn't scale up at all during the gradual phase, the 2C step was still under 60 ms.
Write it down as it happened, and use 1.5 times the old C as the new C for the next phases.

### 7. Phases 2 and 3: spike, then sustained high load

Check `state` and `credits` first: 1 shard, `shard-b` stopped, no cooldown, the nodes with at least 20 credits.

If p99 was already above 60 ms at 0.5C in the gradual phase, a base rate of 0.5C scales the store up by itself, and
the 1-minute spike tests nothing. That happened in the first run ([results.md](results.md#phase-2-sudden-spike)).
Then use a base of 5 ops/s, which is under the 600-requests guard, and 2C for the spikes:
`5:300,<2C>:60,5:300,<2C>:600,5:300`.
A step with a rate below the thread count runs on as many threads as its rate, because YCSB 0.17 crashes when a thread
gets less than about 0.5 operations a second.

The two phases run one after the other in one background command.
So the sustained phase starts on the 2 shards the spike left. Both take 56 minutes:

Windows (PowerShell):
```powershell
$SPIKE     = "$(Rate 0.5):300,$(Rate 3):60,$(Rate 0.5):300,$(Rate 3):600,$(Rate 0.5):300"
$SUSTAINED = "$(Rate 1.5):1800"
"$SPIKE / $SUSTAINED"
Bench "nohup sh -c 'PHASE=spike STEPS=$SPIKE ./run-phase.sh && PHASE=sustained STEPS=$SUSTAINED ./run-phase.sh' > spike-sustained.out 2>&1 < /dev/null &"
```

macOS / Linux:
```bash
SPIKE="$(rate 0.5):300,$(rate 3):60,$(rate 0.5):300,$(rate 3):600,$(rate 0.5):300"
SUSTAINED="$(rate 1.5):1800"
echo "$SPIKE / $SUSTAINED"
bench "nohup sh -c 'PHASE=spike STEPS=$SPIKE ./run-phase.sh && PHASE=sustained STEPS=$SUSTAINED ./run-phase.sh' > spike-sustained.out 2>&1 < /dev/null &"
```

Follow it:
```bash
bench "tail -f spike-sustained.out"
```

In the second window, expect:
- The 1-minute spike (step 2): p99 goes up, but the scale-up alarm stays `OK`.
- The 10-minute spike (step 4): the scale-up alarm goes to `ALARM` after about 3 minutes.
  Then `shard-b` starts, joins the ring, and its records are copied.
- The sustained phase: 2 shards all the time.

The phases are done when the file ends with `Phase sustained done.`

### 8. The M2-comparable runs

Start them **right after** the sustained phase. Without load for 15 minutes the store would scale down to 1 shard.
But not before: `spike-sustained.out` must end with `Phase sustained done.`, or the two loads overlap.
Check `state` first: 2 shards in the ring, no migration running.

A run of 200,000 operations takes about 2 minutes at M2's speed. If the store is much slower (in the first run of this
benchmark it reached about 63 ops/s, so one run would take 50 minutes), add `OPERATIONS=20000` and write it into the
results. A dropped SSH connection stops a run started in the foreground, so it is safer to start each run with
`nohup`, as the phases are, and follow it with `tail -f`:
`bench "nohup env LABEL=m2-run1 SKIP_LOAD=1 COMMIT=$VERSION ./run-benchmark.sh > m2-run1.out 2>&1 < /dev/null &"`.

Then do the 3 runs with M2's settings.
These are workload A, 100,000 records, 200,000 operations, 8 threads and no rate limit.
Run them one at a time and check `credits` after each.
If a node has fewer than 5 credits, its CPU is being slowed down, so repeat that run after a wait.

```bash
bench "LABEL=m2-run1 SKIP_LOAD=1 COMMIT=$VERSION ./run-benchmark.sh"
```
```bash
credits
```
```bash
bench "LABEL=m2-run2 SKIP_LOAD=1 COMMIT=$VERSION ./run-benchmark.sh"
```
```bash
credits
```
```bash
bench "LABEL=m2-run3 SKIP_LOAD=1 COMMIT=$VERSION ./run-benchmark.sh"
```
```bash
credits
```

Each run ends with `No failed operations.` or lists the failures. The scale-up alarm may fire during the runs.
The store is at its maximum of 2 shards, so the Lambda does nothing, and that is part of the result.
Check `state` after the last run: still 2 shards.

### 9. Check the nodes

As in M3, step 5: no node logged an error or ran out of heap, and every follower has all of its leader's entries.

Windows (PowerShell):
```powershell
foreach ($name in 'coordinator', 'shard-a-1', 'shard-a-2', 'shard-a-3', 'shard-b-1', 'shard-b-2', 'shard-b-3') {
  $id = Ip $name InstanceId
  if ($id -ne 'None') { "--- $name"; Show-Log $id "OutOfMemoryError|ERROR \d+ ---" }
}
foreach ($name in 'shard-a-1', 'shard-a-2', 'shard-a-3', 'shard-b-1', 'shard-b-2', 'shard-b-3') { Status (Ip $name) }
```

macOS / Linux:
```bash
for name in coordinator shard-a-1 shard-a-2 shard-a-3 shard-b-1 shard-b-2 shard-b-3; do
  id=$(node_ip "$name" InstanceId)
  if [ "$id" != "None" ]; then echo "--- $name"; show_log "$id" "OutOfMemoryError|ERROR [0-9]+ ---"; fi
done
for name in shard-a-1 shard-a-2 shard-a-3 shard-b-1 shard-b-2 shard-b-3; do status "$(node_ip $name)"; done
```
Only the `---` lines must be printed. In the statuses, each follower's `lastVersion` must equal its leader's.

Switch the bench client back to standard credits:

```bash
aws ec2 modify-instance-credit-specification --instance-credit-specifications "InstanceId=$BENCH,CpuCredits=standard"
```

### 10. Copy the outputs into the repository

The bench client has one folder per run or phase in `~/results`: the load (`…-load`), `…-capacity`, `…-gradual`,
`…-spike`, `…-sustained` and `…-m2-run1` to `…-m2-run3`.
A phase folder has `steps.txt` and one folder per step with `params.txt`, the workload file, `run.txt` and `run.log`.
The `.out` files hold what the phases printed.

The bench client is new for this benchmark, so `~/results` holds only these folders. First make the folder:

Windows (PowerShell):
```powershell
New-Item -ItemType Directory -Force m5/benchmark/raw
```

macOS / Linux:
```bash
mkdir -p m5/benchmark/raw
```

Then copy the outputs into it:

```bash
scp -i "$PEM" -r "ec2-user@${BENCH_IP}:results/*" m5/benchmark/raw/
```
```bash
scp -i "$PEM" "ec2-user@${BENCH_IP}:*.out" m5/benchmark/raw/
```

### 11. Export the phases from CloudWatch

For each phase, [export_metrics.py](export_metrics.py) reads the phase's `steps.txt`.
It writes these files into the phase folder:
- `cloudwatch-metrics.csv`: one line a minute.
  It has the coordinator's p99 of read, update and create, their request counts, operations a second, server errors,
  shards, active nodes, migration running and records left.
- `scaling-steps.csv`: the scaling Lambda's steps in the window, with their times and trace IDs.
- `steps-summary.csv`: YCSB's numbers of each step (target, reached throughput, avg / p95 / p99, failed operations).
- `latency.png`: p99 per operation with the 30, 60 and 100 ms lines, and the active nodes.
- `throughput.png`: requests a minute per operation, with the active nodes, the shards and the migration.

Both charts have the same time axis.
They show the scaling steps (red) and the rate changes (grey) as vertical lines.

Each window starts 5 minutes before its phase.
The gradual phase's window also has the 40 minutes of the scale-down after it.
The sustained phase's window also has the 20 minutes after it.
Those minutes cover the M2-comparable runs, which have no `steps.txt` of their own.

Windows (PowerShell):
```powershell
python m5/benchmark/export_metrics.py (Get-ChildItem m5/benchmark/raw -Directory -Filter *-capacity).FullName --after 5
python m5/benchmark/export_metrics.py (Get-ChildItem m5/benchmark/raw -Directory -Filter *-gradual).FullName --after 40
python m5/benchmark/export_metrics.py (Get-ChildItem m5/benchmark/raw -Directory -Filter *-spike).FullName
python m5/benchmark/export_metrics.py (Get-ChildItem m5/benchmark/raw -Directory -Filter *-sustained).FullName --before 0 --after 20
```

macOS / Linux:
```bash
python3 m5/benchmark/export_metrics.py m5/benchmark/raw/*-capacity --after 5
python3 m5/benchmark/export_metrics.py m5/benchmark/raw/*-gradual --after 40
python3 m5/benchmark/export_metrics.py m5/benchmark/raw/*-spike
python3 m5/benchmark/export_metrics.py m5/benchmark/raw/*-sustained --before 0 --after 20
```
Each prints its window, the number of minutes and scaling steps, and `Written into …`.
Run it within 15 days, because CloudWatch keeps one-minute values only that long.

Also take two screenshots of the dashboard (`margosha-app`) over the whole benchmark, into `m5/benchmark/images/`:
"Scaling: shards in the ring and nodes serving the store" and "Coordinator latency".
They show all phases on one picture.

### 12. Turn off the bench client

This is done as in [scale_down.md, step 7](../checks/scale_down.md#7-turn-off-the-bench-client):

```bash
aws cloudformation deploy --stack-name margosha-app --template-file cfn/margosha-app.yaml --s3-bucket "margosha-artifacts-$(aws sts get-caller-identity --query Account --output text)" --s3-prefix templates --parameter-overrides BenchClient=false --no-fail-on-empty-changeset
```

Then check that the store still answers, by writing and reading one record in `usertable`:

Windows (PowerShell):
```powershell
Invoke-RestMethod -Method Post -Uri "$API/tables/usertable/records" -ContentType 'application/json' -Body '{"ycsb_key":"after-bench","field0":"x"}'
Invoke-RestMethod "$API/tables/usertable/records/after-bench"
```

macOS / Linux:
```bash
curl -s -X POST "$API/tables/usertable/records" -H 'Content-Type: application/json' -d '{"ycsb_key":"after-bench","field0":"x"}'; echo
curl -s "$API/tables/usertable/records/after-bench"; echo
```
Expected: the record twice. The store goes back to 1 shard by itself 15 minutes later.

## What goes into results.md

- C and how it was found (the capacity steps).
- For each phase: the target and reached rate of each step, `latency.png` and `throughput.png`, and the times of the
  scaling steps (alarm, `start-nodes`, `add-shard`, `finish`, `remove-shard`, `stop-nodes`).
  What the store did at each change of rate.
- The M2-comparable runs: throughput and avg / p95 / p99 per operation of each run and their median, next to M2 (and
  M3), with the reason for each difference. This answers control question 8.
- The CPU credits before and after, the failed operations, and anything that went differently from this procedure.
- The alert and proposal e-mails that arrived during the benchmark, if any.
  The latency alerts can fire during the spike.

## How this follows the M2 procedure

| M2 step | Here |
|---|---|
| 0. Session setup | Step 0, with the helpers of the M5 checks |
| 1. Deploy the commit | Step 1, as in M3 |
| 2. Turn on the bench client | Step 0, through [setup.md](../checks/setup.md), with unlimited credits as in M3 |
| 3. Start from an empty store | Step 3: a reboot no longer empties the store (M3), and only `shard-a` runs at the start |
| 4. Check the CPU credits | Steps 2, 7 and 8 (`credits`) |
| 5. Trial run | Step 5: here it finds the rate 1 shard can serve, not the thread count. The thread count stays 8 for the M2 runs |
| 6. The benchmark run | Steps 4 and 8 (load and M2-comparable runs), plus the three phases (steps 6 and 7) |
| 7. Copy the outputs | Step 10, plus the CloudWatch export (step 11) |
| 8. Turn off the bench client | Step 12 |
