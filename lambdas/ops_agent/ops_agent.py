"""
The ops agent. An alert wakes it, it reads CloudWatch, and it emails one proposal with reasons.
It never acts: aws_limits.py holds the only AWS calls it can make.
"""
import json
import os
from dataclasses import dataclass
from datetime import datetime, timezone
from typing import Any, Callable, Optional

import facts as data
from aws_limits import limited_cloudwatch, limited_sns, limited_ssm
from gemini import Answer, ModelError, Tools, ask_gemini, new_client
from rules import Action, Rules, apply_rules, rules_proposal


@dataclass(frozen=True)
class Settings:
    prefix: str
    proposals_topic: str
    key_parameter: str
    model: str

    @staticmethod
    def from_environment(env: dict[str, str]) -> "Settings":
        return Settings(env["ALARM_PREFIX"], env["PROPOSALS_TOPIC"], env["KEY_PARAMETER"], env["MODEL"])


@dataclass(frozen=True)
class Proposal:
    answer: Answer
    made_by: str
    notes: list[str]


def run(event: dict, settings: Settings, cloudwatch: Any, sns: Any, gemini_client: Callable[[], Any],
        now: datetime) -> Optional[Proposal]:
    alarm, notes = data.alarm_of(event, settings.prefix)
    if alarm is not None and alarm.state != "ALARM":
        print(json.dumps({"time": now.isoformat(), "skipped": f"the alarm went to {alarm.state}"}))
        return None
    facts = data.read_facts(cloudwatch, alarm, settings.prefix, now)
    rules = apply_rules(facts)
    tools = Tools(cloudwatch, settings.prefix, now)
    proposal = _propose(facts, rules, tools, settings, gemini_client, notes)
    sns.publish(TopicArn=settings.proposals_topic, Subject=f"[margosha] Proposal: {proposal.answer.action}",
                Message=_email(facts, rules, proposal))
    _log(facts, rules, proposal, tools)
    return proposal


def handler(event: dict, _context: Any) -> dict:
    import boto3
    settings = Settings.from_environment(dict(os.environ))
    cloudwatch = limited_cloudwatch(boto3.client("cloudwatch"))
    ssm = limited_ssm(boto3.client("ssm"), settings.key_parameter)
    sns = limited_sns(boto3.client("sns"), settings.proposals_topic)
    proposal = run(event or {}, settings, cloudwatch, sns, lambda: _gemini_client(ssm, settings),
                   datetime.now(timezone.utc))
    if proposal is None:
        return {"action": None}
    return {"action": proposal.answer.action, "madeBy": proposal.made_by}


def _gemini_client(ssm: Any, settings: Settings) -> Any:
    key = ssm.get_parameter(Name=settings.key_parameter, WithDecryption=True)["Parameter"]["Value"]
    return new_client(key)


def _propose(facts: data.Facts, rules: Rules, tools: Tools, settings: Settings, gemini_client: Callable[[], Any],
             notes: list[str]) -> Proposal:
    try:
        answer = ask_gemini(gemini_client, settings.model, facts, rules, tools)
        return Proposal(answer, settings.model, notes)
    except ModelError as error:
        problem = str(error)
    except Exception as error:
        # A proposal is always sent. Only the error's type is kept, because its text could hold anything.
        problem = f"Gemini could not be asked ({type(error).__name__})"
    action = rules_proposal(rules)
    return Proposal(Answer(action, [rules.reasons[action]]), "the rules, without the model",
                    notes + [f"Made without the model: {problem}."])


def _email(facts: data.Facts, rules: Rules, proposal: Proposal) -> str:
    lines = [f"Proposal: {proposal.answer.action}", "Nothing was changed. A person decides and acts.", ""]
    lines += [f"Alert: {_alarm_text(facts.alarm)}", f"Proposed by: {proposal.made_by}", "", "Reasons:"]
    lines += [f"- {reason}" for reason in proposal.answer.reasons]
    if rules.refused:
        lines += ["", "Not possible now:"]
        lines += [f"- {action}: {limit}" for action, limit in rules.refused.items()]
    if proposal.notes:
        lines += ["", "Notes:"]
        lines += [f"- {note}" for note in proposal.notes]
    lines += ["", f"Latest values (UTC, read at {facts.time:%Y-%m-%d %H:%M}):"]
    lines += _latest_values(facts)
    return "\n".join(lines)


def _alarm_text(alarm: Optional[data.Alarm]) -> str:
    if alarm is None:
        return "none, the agent was run by hand"
    return f"{alarm.name or 'unknown'} ({alarm.state}, {alarm.time or 'time unknown'})"


def _latest_values(facts: data.Facts) -> list[str]:
    lines = []
    for name, series in facts.metrics.items():
        for label, points in series.items():
            if points:
                minute = max(points)
                lines.append(f"- {name} {label}: {points[minute]:.2f} at {minute:%H:%M}")
    return lines


def _log(facts: data.Facts, rules: Rules, proposal: Proposal, tools: Tools) -> None:
    alarm = None
    if facts.alarm is not None:
        alarm = {"name": facts.alarm.name, "state": facts.alarm.state, "time": facts.alarm.time}
    print(json.dumps({
        "time": facts.time.isoformat(), "alarm": alarm, "action": proposal.answer.action,
        "reasons": proposal.answer.reasons, "madeBy": proposal.made_by, "notes": proposal.notes,
        "allowed": list(rules.allowed), "refused": rules.refused, "toolCalls": tools.calls,
        "alarmStates": facts.alarm_states, "metrics": data.as_json(facts.metrics),
    }))
