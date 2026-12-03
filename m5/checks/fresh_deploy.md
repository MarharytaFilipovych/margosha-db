# Fresh deploy from the pipeline

This check starts from an account where only the network stack `margosha-vpc` exists.
The pipeline alone must create the whole M5 store: the bucket, the 7 nodes, the alarms and the dashboard, and also
the scaling Lambda, the ops agent, their topics and their SSM parameters.
All starting nodes must come up, every running replica must register, and the store must work.

It also checks that the ops agent works after the setup that [../ops_agent.md](../ops_agent.md#setup) describes, with
nothing else done by hand.

Checked on 2026-12-03, version `ed6becc`. All times are UTC.
The screenshots of the AWS console and the inbox show local time (UTC+2).

## How a fresh deploy goes

- **The bucket doesn't exist at first.** So the first pipeline run creates the stack, then uploads the jars.
  The new nodes download the jar on their first boot.
- **The first run creates the stack without the scaling Lambda and the ops agent,** because their code can only be
  uploaded once the bucket exists ([autoscaling.md](../autoscaling.md)). A second pipeline run adds them.
  Until then `shard-b`'s 3 nodes run, but `shard-b` is not in the ring.
- **After the second run, the scaling Lambda stops `shard-b`'s idle nodes** within a few minutes.
- **The pipeline saves both keys in SSM** from the GitHub secrets: the agent key and the Gemini key.
- **AWS sends 2 confirmation emails:** one for the alerts topic and one for the proposals topic.
- **A new stack has the API closed,** so it has to be opened to your IP once.

## 1. Remove everything except `margosha-vpc`

**This deletes the 7 nodes and all their data, the alarms, the dashboard, the Lambdas, and the jars of every earlier
version.** It can't be undone.

The bucket names (they are fixed, with your account ID in them):

Windows (PowerShell):
```powershell
aws configure set region us-east-1
$env:PYTHONUTF8 = '1'; [Console]::OutputEncoding = [Text.Encoding]::UTF8
$ACCOUNT  = aws sts get-caller-identity --query Account --output text
$BUCKET   = "margosha-artifacts-$ACCOUNT"
$TEMPLATES = "margosha-templates-$ACCOUNT"
"$BUCKET $TEMPLATES"
```

macOS / Linux:
```bash
aws configure set region us-east-1
ACCOUNT=$(aws sts get-caller-identity --query Account --output text)
BUCKET="margosha-artifacts-$ACCOUNT"
TEMPLATES="margosha-templates-$ACCOUNT"
echo "$BUCKET $TEMPLATES"
```

**Empty the artifacts bucket, then delete the stack and wait until it is gone.**
CloudFormation can't delete a bucket that still has files in it:

```bash
aws s3 rm "s3://$BUCKET" --recursive
```
```bash
aws cloudformation delete-stack --stack-name margosha-app
```
```bash
aws cloudformation wait stack-delete-complete --stack-name margosha-app
```

**Delete what is not part of the stack.** The pipeline and the scaling Lambda create these, so they would stay.
Deleting them shows that the pipeline creates them again. The keys themselves stay in the GitHub secrets.
- the template bucket, which the pipeline creates on its first deploy
- the agent key and the Gemini key
- the scaling pause flag and the last scaling action

```bash
aws s3 rb "s3://$TEMPLATES" --force
```
```bash
aws ssm delete-parameters --names /margosha/agent-key /margosha/gemini-key /margosha/scaling/paused /margosha/scaling/last-action
```

**Check that only `margosha-vpc` is left.**
There must be no app stack, no node, no alarm, no dashboard, no Lambda, and no `/margosha/` parameter:

```bash
aws cloudformation describe-stacks --query "Stacks[?starts_with(StackName,'margosha')].[StackName,StackStatus]" --output table
```
```bash
aws ec2 describe-instances --filters "Name=tag:Name,Values=margosha-*" "Name=instance-state-name,Values=pending,running,stopping,stopped" --query "Reservations[].Instances[].Tags[?Key=='Name']|[].Value" --output text
```
```bash
aws cloudwatch describe-alarms --alarm-name-prefix margosha-app- --query "length(MetricAlarms)"
```
```bash
aws cloudwatch list-dashboards --dashboard-name-prefix margosha --query "DashboardEntries[].DashboardName" --output text
```
```bash
aws lambda list-functions --query "Functions[?starts_with(FunctionName,'margosha')].FunctionName" --output text
```
```bash
aws ssm describe-parameters --parameter-filters "Key=Name,Option=BeginsWith,Values=/margosha/" --query "Parameters[].Name" --output text
```

Emptying the bucket deleted the jars and Lambda packages of 4 earlier versions (`5ba2784`, `b0228e1`, `1184706` and
`c95691d`) and 2 old templates.
The stack was deleted. The template bucket was emptied and removed.
All 4 parameters were deleted (`InvalidParameters` was empty, so all 4 existed).

After that only `margosha-vpc` was left, with `CREATE_COMPLETE`.
There was no node, `0` alarms, no dashboard, no Lambda, and no `/margosha/` parameter.

![Bucket emptied](images/fresh_deploy/1-bucket-emptied.png)

![Stack deleted, template bucket and parameters removed](images/fresh_deploy/1-stack-deleted-and-leftovers.png)

![Only margosha-vpc is left](images/fresh_deploy/1-only-vpc-left.png)

## 2. First pipeline run

The pipeline was started on `main` with no code change: **Actions → pipeline → Run workflow**, with the version left
empty. Or with the GitHub CLI:

```bash
gh workflow run pipeline.yml --ref main
```
```bash
gh run watch
```

Run [#47](https://github.com/MarharytaFilipovych/margosha-db/actions/runs/47135722970), commit `ed6becc`.
Its first attempt (15:12 to 15:16) stopped at "Use the Learner Lab session credentials", because the `AWS_*` secrets
were still from the last lab session. After they were refreshed
([M2.md](../../M2.md#refresh-the-secrets-every-new-lab-session)), the second attempt passed, ending at 15:28:19.
`check` took 3 min 38 s and `deploy` 10 min 32 s.

What the run did:
- `margosha-vpc` had no changes.
- "The bucket margosha-artifacts-… does not exist yet (new stack): uploading after the stack is created".
- "No scaling Lambda for this deploy" and "No ops agent for this deploy", because the bucket didn't exist yet.
- "Created the bucket margosha-templates-… for the template".
- `margosha-app` (AppVersion `ed6becc`): "Successfully created/updated stack", this time a create.
- The jars were uploaded to the new bucket after the stack was created.
- The agent key and the Gemini key were saved in SSM again.
- All 7 nodes report version `ed6becc`, and all 6 replicas registered. `shard-b`'s nodes were running and
  registered too, because there was no Lambda yet to stop them.

![First run](images/fresh_deploy/2-first-run.png)

![First run's summary](images/fresh_deploy/2-first-run-summary.png)

## 3. Second pipeline run

The pipeline was started once more, the same way. Now the bucket existed, so the run uploaded the scaling Lambda and
the ops agent, and the stack created both.

Run [#48](https://github.com/MarharytaFilipovych/margosha-db/actions/runs/47139322655), from 15:30:15 to 15:41:36.
`check` took 3 min 0 s and `deploy` 8 min 8 s.

What the run did:
- "Uploaded the scaling Lambda to s3://margosha-artifacts-…/releases/ed6becc/scaling.zip".
- "Uploaded the ops agent to s3://margosha-artifacts-…/releases/ed6becc/ops-agent.zip".
- `margosha-app` was updated, and the 2 Lambdas were created at 15:35:43 and 15:35:44.
- The nodes already ran `ed6becc`, so none was rebooted.
- Scaling was paused at the start and turned on again at the end.

![Second run](images/fresh_deploy/3-second-run.png)

![Second run's summary](images/fresh_deploy/3-second-run-summary.png)

## 4. Open the API

All instance IDs and IPs were new. So step 1 of [setup.md](setup.md) was run again, and the helpers and `$API` point
to the new nodes. Then the API was opened to your IP. This changes only `OperatorCidr` and replaces nothing:

```bash
aws cloudformation deploy --stack-name margosha-app --template-file cfn/margosha-app.yaml --s3-bucket "margosha-artifacts-$(aws sts get-caller-identity --query Account --output text)" --s3-prefix templates --parameter-overrides "OperatorCidr=$MY_IP/32" --no-fail-on-empty-changeset
```

After that the coordinator answered from the laptop (steps 5 and 7).

## 5. The nodes and the ring

A few minutes after the second run:

Windows (PowerShell):
```powershell
instances
curl.exe -s "$API/ring"; ""
steps 1h
```

macOS / Linux:
```bash
instances
curl -s "$API/ring"; echo
steps 1h
```

There were 7 instances. The coordinator and `shard-a`'s 3 nodes were running, and `shard-b`'s 3 nodes were stopped.
The ring was `{"shards":["shard-a"],"replicas":{"shard-a":3,"shard-b":0}}`, so only `shard-a` serves the store.

The scaling Lambda did one thing on its own. At 15:41:45, right after the pipeline turned scaling on again at the end
of run #48, it ran `stop-nodes` with the reason "shard-b is not in the ring, so its running nodes are idle".
That's why `shard-b`'s nodes are stopped.

![Nodes, ring and the Lambda's step](images/fresh_deploy/5-nodes-ring-steps.png)

## 6. The scaling resources, alarms and dashboard exist

The alarms:

```bash
aws cloudwatch describe-alarms --alarm-name-prefix margosha-app- --query "MetricAlarms[].[AlarmName,StateValue]" --output table
```

The 2 Lambdas, the scaling schedule, and the dashboard:

```bash
aws lambda list-functions --query "Functions[?starts_with(FunctionName,'margosha')].[FunctionName,Runtime,LastModified]" --output table
```
```bash
aws events list-rules --name-prefix margosha --query "Rules[].[Name,ScheduleExpression,State]" --output table
```
```bash
aws cloudwatch list-dashboards --dashboard-name-prefix margosha --query "DashboardEntries[].DashboardName" --output text
```

The SSM parameters:

```bash
aws ssm describe-parameters --parameter-filters "Key=Name,Option=BeginsWith,Values=/margosha/" --query "Parameters[].[Name,Type]" --output table
```

Everything the stack and the pipeline should create was there:
- **19 alarms,** all with their actions on. The 2 scaling alarms (`scale-up`, `scale-down`) are among them, next
  to the node-down and lag alarms of all 6 replicas.
  All are `OK`, except `scale-down`, which is `ALARM`. That is normal with no load: every quiet minute counts as 0 ms,
  so the alarm asks to remove a shard. The Lambda doesn't, because only 1 shard is left.
- **The 2 Lambdas,** `margosha-app-scaling` and `margosha-app-ops-agent`, on Python 3.12.
  The scaling Lambda is started by its schedule (EventBridge) and by the scaling topic (SNS).
  The ops agent is started by the alerts topic (SNS).
- **The schedule** `margosha-app-scaling-every-minute`, `rate(1 minute)`, enabled.
- **The dashboard** `margosha-app`.
- **4 parameters:** `/margosha/extra-shards` from the stack, and `/margosha/agent-key`, `/margosha/gemini-key` and
  `/margosha/scaling/paused` from the pipeline. `/margosha/scaling/last-action` is not there yet. The Lambda writes
  it only at the first real scale-up or scale-down.

AWS sent the 2 confirmation emails at 15:19, when the first run created the topics: one for `margosha-app-alerts` and
one for `margosha-app-proposals`. **Confirm subscription** was clicked in both.
This is the manual step from [ADR 0013](../../adr/0013-monitoring-stack.md).

![Alarms](images/fresh_deploy/6-alarms.png)

![Alarms in the console, part 1](images/fresh_deploy/6-alarms-console-1.png)

![Alarms in the console, part 2](images/fresh_deploy/6-alarms-console-2.png)

![Lambdas](images/fresh_deploy/6-lambdas.png)

![Scaling Lambda](images/fresh_deploy/6-scaling-lambda-console.png)

![Scaling Lambda's code](images/fresh_deploy/6-scaling-lambda-code.png)

![Ops agent](images/fresh_deploy/6-ops-agent-console.png)

![Ops agent's code](images/fresh_deploy/6-ops-agent-code.png)

![Schedule and dashboard](images/fresh_deploy/6-schedule-and-dashboard.png)

![SSM parameters](images/fresh_deploy/6-ssm-parameters.png)

![Confirmation emails](images/fresh_deploy/6-confirmation-emails.png)

## 7. The store works

A table was created, and 20 records were written and read back:

Windows (PowerShell):
```powershell
try { Invoke-RestMethod -Method Post -Uri "$API/tables" -ContentType 'application/json' -Body '{"name":"checks","partitionKey":"id"}' } catch { $_.ErrorDetails.Message }
$ok = 0
1..20 | ForEach-Object {
  Invoke-RestMethod -Method Post -Uri "$API/tables/checks/records" -ContentType 'application/json' -Body ('{"id":"fresh-' + $_ + '","note":"fresh deploy"}') | Out-Null
  if ((Invoke-RestMethod -Uri "$API/tables/checks/records/fresh-$_").note -eq 'fresh deploy') { $ok++ }
}
"$ok of 20 records written and read back"
```

macOS / Linux:
```bash
curl -s -X POST "$API/tables" -H 'Content-Type: application/json' -d '{"name":"checks","partitionKey":"id"}'; echo
ok=0
for i in $(seq 1 20); do
  curl -s -o /dev/null -X POST "$API/tables/checks/records" -H 'Content-Type: application/json' -d "{\"id\":\"fresh-$i\",\"note\":\"fresh deploy\"}"
  curl -s "$API/tables/checks/records/fresh-$i" | grep -q '"fresh deploy"' && ok=$((ok+1))
done
echo "$ok of 20 records written and read back"
```

The answer was `20 of 20 records written and read back`.

![Store works](images/fresh_deploy/7-store-works.png)

## 8. The ops agent after the documented setup

The only setup the ops agent needs is the GitHub secret `GEMINI_API_KEY` ([ops_agent.md](../ops_agent.md#setup)).
It was already there, and the pipeline saved it in SSM again in step 2. The agent was run by hand:

```bash
aws lambda invoke --function-name margosha-app-ops-agent --cli-read-timeout 130 answer.json
```

Then `answer.json` was shown (`Get-Content answer.json` on Windows, `cat answer.json` on macOS / Linux):

```json
{"action": "no_action", "madeBy": "gemini-3.5-flash-lite"}
```

Gemini made the proposal, so the agent read its key from SSM and reached the model with nothing set up by hand.
`no_action` is right for a store with no load and 1 shard.

The proposal email arrived at 15:47, through the new `margosha-app-proposals` subscription:
- "Proposal: no_action" and "Nothing was changed. A person decides and acts."
- "Alert: none, the agent was run by hand" and "Proposed by: gemini-3.5-flash-lite".
- 3 reasons: p99 was 0.0 ms at 15:43, 15:44 and 15:45, the store already runs its minimum of 1 shard, and there are
  not two shards with records to balance.
- "Not possible now", with the rules' reason for `scale_up`, `scale_down` and `rebalance`.
- The latest values from the new nodes: lag 0 on both followers, the 3 `shard-a` replicas up, 1 active shard and
  4 active nodes, and no migration.

![answer.json](images/fresh_deploy/8-answer-json.png)

![Proposal email](images/fresh_deploy/8-proposal-email.png)

## Summary

- **Only `margosha-vpc` existed before the deploy.**
  There was no app stack, no node, no alarm, no dashboard, no Lambda and no `/margosha/` parameter.
- **The pipeline alone created the store in 2 runs.** Run #47 created the stack, the bucket and the 7 nodes, and
  uploaded the jars after the stack existed. Run #48 added the scaling Lambda and the ops agent, which need the bucket.
- **Every running replica registered by itself,** and all 7 nodes ran `ed6becc`. The scaling Lambda then stopped
  `shard-b`'s idle nodes on its own, so 4 nodes run and 3 wait stopped.
- **All the scaling resources exist:** 19 alarms, the 2 Lambdas with their triggers, the one-minute schedule, the
  dashboard, and the SSM parameters.
- **The store works:** 20 of 20 records written and read back.
- **The ops agent works after the documented setup,** with a proposal made by Gemini.
- **The manual steps:** refreshing the `AWS_*` GitHub secrets for the new lab session, starting the pipeline a second
  time, confirming the 2 emails, and opening the API to your IP. None of them is done in the AWS console.
