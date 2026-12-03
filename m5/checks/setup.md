# Setup for the M5 checks

Every M5 check uses the variables and helpers below. All times in the checks are UTC.

The SSH key is the lab's `labsuser.pem` (**AWS Details → Download PEM**), in `~/.ssh/`.

## 1. Variables and helpers

What they are:
- `Ip` / `node_ip`: a running node's private IP, or another field, by its name.
- `Out` / `out`: a value from the app stack's outputs.
- `Coord` / `coord`: runs a command on the coordinator over SSH.
- `Show-Log` / `show_log`: the lines of a node's log that match, from its serial console.
- `Wait-Log` / `wait_log`: waits until a line appears in an instance's log, for at most the given minutes.
- `Utc` / `utc`: the time now, in UTC.
- `Instances` / `instances`: every instance in the account, stopped ones included, with its state.
- `Records` / `records`: the newest record count of each shard's leader, from CloudWatch.
- `Steps` / `steps`: the scaling Lambda's log lines that did something (no `wait` lines).

Windows (PowerShell):
```powershell
aws configure set region us-east-1
$env:PYTHONUTF8 = '1'
[Console]::OutputEncoding = [Text.Encoding]::UTF8
$PEM = "$HOME\.ssh\labsuser.pem"
$MY_IP = (Invoke-RestMethod https://checkip.amazonaws.com).Trim()
function Utc { (Get-Date).ToUniversalTime().ToString('HH:mm:ss') }
function Ip($name, $field = 'PrivateIpAddress') {
  aws ec2 describe-instances --filters "Name=tag:Name,Values=margosha-$name" "Name=instance-state-name,Values=running" `
    --query "Reservations[0].Instances[0].$field" --output text
}
function Out($key) { aws cloudformation describe-stacks --stack-name margosha-app --query "Stacks[0].Outputs[?OutputKey=='$key'].OutputValue" --output text }
function Coord { ssh -i $PEM -o StrictHostKeyChecking=accept-new "ec2-user@$COORD_PUB" @args }
function Show-Log($id, $pattern) { aws ec2 get-console-output --instance-id $id --latest --output text | Select-String $pattern }
function Wait-Log($id, $pattern, $minutes = 10) {
  $end = (Get-Date).AddMinutes($minutes)
  while ((Get-Date) -lt $end) {
    $hit = Show-Log $id $pattern
    if ($hit) { return $hit }
    Start-Sleep 15
  }
  "not seen within $minutes min: $pattern"
}
function Instances {
  aws ec2 describe-instances --filters "Name=instance-state-name,Values=pending,running,stopping,stopped" `
    --query "Reservations[].Instances[].[Tags[?Key=='Name']|[0].Value,State.Name]" --output table
}
function Records {
  foreach ($shard in 'shard-a', 'shard-b') {
    $count = aws cloudwatch get-metric-statistics --namespace MargoshaDB --metric-name margosha.replica.records.value `
      --dimensions "Name=replica,Value=$shard-1" Name=role,Value=leader "Name=shard,Value=$shard" --statistics Maximum --period 60 `
      --start-time (Get-Date).ToUniversalTime().AddMinutes(-5).ToString("s") --end-time (Get-Date).ToUniversalTime().ToString("s") `
      --query "sort_by(Datapoints,&Timestamp)[-1].Maximum" --output text
    "$(Utc) $shard $count"
  }
}
function Steps($since = '2h') {
  aws logs tail /aws/lambda/margosha-app-scaling --since $since --format short | Select-String '"step": "(start-nodes|add-shard|finish|remove-shard|stop-nodes)"'
}
$COORD     = Out CoordinatorInstanceId
$COORD_PUB = Ip coordinator PublicIpAddress
$API       = "http://${COORD_PUB}:8080"
"coordinator $COORD $COORD_PUB, my IP $MY_IP"
```

macOS / Linux:
```bash
aws configure set region us-east-1
PEM=~/.ssh/labsuser.pem
chmod 400 "$PEM"
MY_IP=$(curl -s https://checkip.amazonaws.com)
utc() { date -u +%H:%M:%S; }
node_ip() {
  aws ec2 describe-instances --filters "Name=tag:Name,Values=margosha-$1" "Name=instance-state-name,Values=running" \
    --query "Reservations[0].Instances[0].${2:-PrivateIpAddress}" --output text
}
out() { aws cloudformation describe-stacks --stack-name margosha-app --query "Stacks[0].Outputs[?OutputKey=='$1'].OutputValue" --output text; }
coord() { ssh -i "$PEM" -o StrictHostKeyChecking=accept-new "ec2-user@$COORD_PUB" "$@"; }
show_log() { aws ec2 get-console-output --instance-id "$1" --latest --output text | grep -E "$2"; }
wait_log() {
  local end=$(( $(date +%s) + ${3:-10} * 60 )) hit
  while [ "$(date +%s)" -lt "$end" ]; do
    hit=$(show_log "$1" "$2")
    if [ -n "$hit" ]; then echo "$hit"; return 0; fi
    sleep 15
  done
  echo "not seen within ${3:-10} min: $2"
}
instances() {
  aws ec2 describe-instances --filters "Name=instance-state-name,Values=pending,running,stopping,stopped" \
    --query "Reservations[].Instances[].[Tags[?Key=='Name']|[0].Value,State.Name]" --output table
}
records() {
  for shard in shard-a shard-b; do
    count=$(aws cloudwatch get-metric-statistics --namespace MargoshaDB --metric-name margosha.replica.records.value \
      --dimensions "Name=replica,Value=$shard-1" Name=role,Value=leader "Name=shard,Value=$shard" --statistics Maximum --period 60 \
      --start-time "$(date -u -d '-5 min' +%Y-%m-%dT%H:%M:%S 2>/dev/null || date -u -v-5M +%Y-%m-%dT%H:%M:%S)" \
      --end-time "$(date -u +%Y-%m-%dT%H:%M:%S)" --query "sort_by(Datapoints,&Timestamp)[-1].Maximum" --output text)
    echo "$(utc) $shard $count"
  done
}
steps() {
  aws logs tail /aws/lambda/margosha-app-scaling --since "${1:-2h}" --format short | grep -E '"step": "(start-nodes|add-shard|finish|remove-shard|stop-nodes)"'
}
COORD=$(out CoordinatorInstanceId)
COORD_PUB=$(node_ip coordinator PublicIpAddress)
API="http://$COORD_PUB:8080"
echo "coordinator $COORD $COORD_PUB, my IP $MY_IP"
```

Every value in the last line must be filled in. None of them may be `None`.

`records` shows `None` for `shard-b` while `shard-b` is out of the ring, because its leader sends no count then.

## 2. Open the API to your IP and turn on the bench client

The checks call the coordinator's API from the laptop, so its port must be open to your IP (`OperatorCidr`).
The scale-up test also needs the YCSB client (`BenchClient`). One stack update does both, and it changes no node.
The template is larger than the 51,200 bytes CloudFormation takes directly, so it goes through the artifacts bucket.

```bash
aws cloudformation deploy --stack-name margosha-app --template-file cfn/margosha-app.yaml --s3-bucket "margosha-artifacts-$(aws sts get-caller-identity --query Account --output text)" --s3-prefix templates --parameter-overrides BenchClient=true "OperatorCidr=$MY_IP/32" --no-fail-on-empty-changeset
```

Then get the bench client's ID and IP, wait until its setup has finished (`BENCH-READY` in its log), and define
`Bench` / `bench`, which runs a command on it.
This is the same as [M3's benchmark procedure, step 2](../../m3/benchmark/procedure.md#2-turn-on-the-bench-client).

The IP comes from EC2, not from the stack output `BenchClientPublicIp`.
The lab stops the instances when a session ends, and a restarted instance gets a new public IP.
The stack output still keeps the old one.

Windows (PowerShell):
```powershell
$BENCH    = Out BenchClientInstanceId
$BENCH_IP = Ip bench PublicIpAddress
Wait-Log $BENCH "BENCH-READY" 15
function Bench { ssh -i $PEM -o StrictHostKeyChecking=accept-new -o ServerAliveInterval=30 "ec2-user@$BENCH_IP" @args }
```

macOS / Linux:
```bash
BENCH=$(out BenchClientInstanceId)
BENCH_IP=$(node_ip bench PublicIpAddress)
wait_log "$BENCH" "BENCH-READY" 15
bench() { ssh -i "$PEM" -o StrictHostKeyChecking=accept-new -o ServerAliveInterval=30 "ec2-user@$BENCH_IP" "$@"; }
```

Check Java and YCSB on it. It must print `openjdk version "21…"` and the YCSB workload files:

```bash
bench "java -version; ls /opt/ycsb/workloads"
```

Switch the bench client to unlimited credit mode, so it runs at full speed from the start (why: M3's step 2):

```bash
aws ec2 modify-instance-credit-specification --instance-credit-specifications "InstanceId=$BENCH,CpuCredits=unlimited"
```

Copy the two scripts to it:

```bash
scp -i "$PEM" m3/benchmark/run-benchmark.sh m5/checks/keys.py "ec2-user@${BENCH_IP}:"
```

A copy from Windows loses the "can be run" mark of the script, so set it again:

```bash
bench "chmod +x run-benchmark.sh"
```

With the bench client, the account has 8 instances: the coordinator, 3 nodes of `shard-a`, 3 stopped nodes of
`shard-b`, and the bench client. The lab allows 9.

## 3. A second window

The read check of [rebalancing.md, step 2](rebalancing.md#2-reads-during-the-migrations) runs while records move, so
it needs its own terminal window.
Open a new window in the repository root and run all of step 1 there again.
Then run only the lines from step 2 that set `BENCH` and `BENCH_IP` and define `Bench` / `bench`.
Don't run the `cloudformation deploy` again.

## 4. Coordinator calls used in the checks

Once `$API` is set, these work on both systems. On Windows, write `curl.exe` instead of `curl`.

- `curl -s "$API/ring"`: the shards in the ring, and how many replicas of each shard registered in the last 30 s.
- `curl -s "$API/migration"`: whether a migration runs, for which shard, the records copied and left, and its end.
