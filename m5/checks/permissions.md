# What the M5 options need from the lab roles

Checked on 2026-11-22. The results are for ADR 0023 (how the store scales) and ADR 0026 (what the ops agent is). The
options are in the M5 [design.md](../../openspec/changes/archive/2026-12-03-setup-m5-production/design.md).

Two roles, as in M4 ([m4/checks/permissions.md](../../m4/checks/permissions.md)):
- **`voclabs`**: my lab user. My CLI, the pipeline and CloudFormation use it.
- **`LabRole`**: the role of the nodes, and of a Lambda function if we use one.

M4 already checked CloudWatch, SNS e-mail, SSM parameters and SSM Run Command, so they are not checked again.

**`exit 0`** means the command worked. A refused command shows an `AccessDenied` or "not authorized" error.

No instance is started. The EC2 calls are dry runs, and the Auto Scaling group has 0 instances.

Windows PowerShell 5.1 breaks JSON that has spaces in it. So the JSON goes into a file, and the command reads it with
`file://`.

## 0. Setup

The app stack must be running.

Windows (PowerShell):
```powershell
cd ~\margosha-db                      # wherever the repo is cloned
aws configure set region us-east-1
New-Item -ItemType Directory -Force m5\checks\command_outputs | Out-Null
$ACCOUNT   = aws sts get-caller-identity --query Account --output text
$PRIVATE_A = aws cloudformation describe-stacks --stack-name margosha-vpc --query "Stacks[0].Outputs[?OutputKey=='PrivateSubnetAId'].OutputValue" --output text
$TEMPLATE  = aws cloudformation describe-stack-resource --stack-name margosha-app --logical-resource-id NodeLaunchTemplate --query StackResourceDetail.PhysicalResourceId --output text
$COORD     = aws cloudformation describe-stacks --stack-name margosha-app --query "Stacks[0].Outputs[?OutputKey=='CoordinatorInstanceId'].OutputValue" --output text
$REPLICA   = aws cloudformation describe-stacks --stack-name margosha-app --query "Stacks[0].Outputs[?OutputKey=='ShardB3InstanceId'].OutputValue" --output text
"account $ACCOUNT  subnet $PRIVATE_A  template $TEMPLATE  coordinator $COORD  replica $REPLICA"
```

macOS (Terminal):
```bash
cd ~/margosha-db                      # wherever the repo is cloned
aws configure set region us-east-1
mkdir -p m5/checks/command_outputs
ACCOUNT=$(aws sts get-caller-identity --query Account --output text)
PRIVATE_A=$(aws cloudformation describe-stacks --stack-name margosha-vpc --query "Stacks[0].Outputs[?OutputKey=='PrivateSubnetAId'].OutputValue" --output text)
TEMPLATE=$(aws cloudformation describe-stack-resource --stack-name margosha-app --logical-resource-id NodeLaunchTemplate --query StackResourceDetail.PhysicalResourceId --output text)
COORD=$(aws cloudformation describe-stacks --stack-name margosha-app --query "Stacks[0].Outputs[?OutputKey=='CoordinatorInstanceId'].OutputValue" --output text)
REPLICA=$(aws cloudformation describe-stacks --stack-name margosha-app --query "Stacks[0].Outputs[?OutputKey=='ShardB3InstanceId'].OutputValue" --output text)
echo "account $ACCOUNT  subnet $PRIVATE_A  template $TEMPLATE  coordinator $COORD  replica $REPLICA"
```

All five values must be filled in. `None` means something is missing in the stack. The replica used here is
`margosha-shard-b-3`.

## 1. Instances in the account now

The lab allows 9 instances, stopped ones included. These commands list the instances and show the vCPU quota:

```bash
aws ec2 describe-instances --filters "Name=instance-state-name,Values=pending,running,stopping,stopped" --query "Reservations[].Instances[].[Tags[?Key=='Name']|[0].Value,InstanceType,State.Name]" --output table
aws service-quotas list-service-quotas --service-code ec2 --query "Quotas[?QuotaCode=='L-1216C47A'].[QuotaName,Value]" --output text
```

![The 7 nodes of the stack](images/permissions/instances.png)

![vCPU quota for standard instances](images/permissions/vcpu-quota.png)

7 instances are running: the coordinator and 6 replicas. The YCSB client was off. So 2 more instances fit.

`get-service-quota` is refused, but `list-service-quotas` works, as in M1
([quotas_and_budget.md](../../m1/quotas_and_budget.md)). The quota is 256 vCPUs, and each of our instances takes 2.
So the quota doesn't limit us. The limit of 9 instances is a lab rule, not a quota.

## 2. Policy simulator, both roles

Windows (PowerShell):
```powershell
$ACTIONS = "autoscaling:CreateAutoScalingGroup","autoscaling:UpdateAutoScalingGroup","autoscaling:DeleteAutoScalingGroup",
  "autoscaling:PutScalingPolicy","autoscaling:PutLifecycleHook","autoscaling:CompleteLifecycleAction",
  "autoscaling:SetInstanceProtection","autoscaling:DescribeAutoScalingGroups",
  "ec2:RunInstances","ec2:StartInstances","ec2:StopInstances","ec2:TerminateInstances","ec2:CreateTags","ec2:DescribeInstances",
  "iam:PassRole","iam:CreateServiceLinkedRole",
  "lambda:CreateFunction","lambda:InvokeFunction","lambda:AddPermission","lambda:DeleteFunction",
  "logs:CreateLogGroup","logs:PutLogEvents","logs:FilterLogEvents",
  "events:PutRule","events:PutTargets",
  "ssm:SendCommand","ssm:GetCommandInvocation",
  "cloudwatch:DescribeAlarms","cloudwatch:GetMetricData",
  "bedrock:ListFoundationModels","bedrock:InvokeModel"
foreach ($ROLE in "voclabs","LabRole") {
  aws iam simulate-principal-policy --policy-source-arn "arn:aws:iam::${ACCOUNT}:role/$ROLE" --action-names $ACTIONS --output json | Out-File -Encoding utf8 "m5\checks\command_outputs\$ROLE-policy-simulator.json"
  "== $ROLE"
  aws iam simulate-principal-policy --policy-source-arn "arn:aws:iam::${ACCOUNT}:role/$ROLE" --action-names $ACTIONS --query "EvaluationResults[].[EvalActionName,EvalDecision]" --output text
}
```

macOS (Terminal):
```bash
ACTIONS="autoscaling:CreateAutoScalingGroup autoscaling:UpdateAutoScalingGroup autoscaling:DeleteAutoScalingGroup
  autoscaling:PutScalingPolicy autoscaling:PutLifecycleHook autoscaling:CompleteLifecycleAction
  autoscaling:SetInstanceProtection autoscaling:DescribeAutoScalingGroups
  ec2:RunInstances ec2:StartInstances ec2:StopInstances ec2:TerminateInstances ec2:CreateTags ec2:DescribeInstances
  iam:PassRole iam:CreateServiceLinkedRole
  lambda:CreateFunction lambda:InvokeFunction lambda:AddPermission lambda:DeleteFunction
  logs:CreateLogGroup logs:PutLogEvents logs:FilterLogEvents
  events:PutRule events:PutTargets
  ssm:SendCommand ssm:GetCommandInvocation
  cloudwatch:DescribeAlarms cloudwatch:GetMetricData
  bedrock:ListFoundationModels bedrock:InvokeModel"
for ROLE in voclabs LabRole
do
  aws iam simulate-principal-policy --policy-source-arn "arn:aws:iam::$ACCOUNT:role/$ROLE" --action-names $ACTIONS --output json > "m5/checks/command_outputs/$ROLE-policy-simulator.json"
  echo "== $ROLE"
  aws iam simulate-principal-policy --policy-source-arn "arn:aws:iam::$ACCOUNT:role/$ROLE" --action-names $ACTIONS --query "EvaluationResults[].[EvalActionName,EvalDecision]" --output text
done
```

![Policy simulator for voclabs](images/permissions/policy-simulator-voclabs.png)

![Policy simulator for LabRole](images/permissions/policy-simulator-labrole.png)

Both roles get the same answers. Full answers:
[voclabs-policy-simulator.json](command_outputs/voclabs-policy-simulator.json),
[LabRole-policy-simulator.json](command_outputs/LabRole-policy-simulator.json).

- **Allowed:** Auto Scaling, EC2, Lambda, logs, EventBridge, SSM and CloudWatch.
- **Refused (`implicitDeny`):** `iam:PassRole`, `iam:CreateServiceLinkedRole`, and both Bedrock actions.

The two IAM refusals don't stop us:
- `iam:PassRole`: the simulator asked about any role. The lab lets us pass only `LabRole` (M1), and that is the only
  role we need.
- `iam:CreateServiceLinkedRole`: the role Auto Scaling needs already exists (section 4).

The simulator can be wrong for the lab, so sections 3 to 7 try each action for real.

## 3. EC2: start, stop, launch and terminate (dry runs, as `voclabs`)

A dry run changes nothing. `DryRunOperation` means "it would have worked". `UnauthorizedOperation` means "refused".

Windows (PowerShell):
```powershell
aws ec2 run-instances --launch-template "LaunchTemplateId=$TEMPLATE" --subnet-id $PRIVATE_A --dry-run
aws ec2 stop-instances --instance-ids $REPLICA --dry-run
aws ec2 start-instances --instance-ids $REPLICA --dry-run
aws ec2 terminate-instances --instance-ids $REPLICA --dry-run
aws ec2 create-tags --resources $REPLICA --tags Key=margosha-permcheck,Value=1 --dry-run
```

macOS (Terminal):
```bash
aws ec2 run-instances --launch-template "LaunchTemplateId=$TEMPLATE" --subnet-id "$PRIVATE_A" --dry-run
aws ec2 stop-instances --instance-ids "$REPLICA" --dry-run
aws ec2 start-instances --instance-ids "$REPLICA" --dry-run
aws ec2 terminate-instances --instance-ids "$REPLICA" --dry-run
aws ec2 create-tags --resources "$REPLICA" --tags Key=margosha-permcheck,Value=1 --dry-run
```

![EC2 dry runs](images/permissions/ec2-dry-runs.png)

All five would have worked. We can launch a new node from the stack's launch template, and stop, start, terminate
and tag a replica.

## 4. Auto Scaling group with 0 instances (as `voclabs`)

The group uses the stack's launch template and has 0 instances, so nothing starts. We add a scaling policy and a
lifecycle hook to it, then delete it.

Windows (PowerShell):
```powershell
aws iam get-role --role-name AWSServiceRoleForAutoScaling --query Role.Arn --output text
aws autoscaling create-auto-scaling-group --auto-scaling-group-name margosha-permcheck --launch-template "LaunchTemplateId=$TEMPLATE,Version=`$Latest" --min-size 0 --max-size 1 --desired-capacity 0 --vpc-zone-identifier $PRIVATE_A
"exit $LASTEXITCODE"
aws autoscaling put-scaling-policy --auto-scaling-group-name margosha-permcheck --policy-name margosha-permcheck-up --policy-type SimpleScaling --adjustment-type ChangeInCapacity --scaling-adjustment 1 --query PolicyARN --output text
aws autoscaling put-lifecycle-hook --auto-scaling-group-name margosha-permcheck --lifecycle-hook-name margosha-permcheck-hook --lifecycle-transition autoscaling:EC2_INSTANCE_TERMINATING --heartbeat-timeout 300 --default-result CONTINUE
"exit $LASTEXITCODE"
aws autoscaling describe-auto-scaling-groups --auto-scaling-group-names margosha-permcheck --query "AutoScalingGroups[].[AutoScalingGroupName,MinSize,MaxSize,DesiredCapacity,length(Instances)]" --output text
aws autoscaling delete-auto-scaling-group --auto-scaling-group-name margosha-permcheck --force-delete
"exit $LASTEXITCODE"
```

macOS (Terminal):
```bash
aws iam get-role --role-name AWSServiceRoleForAutoScaling --query Role.Arn --output text
aws autoscaling create-auto-scaling-group --auto-scaling-group-name margosha-permcheck --launch-template "LaunchTemplateId=$TEMPLATE,Version=\$Latest" --min-size 0 --max-size 1 --desired-capacity 0 --vpc-zone-identifier "$PRIVATE_A"
echo "exit $?"
aws autoscaling put-scaling-policy --auto-scaling-group-name margosha-permcheck --policy-name margosha-permcheck-up --policy-type SimpleScaling --adjustment-type ChangeInCapacity --scaling-adjustment 1 --query PolicyARN --output text
aws autoscaling put-lifecycle-hook --auto-scaling-group-name margosha-permcheck --lifecycle-hook-name margosha-permcheck-hook --lifecycle-transition autoscaling:EC2_INSTANCE_TERMINATING --heartbeat-timeout 300 --default-result CONTINUE
echo "exit $?"
aws autoscaling describe-auto-scaling-groups --auto-scaling-group-names margosha-permcheck --query "AutoScalingGroups[].[AutoScalingGroupName,MinSize,MaxSize,DesiredCapacity,length(Instances)]" --output text
aws autoscaling delete-auto-scaling-group --auto-scaling-group-name margosha-permcheck --force-delete
echo "exit $?"
```

![Auto Scaling group, policy and lifecycle hook](images/permissions/auto-scaling-group.png)

All `exit 0`. The role Auto Scaling needs (`AWSServiceRoleForAutoScaling`) already exists. The group, its policy and
its hook were created and then deleted.

## 5. Lambda on an SNS topic, running as `LabRole`

A tiny Python function that only logs what it gets. It runs as `LabRole`, and an SNS topic calls it. Everything is
deleted at the end.

Windows (PowerShell):
```powershell
$DIR = Join-Path $env:TEMP margosha-permcheck
New-Item -ItemType Directory -Force $DIR | Out-Null
Set-Content -Encoding ascii (Join-Path $DIR index.py) "def handler(event, context):`n    print('permcheck', event)`n    return 'ok'"
Compress-Archive -Force (Join-Path $DIR index.py) (Join-Path $DIR fn.zip)
$FN = aws lambda create-function --function-name margosha-permcheck --runtime python3.12 --handler index.handler --role "arn:aws:iam::${ACCOUNT}:role/LabRole" --zip-file "fileb://$DIR\fn.zip" --query FunctionArn --output text
$FN
aws lambda wait function-active-v2 --function-name margosha-permcheck
aws lambda invoke --function-name margosha-permcheck "$DIR\out.txt" --query StatusCode
Get-Content "$DIR\out.txt"
$TOPIC = aws sns create-topic --name margosha-permcheck --query TopicArn --output text
aws lambda add-permission --function-name margosha-permcheck --statement-id sns --action lambda:InvokeFunction --principal sns.amazonaws.com --source-arn $TOPIC --query Statement --output text
aws sns subscribe --topic-arn $TOPIC --protocol lambda --notification-endpoint $FN --query SubscriptionArn --output text
aws sns publish --topic-arn $TOPIC --message "hello from the permission check" --query MessageId --output text
Start-Sleep 20
aws logs filter-log-events --log-group-name /aws/lambda/margosha-permcheck --filter-pattern permcheck --query "events[].message" --output text
```

macOS (Terminal):
```bash
DIR=$(mktemp -d)
printf "def handler(event, context):\n    print('permcheck', event)\n    return 'ok'\n" > "$DIR/index.py"
(cd "$DIR" && zip -q fn.zip index.py)
FN=$(aws lambda create-function --function-name margosha-permcheck --runtime python3.12 --handler index.handler --role "arn:aws:iam::$ACCOUNT:role/LabRole" --zip-file "fileb://$DIR/fn.zip" --query FunctionArn --output text)
echo "$FN"
aws lambda wait function-active-v2 --function-name margosha-permcheck
aws lambda invoke --function-name margosha-permcheck "$DIR/out.txt" --query StatusCode
cat "$DIR/out.txt"
TOPIC=$(aws sns create-topic --name margosha-permcheck --query TopicArn --output text)
aws lambda add-permission --function-name margosha-permcheck --statement-id sns --action lambda:InvokeFunction --principal sns.amazonaws.com --source-arn "$TOPIC" --query Statement --output text
aws sns subscribe --topic-arn "$TOPIC" --protocol lambda --notification-endpoint "$FN" --query SubscriptionArn --output text
aws sns publish --topic-arn "$TOPIC" --message "hello from the permission check" --query MessageId --output text
sleep 20
aws logs filter-log-events --log-group-name /aws/lambda/margosha-permcheck --filter-pattern permcheck --query "events[].message" --output text
```

![Lambda created, called, and subscribed to SNS](images/permissions/lambda-and-sns.png)

![The function's log with the SNS message](images/permissions/lambda-log.png)

It works. The function answered `200` and `"ok"`. Its log has two lines: one from the direct call, and one with the
SNS message "hello from the permission check".

Clean up:
```bash
aws sns delete-topic --topic-arn "$TOPIC"
aws lambda delete-function --function-name margosha-permcheck
aws logs delete-log-group --log-group-name /aws/lambda/margosha-permcheck
```

## 6. Bedrock as `voclabs`

First, list the Claude models:

```bash
aws bedrock list-foundation-models --by-provider anthropic --query "modelSummaries[].[modelId,modelLifecycle.status,join(',',inferenceTypesSupported)]" --output text
aws bedrock list-inference-profiles --query "inferenceProfileSummaries[?contains(inferenceProfileId,'anthropic')].inferenceProfileId" --output text
```

Both are refused. Calling a model is a separate permission, so three models are called directly: two current Claude
models and Amazon's Nova Micro.

Windows (PowerShell):
```powershell
'[{"role":"user","content":[{"text":"Answer with the single word OK."}]}]' | Out-File -Encoding ascii "$env:TEMP\msg.json"
aws bedrock-runtime converse --model-id us.anthropic.claude-haiku-4-5-20251001-v1:0 --messages "file://$env:TEMP\msg.json" --query "output.message.content[0].text" --output text
aws bedrock-runtime converse --model-id us.anthropic.claude-sonnet-4-5-20250929-v1:0 --messages "file://$env:TEMP\msg.json" --query "output.message.content[0].text" --output text
aws bedrock-runtime converse --model-id amazon.nova-micro-v1:0 --messages "file://$env:TEMP\msg.json" --query "output.message.content[0].text" --output text
```

macOS (Terminal):
```bash
echo '[{"role":"user","content":[{"text":"Answer with the single word OK."}]}]' > /tmp/msg.json
aws bedrock-runtime converse --model-id us.anthropic.claude-haiku-4-5-20251001-v1:0 --messages file:///tmp/msg.json --query "output.message.content[0].text" --output text
aws bedrock-runtime converse --model-id us.anthropic.claude-sonnet-4-5-20250929-v1:0 --messages file:///tmp/msg.json --query "output.message.content[0].text" --output text
aws bedrock-runtime converse --model-id amazon.nova-micro-v1:0 --messages file:///tmp/msg.json --query "output.message.content[0].text" --output text
```

![Bedrock calls refused for voclabs](images/permissions/bedrock-voclabs.png)

All three are refused ("not authorized to perform: bedrock:InvokeModel").

An old model, `anthropic.claude-3-haiku-20240307-v1:0`, answered "reached the end of its life". This doesn't mean it
is allowed. AWS checks if a model is retired before it checks the permission.

## 7. Real calls as `LabRole`, from the coordinator

This checks what `LabRole` can do: start and stop nodes, and call Bedrock. The commands run on the coordinator
through SSM, because SSM can't reach the replicas (M4). The EC2 calls are dry runs.

Windows (PowerShell):
```powershell
$COMMANDS = @(
  "aws sts get-caller-identity --query Arn --output text",
  "aws ec2 describe-instances --region us-east-1 --instance-ids $REPLICA --query 'Reservations[0].Instances[0].State.Name' --output text",
  "aws ec2 stop-instances --region us-east-1 --instance-ids $REPLICA --dry-run 2>&1 | tail -n 1",
  "aws ec2 start-instances --region us-east-1 --instance-ids $REPLICA --dry-run 2>&1 | tail -n 1",
  "aws bedrock list-foundation-models --region us-east-1 --by-provider anthropic --query 'length(modelSummaries)' 2>&1 | tail -n 1",
  "aws bedrock-runtime converse --region us-east-1 --model-id us.anthropic.claude-haiku-4-5-20251001-v1:0 --messages '[{`"role`":`"user`",`"content`":[{`"text`":`"Answer with the single word OK.`"}]}]' --query 'output.message.content[0].text' --output text 2>&1 | tail -n 1",
  "aws bedrock-runtime converse --region us-east-1 --model-id amazon.nova-micro-v1:0 --messages '[{`"role`":`"user`",`"content`":[{`"text`":`"Answer with the single word OK.`"}]}]' --query 'output.message.content[0].text' --output text 2>&1 | tail -n 1"
)
@{ commands = $COMMANDS } | ConvertTo-Json | Out-File -Encoding ascii "$env:TEMP\ssm-params.json"
$CMD = aws ssm send-command --instance-ids $COORD --document-name AWS-RunShellScript --parameters "file://$env:TEMP\ssm-params.json" --query Command.CommandId --output text
$CMD
Start-Sleep 10
aws ssm get-command-invocation --command-id $CMD --instance-id $COORD --query "[Status,StandardOutputContent,StandardErrorContent]" --output text
```

macOS (Terminal):
```bash
cat > /tmp/ssm-params.json <<EOF
{"commands": [
  "aws sts get-caller-identity --query Arn --output text",
  "aws ec2 describe-instances --region us-east-1 --instance-ids $REPLICA --query 'Reservations[0].Instances[0].State.Name' --output text",
  "aws ec2 stop-instances --region us-east-1 --instance-ids $REPLICA --dry-run 2>&1 | tail -n 1",
  "aws ec2 start-instances --region us-east-1 --instance-ids $REPLICA --dry-run 2>&1 | tail -n 1",
  "aws bedrock list-foundation-models --region us-east-1 --by-provider anthropic --query 'length(modelSummaries)' 2>&1 | tail -n 1",
  "aws bedrock-runtime converse --region us-east-1 --model-id us.anthropic.claude-haiku-4-5-20251001-v1:0 --messages '[{\"role\":\"user\",\"content\":[{\"text\":\"Answer with the single word OK.\"}]}]' --query 'output.message.content[0].text' --output text 2>&1 | tail -n 1",
  "aws bedrock-runtime converse --region us-east-1 --model-id amazon.nova-micro-v1:0 --messages '[{\"role\":\"user\",\"content\":[{\"text\":\"Answer with the single word OK.\"}]}]' --query 'output.message.content[0].text' --output text 2>&1 | tail -n 1"
]}
EOF
CMD=$(aws ssm send-command --instance-ids "$COORD" --document-name AWS-RunShellScript --parameters file:///tmp/ssm-params.json --query Command.CommandId --output text)
echo "$CMD"
sleep 10
aws ssm get-command-invocation --command-id "$CMD" --instance-id "$COORD" --query "[Status,StandardOutputContent,StandardErrorContent]" --output text
```

![Calls as LabRole from the coordinator](images/permissions/labrole-from-coordinator.png)

The commands ran as `LabRole`. Stopping and starting the replica would have worked. Bedrock is refused for
`LabRole` too.

## 8. Clean up check

Nothing named `margosha-permcheck` must be left (same on Windows and macOS):

```bash
aws autoscaling describe-auto-scaling-groups --query "AutoScalingGroups[?AutoScalingGroupName=='margosha-permcheck'].AutoScalingGroupName" --output text
aws lambda list-functions --query "Functions[?FunctionName=='margosha-permcheck'].FunctionName" --output text
aws sns list-topics --query "Topics[?contains(TopicArn,'margosha-permcheck')].TopicArn" --output text
aws ec2 describe-instances --filters "Name=instance-state-name,Values=pending,running,stopping,stopped" --query "length(Reservations[].Instances[])"
```

The first three printed nothing, and there are still 7 instances.

## 9. Result per option

ADR 0023, how the store scales:
- **Auto Scaling group: allowed**.
- **Stopped nodes started when needed: allowed**.
- **The coordinator starts and stops nodes: allowed**.
- **A Lambda function called by the alarm: allowed**. It can reach the coordinator through SSM.

ADR 0026, what the ops agent is:
- **Rules only: allowed.** It needs nothing new from AWS.
- **Claude through the Anthropic API: allowed in AWS.** The key would be kept in SSM. It also needs an Anthropic
  account and key from outside the lab.
- **Amazon Bedrock: refused** for both roles.