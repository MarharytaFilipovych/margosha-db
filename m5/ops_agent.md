# The ops agent

When an alert fires, the ops agent reads the store's metrics and emails one proposal with its reasons. It never acts.
The decisions behind it:
- [ADR 0026](../adr/0026-ops-agent-form.md): a Lambda function on the alerts topic, where code decides what is allowed
  and Gemini picks and explains.
- [ADR 0027](../adr/0027-ops-agent-limits.md): what it may read and propose, and why a human decides.

Code: [lambdas/ops_agent](../lambdas/ops_agent). Python 3.12, runs as `LabRole`.

## One run

1. **An alert wakes it.** Only an alarm that went to `ALARM` gives a proposal. One that went back to `OK` is skipped.
2. **The alert's text is dropped** (`facts.py`). Only the alarm's name (if it is one of our alarms), its state and its
   time are kept. If the text is not the one from the template, the email says that it was ignored.
3. **The facts are read** from CloudWatch: the alarm states and the last 15 minutes of the metrics below.
4. **The rules decide what is allowed** (`rules.py`), with the numbers of ADRs 0022 and 0024.
5. **Gemini picks** (`gemini.py`). It gets the alarm, the allowed actions, the refused ones with the reason, and two
   read-only tools. It answers with one action and its reasons.
6. **The answer is checked.** If it is not an allowed action with reasons, the rules' own proposal is sent instead,
   marked as made without the model.
7. **The proposal is emailed and logged** (`ops_agent.py`).

## Inputs

Gemini's tools:
- `get_metric(name, minutes)`: one value per minute, for at most 60 minutes.
- `get_alarm_states()`: the names and states of the store's alarms.

The metrics it can ask for, and no others:

| Name | What it is |
|---|---|
| `p99_ms` | The coordinator's p99, per operation |
| `requests_per_minute` | The coordinator's requests, per operation |
| `failed_requests_per_minute` | Requests answered with a 5xx |
| `replication_lag_seconds` | How far each follower is behind its leader |
| `replica_up` | 1 when a replica answers, 0 when not |
| `records_per_shard` | The records each shard's leader holds and the ring gives to its shard |
| `active_shards`, `active_nodes` | Shards in the ring and nodes serving the store |
| `migration_running`, `migration_records_left` | The migration |

## Output

The email has the proposal, the alert, who proposed it (the model's name or the rules), the reasons, what is not
possible now and why, notes (for example an ignored text), and the latest values with their time.

The action is one of:

| Action | Allowed when |
|---|---|
| `scale_up` | p99 above 60 ms in 3 minutes in a row, and fewer than 2 shards |
| `scale_down` | p99 below 30 ms for 15 minutes, more than 1 shard, and no node down |
| `rebalance` | 2 shards, one holds more than 60% of the records, and no node down |
| `no_action` | Always |

- A minute with fewer than 600 requests counts as 0 ms, as in the scaling alarms.
- During a migration, in the 10 minutes after one, or while the coordinator is down or sends no metrics, only
  `no_action` is allowed.

If several alerts fire together, each gets its own run and its own email.

## Limits

- **AWS calls** (`aws_limits.py`): only CloudWatch `GetMetricData` and `DescribeAlarms`, SSM `GetParameter` for its
  key, and SNS `Publish` to the proposals topic. Any other call raises an error before it reaches AWS.
- **Tool calls:** at most 8 for one alert.
- **Time:** 60 seconds for the whole conversation with Gemini. After that the rules' proposal is sent, even if a call
  is still waiting.
- **Free text** from alarms never reaches Gemini, the email or the log.
- **What Google gets:** only names from our lists, numbers and times. The calls use the Interactions API with
  `store=False`, so the conversation is not kept there for later calls. On the free tier Google may use them to improve
  its products.
- **The free tier's daily limit** is not on Google's page. It is shown in AI Studio, and it can change. Over the limit,
  the rules make the proposal.
- **The key** is never logged. For an API error, only the error's type is kept.

What the agent can't see:
- **Nodes that are starting.** They send no metrics before their shard is in the ring, so it may propose a scale-up
  while the autoscaler has already started the nodes.
- **The autoscaler's own cooldown time**, because ADR 0027 allows no other SSM parameter. It looks for a migration or a
  changed shard count in the last 10 minutes instead.

## Setup

1. Create a free API key at <https://aistudio.google.com/apikey> (a Google account is enough, with no billing).
2. In the GitHub repository, add the secret `GEMINI_API_KEY` (Settings, Secrets and variables, Actions). The
   pipeline saves it as the SSM `SecureString` parameter `/margosha/gemini-key`. It is not in the repository.
3. Set the GitHub variable `MARGOSHA_ALERT_EMAIL`, as for the M4 alerts.
4. Push to `main`. The pipeline runs the tests, uploads `releases/<version>/ops-agent.zip` (our code and Google's
   SDK in the version of `requirements.txt`) and deploys the function.
5. Confirm the new subscription from the email AWS sends for the topic `margosha-app-proposals`.

Without the key, the agent still works, and every proposal is made by the rules.

The model is the template's parameter `OpsAgentModel` (`gemini-3.5-flash-lite`). `gemini-3.8-flash` gives better
reasons, but on the free tier it was too busy to answer in our tests.

## Run it by hand

```bash
aws lambda invoke --region us-east-1 --function-name margosha-app-ops-agent --cli-read-timeout 130 answer.json
```

```bash
aws logs tail /aws/lambda/margosha-app-ops-agent --since 10m --region us-east-1
```

The answer has the action and who made it. The proposal arrives by email.

## Past proposals

The function's log keeps them for 30 days, with the alarm, the reasons, the metrics and Gemini's tool calls:

```bash
aws logs tail /aws/lambda/margosha-app-ops-agent --since 30d --filter-pattern madeBy --region us-east-1
```

## Tests

They need only Python 3.12, with nothing installed and no network. Gemini and AWS are fakes.

Windows PowerShell:
```powershell
python -m unittest discover -s lambdas/ops_agent -v
```

macOS/Linux:
```bash
python3 -m unittest discover -s lambdas/ops_agent -v
```

| What is checked | Tests |
|---|---|
| Each case of the spec: high latency, quiet store, uneven distribution, nothing to do, node down, at the maximum | `ProposalTest` |
| The rules' proposal on an API error, a wrong answer, an answer cut off, no answer in time, a missing key or more than 8 tool calls | `WithoutModelTest` |
| Gemini's tools read only the listed metrics and alarm states | `ToolsTest` |
| An instruction in an alert is dropped, and the list of alarms equals the template | `InjectionTest` |
| The proposal goes only to the proposals topic, and the log keeps its inputs | `DeliveryTest` |
| Only the calls of ADR 0027 work | `LimitsTest` |
