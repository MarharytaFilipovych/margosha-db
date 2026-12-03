# Proposal

## Why

Milestone 5 of the capstone gets the store ready for production. In M4 the number of shards is fixed by the template,
a new shard gets new keys but the records it should own stay on the old shard (they read as "not found"), nobody
reacts to an alert except a human reading an e-mail, and there is no health or version endpoint. M5 adds autoscaling
on p99 latency, moving data when the ring changes, an ops agent that proposes what to do about alerts, health and
build-version endpoints, and a final benchmark with autoscaling turned on.

Scope of this change:
- **The 9-instance limit is the main constraint.** The stack uses 7 instances, 8 with the YCSB client. A shard of
  3 replicas does not fit next to them. How the store grows inside the limit is decided in an ADR before anything else.
- **The ops agent only proposes.** It does not execute anything. Letting it act behind a human approval gate bonus is left out.
- **No leader failover and no rolling deploys.** Leaders stay fixed per shard, as in M3 and M4.

## Decisions required before implementation (ADRs)

Each choice has its own ADR, written before the code. All six are now decided:
- **Capacity within the instance limit** (ADR 0022): the store runs `shard-a` always and adds `shard-b` (3 replicas
  each), so at most 8 instances with the YCSB client.
- **Autoscaling mechanism** (ADR 0023): a Lambda function starts and stops `shard-b`'s stopped nodes. `shard-b` is an
  extra shard, and the launch template does not change.
- **Scaling metric and thresholds** (ADR 0024, mandatory): the coordinator's p99, the highest of its operations. Up
  above 60 ms for 3 minutes, down below 30 ms for 15 minutes, 10 minutes cooldown, at least 600 requests a minute.
- **Rebalancing algorithm** (ADR 0025, mandatory): the new owner's leader pulls the moving records from the old
  owner's leader, and the ring switches at once. Old copies are kept and never read.
- **Form of the ops agent** (ADR 0026): a second Lambda on the alerts topic. The rules decide what is allowed, and
  Gemini (Gemini API) picks and explains.
- **Limits of the ops agent** (ADR 0027, mandatory): it reads only CloudWatch through read-only tools, proposes only
  an allowed action, never sees free alarm text, and has no client that can change anything.

## What Changes

- **Autoscaling:** a scaling rule on p99 latency adds a shard when p99 stays above the threshold and removes one when
  it stays below for N minutes, inside the bounds of ADRs 0024 and 0022. A new shard's nodes start, register with the
  coordinator, join the ring and start handling traffic.
- **Shard addition and removal:** the coordinator adds a shard to the ring when it joins, and can take a shard out of
  the ring before its nodes are stopped.
- **Data migration:** a background job copies only the keys whose owner changed on the ring to their new shard. While
  the copy runs, a key the new shard doesn't have yet is read from the old shard. Copied records keep their LWW version from M4,
  so a newer write is never overwritten by an older copy.
- **Rebalancing shown with numbers:** the dashboard gets the record count per shard and the number of active nodes,
  and the before and after shard sizes are written down.
- **Ops agent:** reads the alerts and metrics, proposes one action (rebalance, scale up, scale down, or do nothing)
  with its reasons, and never executes it.
- **Health and build version:** every node answers a health endpoint and an endpoint with the build version (the
  commit it was built from).
- **Final benchmark:** YCSB with autoscaling on, with a gradual load increase, a sudden spike and sustained high load.
  It records latency, throughput and active nodes over time, and compares the result with the M2 baseline.
- **BREAKING (for the routing rules):** the M2 rule "ring changes do not move data" is replaced. Records now move to
  their new owner when the ring changes.

## Capabilities

### New Capabilities

- `autoscaling`: the scaling rule (metric, thresholds, durations, cooldown, bounds), how nodes are added and removed,
  and how a new shard starts taking traffic.
- `shard-rebalancing`: moving records when a shard is added or removed: which keys move, the background copy, reads
  and writes while it runs, the switch-over, and showing the distribution before and after.
- `ops-agent`: the agent that reads alerts and metrics and proposes an action with its reasons, and the limits of what
  it may do.
- `node-health`: the health endpoint and the build-version endpoint on the coordinator and the replicas.

### Modified Capabilities

- `shard-routing`: shards can be added and removed while the store runs, and the M2 rule that ring changes do not
  move data is replaced by the rebalancing rules.
- `shard-replication`: a shard added by scaling has the replica set ADR 0022 decides.
- `observability`: the dashboard shows active nodes and records per shard, and node-down detection covers nodes added
  by scaling.
- `app-infrastructure`: the instance count, the placement of added shards, and the resources the autoscaling
  mechanism needs.
- `delivery-pipeline`: a deploy rolls out the nodes that scaling added as well, and waits for them.
- `kv-api`: the API specification documents the health, version and rebalancing endpoints.
- `benchmarking`: the M5 benchmark with autoscaling and its comparison with the M2 baseline.

## Impact

- **Code (`app/`):** `ring` (removing a shard, comparing two rings), `node` coordinator (shard removal, the migration
  job, routing while a migration runs, scaling metrics), `node` shard (listing the records of a ring range and
  accepting copied records with their version, clearing its data), Actuator health and build info for both roles.
  Two Python Lambda functions: the scaler and the ops agent.
- **API:** the client API is unchanged. New endpoints for health and version, and internal endpoints for shard
  removal and migration. `openapi.yaml` is updated.
- **Infrastructure and pipeline:** two scaling alarms, `shard-b`'s 3 nodes (kept stopped when not needed), both Lambda
  functions with their SNS topics and schedule, and the proposals topic. The launch template doesn't change, and the
  change-set preview from `M2.md` is still run first. The pipeline saves the Gemini key as an SSM parameter and
  pauses scaling during a deploy.
- **Dependencies:** `boto3` in both Lambda functions, and Google's Python SDK (`google-genai`) in the ops agent.
- **Documentation:** ADRs 0022–0027, `M5.md`, `m5/` notes (scaling test, rebalancing before and after, ops agent
  session, final benchmark), README M5 section, M5 AI critique, demo.
- **Not in this change:** the ops agent executing actions (bonus), leader failover, rolling deploys, vertical
  scaling, more than one shard added or removed at a time, moving data between existing shards without a ring change,
  the bonus tasks (throttling, analyst agent, cache).
