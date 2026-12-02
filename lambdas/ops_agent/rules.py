"""
The rules: which actions may be proposed now, and the proposal when there is no answer from Gemini. No model is involved here.
"""
from dataclasses import dataclass
from datetime import datetime, timedelta
from enum import StrEnum
from typing import Optional

from facts import Facts, Points, WINDOW_MINUTES

MINIMUM_SHARDS = 1
MAXIMUM_SHARDS = 2
SCALE_UP_MS = 60
SCALE_UP_MINUTES = 3
SCALE_DOWN_MS = 30
SCALE_DOWN_MINUTES = 15
MINIMUM_REQUESTS = 600
COOLDOWN_MINUTES = 10
UNEVEN_SHARE = 0.6
LATE_MINUTES = 2


class Action(StrEnum):
    SCALE_UP = "scale_up"
    SCALE_DOWN = "scale_down"
    REBALANCE = "rebalance"
    NO_ACTION = "no_action"


@dataclass(frozen=True)
class Rules:
    allowed: tuple[Action, ...]
    """Every action that may not be proposed now, with the limit that stops it."""
    refused: dict[Action, str]
    """What the numbers say for the actions that are allowed."""
    reasons: dict[Action, str]


def apply_rules(facts: Facts) -> Rules:
    p99 = guarded_p99(facts)
    newest = _without_late_minutes(facts, p99)[-SCALE_UP_MINUTES:]
    shares = record_shares(facts)
    blocked = _blocked(facts)
    refused: dict[Action, str] = {}
    reasons: dict[Action, str] = {}
    _decide(Action.SCALE_UP, blocked or _maximum(facts) or _not_high(newest), _high_reason(newest), refused, reasons)
    _decide(Action.SCALE_DOWN, blocked or _node_down(facts) or _minimum(facts) or _not_quiet(p99),
            _quiet_reason(p99), refused, reasons)
    _decide(Action.REBALANCE, blocked or _node_down(facts) or _not_uneven(shares), _uneven_reason(shares), refused,
            reasons)
    reasons[Action.NO_ACTION] = " ".join(f"{action}: {reason}" for action, reason in refused.items())
    return Rules(tuple(reasons), refused, reasons)


def rules_proposal(rules: Rules) -> Action:
    for action in (Action.SCALE_UP, Action.REBALANCE, Action.SCALE_DOWN):
        if action in rules.allowed:
            return action
    return Action.NO_ACTION


def _decide(action: Action, limit: Optional[str], reason: str, refused: dict, reasons: dict) -> None:
    if limit:
        refused[action] = limit
    else:
        reasons[action] = reason


def _blocked(facts: Facts) -> Optional[str]:
    if facts.alarm_states.get("coordinator-down") == "ALARM":
        return "The coordinator is down. It must be brought back first."
    if active_shards(facts) is None:
        return "The coordinator sent no metrics in the last minutes."
    running = facts.metrics["migration_running"].get("value", {})
    if last_value(running, facts.time) == 1:
        return "A migration is running."
    if _changed_lately(facts):
        return f"The last scaling action is less than {COOLDOWN_MINUTES} minutes old (cooldown)."
    return None


def _changed_lately(facts: Facts) -> bool:
    start = facts.time - timedelta(minutes=COOLDOWN_MINUTES + 1)
    running = facts.metrics["migration_running"].get("value", {})
    shards = facts.metrics["active_shards"].get("value", {})
    moved = any(value == 1 for minute, value in running.items() if minute >= start)
    counts = {value for minute, value in shards.items() if minute >= start}
    return moved or len(counts) > 1


def _node_down(facts: Facts) -> Optional[str]:
    down = nodes_down(facts)
    if down:
        return f"{', '.join(down)} is down. The node must be brought back first."
    return None


def _maximum(facts: Facts) -> Optional[str]:
    if active_shards(facts) >= MAXIMUM_SHARDS:
        return f"The store already runs its maximum of {MAXIMUM_SHARDS} shards."
    return None


def _minimum(facts: Facts) -> Optional[str]:
    if active_shards(facts) <= MINIMUM_SHARDS:
        return f"The store already runs its minimum of {MINIMUM_SHARDS} shard."
    return None


def _not_high(newest: list[tuple[datetime, float]]) -> Optional[str]:
    if all(value > SCALE_UP_MS for _, value in newest):
        return None
    return (f"p99 was not above {SCALE_UP_MS} ms in the last {SCALE_UP_MINUTES} minutes in a row "
            f"(a minute with fewer than {MINIMUM_REQUESTS} requests counts as 0): {_text(newest)}.")


def _not_quiet(p99: list[tuple[datetime, float]]) -> Optional[str]:
    if all(value < SCALE_DOWN_MS for _, value in p99):
        return None
    highest = max(p99, key=lambda point: point[1])
    return f"p99 was not below {SCALE_DOWN_MS} ms for {SCALE_DOWN_MINUTES} minutes. Its highest was {_text([highest])}."


def _not_uneven(shares: dict[str, float]) -> Optional[str]:
    if len(shares) < MAXIMUM_SHARDS:
        return "There are not two shards with records to balance."
    if max(shares.values()) > UNEVEN_SHARE:
        return None
    return f"No shard holds more than {UNEVEN_SHARE:.0%} of the records: {_shares_text(shares)}."


def _high_reason(newest: list[tuple[datetime, float]]) -> str:
    return f"p99 was above {SCALE_UP_MS} ms in {SCALE_UP_MINUTES} minutes in a row: {_text(newest)}."


def _quiet_reason(p99: list[tuple[datetime, float]]) -> str:
    highest = max(p99, key=lambda point: point[1])
    return (f"p99 was below {SCALE_DOWN_MS} ms for {SCALE_DOWN_MINUTES} minutes (a minute with fewer than "
            f"{MINIMUM_REQUESTS} requests counts as 0). Its highest was {_text([highest])}.")


def _uneven_reason(shares: dict[str, float]) -> str:
    return f"One shard holds more than {UNEVEN_SHARE:.0%} of the records: {_shares_text(shares)}."


def guarded_p99(facts: Facts) -> list[tuple[datetime, float]]:
    end = facts.time.replace(second=0, microsecond=0)
    minutes = [end - timedelta(minutes=back) for back in range(WINDOW_MINUTES, 0, -1)]
    values = []
    for minute in minutes:
        requests = sum(points.get(minute, 0) for points in facts.metrics["requests_per_minute"].values())
        p99 = max((points.get(minute, 0) for points in facts.metrics["p99_ms"].values()), default=0)
        values.append((minute, p99 if requests >= MINIMUM_REQUESTS else 0))
    return values


def _without_late_minutes(facts: Facts, p99: list[tuple[datetime, float]]) -> list[tuple[datetime, float]]:
    arrived = facts.metrics["active_shards"].get("value", {})
    late = 0
    while late < LATE_MINUTES and p99[-1 - late][0] not in arrived:
        late += 1
    return p99[:len(p99) - late]


def active_shards(facts: Facts) -> Optional[float]:
    return last_value(facts.metrics["active_shards"].get("value", {}), facts.time)


def record_shares(facts: Facts) -> dict[str, float]:
    if active_shards(facts) != MAXIMUM_SHARDS:
        return {}
    counts = {shard: last_value(points, facts.time) for shard, points in facts.metrics["records_per_shard"].items()}
    known = {shard: count for shard, count in counts.items() if count is not None}
    total = sum(known.values())
    if total == 0:
        return {}
    return {shard: count / total for shard, count in known.items()}


def nodes_down(facts: Facts) -> list[str]:
    return sorted(name.removesuffix("-down") for name, state in facts.alarm_states.items()
                  if name.endswith("-down") and state == "ALARM")


def last_value(points: Points, now: datetime) -> Optional[float]:
    recent = [minute for minute in points if minute >= now - timedelta(minutes=5)]
    if not recent:
        return None
    return points[max(recent)]


def _text(points: list[tuple[datetime, float]]) -> str:
    return ", ".join(f"{value:.1f} ms at {minute:%H:%M} UTC" for minute, value in points)


def _shares_text(shares: dict[str, float]) -> str:
    return ", ".join(f"{shard} {share:.0%}" for shard, share in sorted(shares.items()))
