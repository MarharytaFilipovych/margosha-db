# ADR 0027: Limits of the ops agent

## Context

[ADR 0026](0026-ops-agent-form.md) makes the ops agent a Lambda function on the alerts topic, where the rules decide
which actions are allowed and Gemini picks one and explains why. This ADR decides what the agent may read, what it
may propose, and how we make sure it never acts.

The function must run with `LabRole`, the only role the lab lets us pass, and `LabRole` can do almost anything. So
IAM cannot limit the agent here. Only its code can.

Alarm descriptions are free text, and anyone who can edit an alarm can put an instruction there for the model.

## Alternatives considered

- **Read the status through SSM with a fixed command.** It works, but the agent would hold a client that can run
  anything on the coordinator, and only a code review shows that it doesn't. Rejected.
- **Collect all data in code and send Gemini one message.** Simple and cheap, but Gemini can't look at anything the
  code didn't pick, so it is hardly an agent. Rejected.
- **Pass alarm texts to Gemini, marked as data.** Gemini sees more, but we would rely on the model to notice an
  injected instruction. Rejected.

## Decision

**The agent only reads CloudWatch and sends an email. Gemini picks what to read, and the code picks what it may propose.**

- **Reads:** read-only CloudWatch tools, at most 8 calls per alert. A normal run needs 2 to 5, and the limit stops a
  model that never ends, so a proposal still arrives within a minute.
- **Proposes:** only an action the rules allow right now.
- **Free text** in alarms is dropped by the code before it reaches Gemini.
- **Never acts:** its code can call only CloudWatch reads, the key in SSM and the proposal topics.

## Why a human decides

A wrong scale-down stops three nodes and moves half of the records while the store may be busy. During a node failure
it could leave a single copy of some records. The agent sees only metrics. It doesn't know about a planned benchmark,
a deployment, or the lab's instance and budget limits. The model can also be wrong. The autoscaler of
[ADR 0023](0023-autoscaling-mechanism.md) already handles the clear cases with fixed thresholds, so the agent is for
the cases that need judgement, and those are a person's call.

## Consequences

- The agent has no way to change nodes, the ring, records or alarms, even if the model or its input is wrong.
- Injected text in an alarm never reaches the model.
- The coordinator must send the migration state as a metric, which the M5 dashboard needs anyway.
