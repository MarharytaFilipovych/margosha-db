# ADR 0023: Autoscaling mechanism

## Context

[ADR 0022](0022-capacity-within-instance-limit.md) lets the store run 1 or 2 shards: `shard-a` always, `shard-b` only
when it is needed. Something must start `shard-b`'s 3 nodes when p99 is high, and stop them when it is low, after
their records have moved back to `shard-a`.

Each node reads its shard, role and leader IP from its EC2 tags in the boot script. Changing the boot script changes
the launch template, which replaces every node and loses their data. All options below are allowed in the lab.

## Alternatives considered

- **The coordinator scales.** It reads the alarm state and starts or stops `shard-b` itself. The least changes, but the
  scaling logic runs next to client traffic on the node that was already the bottleneck in M2. Rejected.
- **EC2 Auto Scaling groups.** The classic AWS answer, and new nodes start empty. However, new nodes get new IPs, so
  followers can't get their leader's IP from a tag. That needs a boot-script change (every node replaced once), and
  scale-in still needs a Lambda or the coordinator to move the records first. Rejected.
- **A Lambda function, with `shard-b`'s nodes kept stopped.** The nodes stay in the template with fixed IPs, so tags
  and the boot script don't change. The logic runs outside the nodes. But it is a second program, and a scale-down
  takes longer than one Lambda run can last (15 minutes).

## Decision

We use **a Lambda function that starts and stops `shard-b`'s stopped nodes.**

- **The rule** is two CloudWatch alarms in `cfn/margosha-app.yaml`, one to scale up and one to scale down.
- **The Lambda** (Python, `LabRole`) runs when an alarm changes state and once a minute. It reaches the coordinator
  through SSM, because it runs outside the VPC.
- **`shard-b` is a standby shard.** It joins the ring only when the Lambda adds it, not when its replicas register.
- **One action at a time.** No scaling during a migration, during the cooldown, or during a deploy.

## Consequences

- No launch-template change and no new instance. `shard-b`'s nodes exist all the time, stopped or running.
- A scale-up takes about 1 to 2 minutes until the nodes run, plus the migration.
- If the coordinator is down, nothing scales. Clients can't use the store then anyway.
- A restarted `shard-b` node still holds the data from its last time in the ring, which must be cleared first.
- The stopped nodes' disks are billed all the time.
