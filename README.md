# Margosha DB

A "light" version of a serverless key-value store like DynamoDB.

- **Decisions:** [adr/](adr/)
- **OpenSpec changes:** M1 [openspec/changes/archive/2026-10-24-setup-m1-infrastructure/](openspec/changes/archive/2026-10-24-setup-m1-infrastructure/), M2 [openspec/changes/archive/2026-10-30-setup-m2-sharding/](openspec/changes/archive/2026-10-30-setup-m2-sharding/), M3 [openspec/changes/archive/2026-11-03-setup-m3-durability/](openspec/changes/archive/2026-11-03-setup-m3-durability/), M4 [openspec/changes/archive/2026-11-22-setup-m4-operations/](openspec/changes/archive/2026-11-22-setup-m4-operations/), M5 [openspec/changes/archive/2026-12-03-setup-m5-production/](openspec/changes/archive/2026-12-03-setup-m5-production/)
- **IaC templates (AWS CloudFormation):** [cfn/](cfn/)
- **Application (Java 21, Maven):** [app/](app/)

---

## Getting started

These commands are the same in every milestone. Each milestone page builds on them.

**What you need:** Java 21, the [AWS CLI](https://aws.amazon.com/cli/), the [GitHub CLI](https://cli.github.com/)
(`gh`), Python 3.12 (for the Lambda tests of M5), and an SSH client. The lab's SSH key `labsuser.pem`
(**AWS Details → Download PEM**) goes into `~/.ssh/`.

### Build and run the tests

From `app/`. This is what the pipeline's `check` job runs. Delete the `data/` folders to start a local store empty.

Windows (PowerShell):
```powershell
.\mvnw.cmd verify
```

macOS / Linux:
```bash
./mvnw verify
```

The Python tests of the two Lambdas, from the repository root:

Windows (PowerShell):
```powershell
python -m unittest discover -s lambdas/scaling -v
python -m unittest discover -s lambdas/ops_agent -v
```

macOS / Linux:
```bash
python3 -m unittest discover -s lambdas/scaling -v
python3 -m unittest discover -s lambdas/ops_agent -v
```

### Every new lab session

1. **Start Lab**, open **AWS Details → AWS CLI: Show**, and paste the three values into `~/.aws/credentials`.
2. Set the region and check that the credentials work (the same on both systems):
   ```bash
   aws configure set region us-east-1
   aws sts get-caller-identity
   ```
3. Copy the credentials to the GitHub secrets, so the pipeline can deploy. The values never show on the screen
   ([details](M2.md#refresh-the-secrets-every-new-lab-session)):
   ```bash
   aws configure get aws_access_key_id     | gh secret set AWS_ACCESS_KEY_ID
   aws configure get aws_secret_access_key | gh secret set AWS_SECRET_ACCESS_KEY
   aws configure get aws_session_token     | gh secret set AWS_SESSION_TOKEN
   ```

Old credentials stop working when a session ends, so repeat this after every **Start Lab**.

### Deploy

Push to `main`, or start the pipeline by hand and follow it (the same on both systems):

```bash
gh workflow run pipeline.yml --ref main
gh run watch
```

### Find the coordinator and open the API to your IP

`Ip` / `node_ip` prints a running node's private IP, or another field, by its name. `$API` is the store's address.

Windows (PowerShell):
```powershell
function Ip($name, $field = 'PrivateIpAddress') {
  aws ec2 describe-instances --filters "Name=tag:Name,Values=margosha-$name" "Name=instance-state-name,Values=running" `
    --query "Reservations[0].Instances[0].$field" --output text
}
$PEM       = "$HOME\.ssh\labsuser.pem"
$COORD_PUB = Ip coordinator PublicIpAddress
$API       = "http://${COORD_PUB}:8080"
$MY_IP     = (Invoke-RestMethod https://checkip.amazonaws.com).Trim()
"API $API, my IP $MY_IP"
```

macOS / Linux:
```bash
node_ip() {
  aws ec2 describe-instances --filters "Name=tag:Name,Values=margosha-$1" "Name=instance-state-name,Values=running" \
    --query "Reservations[0].Instances[0].${2:-PrivateIpAddress}" --output text
}
PEM=~/.ssh/labsuser.pem; chmod 400 "$PEM"
COORD_PUB=$(node_ip coordinator PublicIpAddress)
API="http://$COORD_PUB:8080"
MY_IP=$(curl -s https://checkip.amazonaws.com)
echo "API $API, my IP $MY_IP"
```

A new stack starts with the API closed, and your IP can change between sessions. This opens the API to your IP and
replaces no node (the same on both systems):

```bash
aws cloudformation deploy --stack-name margosha-app --template-file cfn/margosha-app.yaml --s3-bucket "margosha-artifacts-$(aws sts get-caller-identity --query Account --output text)" --s3-prefix templates --parameter-overrides "OperatorCidr=$MY_IP/32" --no-fail-on-empty-changeset
```

Then `curl -s "$API/ring"` answers with the shards in the ring. On Windows, write `curl.exe` instead of `curl`.

### See the instances

The lab allows 9 instances, and stopped ones count too. This lists every instance with its state (the same on both
systems):

```bash
aws ec2 describe-instances --filters "Name=instance-state-name,Values=pending,running,stopping,stopped" --query "Reservations[].Instances[].[Tags[?Key=='Name']|[0].Value,State.Name]" --output table
```

### Before changing a template

A change to the launch template or to a node's subnet replaces the nodes, which goes over the instance limit and
deletes their data. Preview every template change with a change set first
([how](M2.md#before-pushing-a-template-change-will-it-replace-the-nodes)).

### Run it on your machine

One coordinator and one shard of 3 replicas, each in its own terminal, with no AWS
([commands](M3.md#how-to-bring-it-up)).

---

## Milestones

Each milestone has its own page: what it contains, how to bring it up, how to verify it, and what changed since the
milestone before.

- **[Milestone 1: Infrastructure setup](M1.md).** The AWS foundation: what the lab's role may do, a read-only role
  described in IaC, the network stack `margosha-vpc` (a VPC with public and private subnets), service quotas and the
  budget, and a test that the stack can be created again from the template.
- **[Milestone 2: Sharded key-value store](M2.md).** A coordinator and two shards on EC2. The coordinator places each
  record on a shard with a consistent hashing ring, and records are kept in memory. A GitHub Actions pipeline builds,
  tests and deploys every push, and YCSB measured the first benchmark.
- **[Milestone 3: Replicated, durable store](M3.md).** Each shard becomes 3 replicas: a leader and two followers.
  Writes are stored on 2 replicas (W = 2) and reads ask 2 (R = 2). Every replica keeps a log on its disk, so the data
  survives reboots, deploys and the end of a lab session. Deploys are versioned and can be rolled back.
- **[Milestone 4: Operations](M4.md).** Monitoring, tracing, conflict resolution and agent access. Metrics from all 7
  nodes go to a CloudWatch dashboard, and 17 alarms send an email when a node is down, answers are slow or fail, or a follower
  falls behind. Every request carries a trace ID across the nodes, every write gets a version (Last-Write-Wins), and an
  AI agent can use the store through an MCP server with four record operations.
- **[Milestone 5: Production readiness](M5.md).** Autoscaling, rebalancing and an ops agent. The store starts with one
  shard and adds a second one by itself when its p99 stays high, and removes it when the store is quiet. The records
  that change owner move between the shards while the store keeps answering. An ops agent reads the metrics when an
  alert fires and emails a proposal with its reasons, but never acts. Every node answers health and version endpoints.
