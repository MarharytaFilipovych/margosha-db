# Tasks

## 1. Decisions (before the code that depends on them)

- [x] Write the AWS CLI commands (Windows and macOS) that check what the M5 options need from `LabRole`: EC2 Auto Scaling groups, policies and lifecycle hooks, starting and stopping instances, Lambda with an SNS trigger, SSM Run Command, Bedrock models in `us-east-1`, and the current instance count. The answers go into `m5/checks/permissions.md`. Verify every option in design.md "ADR 0023" and "ADR 0026" is marked allowed or denied
- [x] ADR 0022: capacity within the instance limit in `adr/` (option chosen from design.md "ADR 0022", minimum and maximum shards, N / W / R for every shard, placement of added replicas, instance count in every state with and without YCSB). Verify no state goes above 9 instances
- [x] ADR 0023: autoscaling mechanism in `adr/` (option chosen, how a new node learns its shard ID, role and leader address, where the policy lives in the repository, how scale-down waits for the migration, what stops two actions overlapping, what a deploy does during an action, whether the launch template changes and the migration if so). Verify it uses the results of the permission check and ADR 0022
- [x] ADR 0024: scaling metric and thresholds in `adr/` (which p99, scale-up threshold and duration, scale-down threshold and N minutes, cooldown, each with its reason from the M3 and M4 numbers). Verify every threshold in `specs/autoscaling` has a value in it and none of them uses CPU
- [x] ADR 0025: rebalancing algorithm in `adr/` (who copies, how moving keys are found, writes and reads during the copy, switch-over, old copies, shard removal, restart, pace). Verify it covers every scenario in `specs/shard-rebalancing`, including the update and the delete during the copy
- [x] ADR 0026: form of the ops agent in `adr/` (rules, model or a mix, which model, where it runs, what wakes it up, where its secret lives). Verify it uses the result of the permission check and keeps the secret out of the repository
- [x] ADR 0027: limits of the ops agent's autonomy in `adr/` (actions it may propose, what it reads, why it never executes and how that is enforced without IAM, where proposals go, prompt injection, why a human decides). Verify it answers control question 7 and covers every scenario in `specs/ops-agent`

## 2. Health and build version (no ADR needed)

- [x] Add Actuator `health` and `info` on the API port for both roles, with no details, build version and time from Maven build info, the version set to the commit by the pipeline and `local` otherwise. Verify tests that both endpoints answer, that `info` shows the version, and that no other management endpoint answers
- [x] Report DOWN on a follower that is still catching up. Verify a test where an empty follower answers 503 and then 200 after it caught up
- [x] Document both endpoints in `openapi.yaml`. Verify `OpenApiSpecTest` passes

## 3. Ring changes and shard removal (after ADR 0025)

- [x] Add `removeShard` to `HashRing` and a way to list the ranges that change owner between two rings. Verify ring tests that adding a second shard moves only keys to it (40% to 60%) and removing it moves only its keys back
- [x] Extra shards (ADR 0023): a shard listed in the coordinator's settings registers but joins the ring only through a new "add shard" endpoint, refused when its leader has not registered. Verify `ShardRegistryService` tests for an extra shard registering, being added, and an add without a leader
- [x] Coordinator endpoint to remove a shard, refused for the last shard, with removed shard IDs saved in the data folder so they do not join again. Verify `ShardRegistryService` tests for removal, the last shard, and a removed shard registering again
- [x] Expected replicas (ADR 0019) follow the shards in the ring instead of a fixed list. Verify a test that a removed shard's replicas are no longer reported as down and an added shard's are
- [x] Update `M2.md`'s routing notes where they say ring changes do not move data. Verify no document still states it

## 4. Data migration (after ADR 0025 and group 3)

- [x] Replica endpoints: list the records of given ring ranges (paged, with their version) and store a copied record only if it is newer, through the normal replicated write. Verify shard controller tests for paging, a newer copy stored, an older copy ignored, and the followers receiving it
- [x] Migration job in the background as ADR 0025 decides, in batches with a pause. Verify an in-process test (1 then 2 shards, 10,000 records) that every record reads correctly after the migration and only moved keys were copied
- [x] Routing during a migration as ADR 0025 decides (reads ask the new owner, then the old one if the new owner has no version of the key, and a write to a key not copied yet first copies that key). Verify in-process tests for a read before and after a key is copied, an update and a create of a key not copied yet, an update during the copy, and a delete during the copy (not found afterwards)
- [x] Clear `shard-b`'s data before it is added again, as ADR 0025 decides. Verify a test where `shard-b` is removed, written to by nobody, added again, and holds no record from its last time in the ring
- [x] Switch-over and old copies as ADR 0025 decides. Verify a test that after the switch-over a deleted key does not come back from the old shard
- [x] Migration after a coordinator restart as ADR 0025 decides. Verify a test that restarts the coordinator in the middle and ends with every record readable and none duplicated
- [x] Shard removal through the same job. Verify an in-process test that removing `shard-b` from 2 shards keeps every record readable
- [x] Migration status endpoint and metrics (running, shard, copied, left). Verify a test of the values during and after a migration
- [x] Document the new internal endpoints in `openapi.yaml`. Verify `OpenApiSpecTest` passes
- [x] Write `m5/rebalancing.md`: how a migration runs, with a sequence diagram of reads and writes during the copy, in simple words. Verify its steps match the tests

## 5. Autoscaling (after ADRs 0024, 0022, 0023 and group 4)

- [x] Check that the coordinator sends p99 per operation and a request count for the 600-requests guard of ADR 0024, and add what is missing. Verify a test that both are recorded each minute
- [x] The scaling Lambda from ADR 0023 (starts and stops `shard-b`'s nodes, adds and removes `shard-b` through SSM, one action at a time, the cooldown time and the pause flag in SSM parameters). Verify tests of the decision part with fake EC2, SSM and alarm clients: scale up on a long high p99, not on a short spike, not at the maximum, not during a migration, cooldown or deploy, scale down after 15 quiet minutes, not at the minimum, not while a node-down alarm fires, stop the nodes only after the move is done
- [x] Every action recorded as a log line with a trace ID and as metrics (active shards, active nodes). Verify a test that an action writes the line and changes the metrics
- [x] Scaling resources in `cfn/margosha-app.yaml` (the two scaling alarms with the ADR 0024 values and the request guard by metric math, the scaling Lambda with its SNS topic and one-minute schedule, `shard-b`'s 3 nodes as an extra shard, and `margosha.shard.extra=shard-b` in the coordinator's settings) and in the pipeline. Verify `cfn-lint` passes and a change-set preview shows no `Replacement: True` or `Conditional` for the existing nodes
- [x] Write `m5/autoscaling.md`: the rule, the numbers and their reasons, how nodes join and leave, the instance count in every state. Verify the numbers match ADRs 0024 and 0022

## 6. Monitoring for scaling (after groups 4 and 5)

- [x] Node-down and lag alarms for every replica an added shard can have, quiet while that shard is not in the ring. Verify `cfn-lint` passes and a test that the coordinator sends no `up` value for a shard outside the ring
- [ ] Dashboard panels for active nodes and shards over time, records per shard, and the migration state. Verify they appear from the template with no manual edits

## 7. Pipeline (after groups 2 and 5)

- [ ] Roll out the nodes of an added shard too, wait on the build-version endpoint where it can be reached, and handle a deploy during a scaling action as ADR 0023 decides. Verify on a test deploy that every running node reports the new version

## 8. Ops agent (after ADRs 0027 and 0026)

- [ ] Add the agent in the form ADR 0026 decides, with read-only CloudWatch tools for the model (at most 8 calls per alert) and its secret read from where the ADR says. Verify the pipeline runs its Python tests, including a test that its wrapped clients allow only the calls listed in ADR 0027
- [ ] Send the migration state and active shards from the coordinator as CloudWatch metrics. Verify they appear in CloudWatch during a migration
- [x] Parse the answer into one of scale up, scale down, rebalance or no action, with reasons and inputs, and refuse anything else. Verify tests for each spec scenario with fixed inputs and a fake model: high latency, quiet store, uneven distribution, nothing to do, node down, at the maximum, and the rules' proposal on an API error, an invalid answer or more than 8 tool calls
- [x] Prompt injection: an alert text with an instruction. Verify a test that the text never reaches the model, the proposal follows the metrics, and the output says the alert text was ignored
- [x] Deliver the proposals through their own SNS topic and log them with their inputs and tool calls, as ADR 0026 decides. Verify a test that a proposal is published to the proposals topic and never to the alerts topic
- [ ] Write `m5/ops_agent.md`: inputs, outputs, limits, setup of the secret, and how to run it. Verify the documented setup runs from a clean checkout

## 9. Checks on AWS (after groups 2–8)

- [ ] Deploy through the pipeline. Verify the starting instance count from ADR 0022, every replica registered, health UP and the deployed version on every node, and a replica's health endpoint unreachable from outside the VPC
- [ ] Scale-up test: load the store with YCSB until p99 passes the threshold. Verify a shard is added, its nodes register and take traffic, the migration completes, the instance count stays at or under 9, and write the commands, timings and screenshots into `m5/checks/scale_up.md`
- [ ] Rebalancing before and after: the record count per shard before and after adding a shard and after removing it, from the dashboard. Verify the after split is within the spec's limits, and write it into `m5/checks/rebalancing.md`
- [ ] Reads during a migration: read every loaded key while the migration runs. Verify none is "not found" and add the output to `m5/checks/rebalancing.md`
- [ ] Scale-down test: stop the load and wait N minutes. Verify a shard is removed only after its records moved, every record is still readable, its nodes stop and no node-down alert fires for them. Write it into `m5/checks/scale_down.md`
- [ ] Ops agent on a real alert: trigger the high-latency alert and let the agent run by itself. Verify the proposal e-mail and its reasons arrive, and save them in `m5/checks/ops_agent.md`

## 10. Final benchmark (after group 9)

- [ ] Write `m5/benchmark/procedure.md`: the three phases (gradual, spike, sustained) with target rates and lengths, plus the M2-comparable run. Verify it can be followed from the M2 procedure
- [ ] Run the benchmark with autoscaling on. Verify the raw YCSB output is kept and p99, throughput and active nodes over time are exported from CloudWatch for each phase
- [ ] Write `m5/benchmark/results.md` with the charts over time, the scaling actions on them, and the M2 versus M5 table per operation with the reasons for each difference. Verify it answers control question 8

## 11. End-to-end checks

- [ ] Fresh deploy from the pipeline into an account where only `margosha-vpc` exists. Verify all starting nodes come up, every replica registers, the scaling resources, alarms and dashboard exist, and the store works with no manual console steps beyond those the ADRs document
- [ ] Run `openspec validate setup-m5-production --strict`. Verify it passes

## 12. Deliverables (apply to every milestone)

- [ ] `M5.md` at the repository root and an M5 line in `README.md`: how to bring it up, how to verify it, what changed since M4. Verify the commands run as written in a new lab session
- [ ] Demo: a scale-up with a migration, the dashboard before and after, and an agent proposal
- [ ] Transcript of the AI critique of the architecture in `m5/ai_critique.md`

## Workflow follow-up

- Archive the change after the milestone is reviewed.
- After archiving, fill in the `Purpose` of the new main specs if any is left as TBD, and fix links to `openspec/changes/setup-m5-production/` that point at the old path.
