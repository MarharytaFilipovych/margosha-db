# ADR 0026: Form of the ops agent

## Context

M5 asks for an agent that reads the store's alerts and metrics and proposes an action (rebalance, scale up, scale
down) with its reasons. This ADR decides what it is and where it runs.

The lab refuses Amazon Bedrock for both roles, so a model inside AWS is not possible. Lambda functions, SNS, SSM and
CloudWatch reads are allowed. The scaling Lambda of [ADR 0023](0023-autoscaling-mechanism.md) already acts on the scaling alarms by itself.

Below, "rules" means plain code checks with the thresholds of [ADR 0024](0024-scaling-metric-and-thresholds.md) and
the shard limits of [ADR 0022](0022-capacity-within-instance-limit.md). They tell which actions are allowed now, and
they can fill a text template with the numbers. No model is involved in them.

## Alternatives considered

What it is:
- **Rules only.** A program applies the scaling rules and fills a text template. Predictable and free, but the
  "reasons" are a template, so it is hardly an agent. Rejected.
- **A model only.** The model reads the alarms and metrics through read-only tools and proposes an action. 
  The scaling limits would live only in the prompt, so it could propose something the store refuses. Rejected.
- **Rules and a model.** Code works out the facts and which actions are allowed, and the model picks one of them and explains why.

Which model:
- **Claude through the Anthropic API.** It needs paid API credit. A Claude subscription gives no API key. Rejected.
- **Gemini through the Gemini API.** Google's pricing page lists `gemini-3.8-flash` and `gemini-3.5-flash-lite` as free of charge. On
  2 December 2026 `gemini-3.8-flash` answered every test call with 503 ("high demand"), while `gemini-3.5-flash-lite`
  answered in about 1 s and its tool calls worked. On the free tier
  Google may use what we send to improve its products, and the daily limits can change.

Where it runs:
- **A command on my machine.** Simple, but nothing happens until someone runs it. Rejected.
- **Tools in the M4 MCP server with Claude Code as the agent.** No key in AWS, but it runs only in a chat someone starts, and the limits live in the client. Rejected.
- **A Lambda function on the alerts topic.** Runs by itself when an alert fires, as M5 asks.

## Decision

**A second Lambda function, woken by the M4 alerts topic, where code decides what is allowed and Gemini picks and
explains.**

- **Inputs:** the alarm that fired, and alarm states and metrics from CloudWatch, including the shard and migration
  metrics the coordinator sends. Gemini reads them through read-only tools ([ADR 0027](0027-ops-agent-limits.md)).
- **Gemini** is called through the Gemini API, with the model set in configuration (`gemini-3.5-flash-lite`). Its answer must be one of the
  allowed actions, or the rules' own proposal is sent instead.
- **The API key** is a GitHub secret that the pipeline saves as an SSM parameter.
- **Proposals** are emailed through their own SNS topic and kept in the function's CloudWatch log.

## Consequences

- An alert email is followed by a proposal email within about a minute.
- It needs a Google account and a Gemini API key from outside the lab.
- Google may keep what the agent sends. It sends only names from our lists and numbers ([ADR 0027](0027-ops-agent-limits.md)).
- The proposals go to their own topic, so the agent doesn't wake itself up.
