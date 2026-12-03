"""
What the ops agent knows: the alarm that fired, the alarm states and the metrics, all from CloudWatch.
Only names from the lists below and numbers get through. Free text in an alarm is dropped here.
"""
import json
import re
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
from typing import Any, Optional

NAMESPACE = "MargoshaDB"
WINDOW_MINUTES = 15
LONGEST_WINDOW_MINUTES = 60
OPERATIONS = ("create", "read", "exists", "update", "delete")
REPLICAS = ("shard-a-1", "shard-a-2", "shard-a-3", "shard-b-1", "shard-b-2", "shard-b-3")
STATES = ("OK", "ALARM", "INSUFFICIENT_DATA")

KNOWN_ALARMS = {
    "coordinator-down": "The coordinator sent no metrics for 2 minutes.",
    "shard-a-1-down": "Replica shard-a-1 (leader) did not answer the coordinator for 1 minute.",
    "shard-a-2-down": "Replica shard-a-2 (follower) did not answer the coordinator for 1 minute.",
    "shard-a-3-down": "Replica shard-a-3 (follower) did not answer the coordinator for 1 minute.",
    "shard-b-1-down": "Replica shard-b-1 (leader) did not answer the coordinator for 1 minute.",
    "shard-b-2-down": "Replica shard-b-2 (follower) did not answer the coordinator for 1 minute.",
    "shard-b-3-down": "Replica shard-b-3 (follower) did not answer the coordinator for 1 minute.",
    "read-p99": "The coordinator's p99 for READ stayed above 100 ms for 5 minutes.",
    "exists-p99": "The coordinator's p99 for EXISTS stayed above 100 ms for 5 minutes.",
    "create-p99": "The coordinator's p99 for CREATE stayed above 100 ms for 5 minutes.",
    "update-p99": "The coordinator's p99 for UPDATE stayed above 100 ms for 5 minutes.",
    "delete-p99": "The coordinator's p99 for DELETE stayed above 100 ms for 5 minutes.",
    "availability": "More than 5% of at least 20 client requests in 5 minutes failed with a 5xx.",
    "shard-a-2-lag": "Follower shard-a-2 was more than 10 s behind its leader for 1 minute.",
    "shard-a-3-lag": "Follower shard-a-3 was more than 10 s behind its leader for 1 minute.",
    "shard-b-2-lag": "Follower shard-b-2 was more than 10 s behind its leader for 1 minute.",
    "shard-b-3-lag": "Follower shard-b-3 was more than 10 s behind its leader for 1 minute.",
    "migration-stuck": "A migration has been running for 15 minutes.",
}

TEXT_IGNORED = "The alert's text was not the one from the template, so it was ignored."
NAME_IGNORED = "The alert's name is not one of the store's alarms, so it was ignored."


@dataclass(frozen=True)
class Alarm:
    name: Optional[str]
    state: str
    time: Optional[str]


@dataclass(frozen=True)
class Series:
    label: str
    metric: str
    dimensions: tuple[tuple[str, str], ...]
    statistic: str


def _coordinator(metric: str, statistic: str, label: str = "value") -> Series:
    return Series(label, metric, (("role", "coordinator"),), statistic)


def _role(replica: str) -> str:
    return "leader" if replica.endswith("-1") else "follower"


def _replica_dimensions(replica: str) -> tuple[tuple[str, str], ...]:
    return ("replica", replica), ("role", _role(replica)), ("shard", replica[:-2])


# Every metric Gemini can ask for. Nothing else can be read.
METRICS: dict[str, tuple[Series, ...]] = {
    "p99_ms": tuple(Series(operation, "margosha.requests.percentile.value",
                           (("operation", operation), ("phi", "0.99"), ("role", "coordinator")), "Maximum")
                    for operation in OPERATIONS),
    "requests_per_minute": tuple(Series(operation, "margosha.requests.count",
                                        (("operation", operation), ("role", "coordinator")), "Sum")
                                 for operation in OPERATIONS),
    "failed_requests_per_minute": (_coordinator("margosha.requests.failed.count", "Sum"),),
    "replication_lag_seconds": tuple(
        Series(follower, "margosha.replication.lag.value",
               (("follower", follower), ("replica", follower[:-1] + "1"), ("role", "leader"), ("shard", follower[:-2])),
               "Maximum") for follower in REPLICAS if _role(follower) == "follower"),
    "replica_up": tuple(Series(replica, "margosha.replica.up.value", _replica_dimensions(replica), "Minimum")
                        for replica in REPLICAS),
    "records_per_shard": tuple(Series(leader[:-2], "margosha.replica.records.value", _replica_dimensions(leader),
                                      "Maximum") for leader in REPLICAS if _role(leader) == "leader"),
    "active_shards": (_coordinator("margosha.cluster.shards.value", "Maximum"),),
    "active_nodes": (_coordinator("margosha.cluster.nodes.value", "Maximum"),),
    "migration_running": (_coordinator("margosha.migration.running.value", "Maximum"),),
    "migration_records_left": (_coordinator("margosha.migration.left.value", "Maximum"),),
}

Points = dict[datetime, float]


@dataclass(frozen=True)
class Facts:
    time: datetime
    alarm: Optional[Alarm]
    alarm_states: dict[str, str]
    metrics: dict[str, dict[str, Points]]


def alarm_of(event: dict, prefix: str) -> tuple[Optional[Alarm], list[str]]:
    records = event.get("Records")
    if not records:
        return None, []
    message = _json_object(records[0]["Sns"]["Message"])
    notes = []
    name = str(message.get("AlarmName", "")).removeprefix(prefix)
    if name not in KNOWN_ALARMS:
        notes.append(NAME_IGNORED)
    if message.get("AlarmDescription") != KNOWN_ALARMS.get(name):
        notes.append(TEXT_IGNORED)
    state = message.get("NewStateValue")
    return Alarm(
        name=name if name in KNOWN_ALARMS else None,
        state=state if state in STATES else "INSUFFICIENT_DATA",
        time=_time_or_none(message.get("StateChangeTime")),
    ), notes


def alarm_states(cloudwatch: Any, prefix: str) -> dict[str, str]:
    answer = cloudwatch.describe_alarms(AlarmNames=[prefix + name for name in KNOWN_ALARMS])
    return {alarm["AlarmName"].removeprefix(prefix): alarm["StateValue"] for alarm in answer["MetricAlarms"]
            if alarm["AlarmName"].removeprefix(prefix) in KNOWN_ALARMS and alarm["StateValue"] in STATES}


def read_metrics(cloudwatch: Any, names: list[str], minutes: int, now: datetime) -> dict[str, dict[str, Points]]:
    end = now.replace(second=0, microsecond=0)
    queries = []
    places = {}
    for name in names:
        for series in METRICS[name]:
            query_id = f"q{len(queries)}"
            places[query_id] = (name, series.label)
            queries.append({"Id": query_id, "ReturnData": True, "MetricStat": {
                "Metric": {"Namespace": NAMESPACE, "MetricName": series.metric,
                           "Dimensions": [{"Name": key, "Value": value} for key, value in series.dimensions]},
                "Period": 60, "Stat": series.statistic}})
    answer = cloudwatch.get_metric_data(MetricDataQueries=queries, StartTime=end - timedelta(minutes=minutes),
                                        EndTime=end, ScanBy="TimestampAscending")
    metrics: dict[str, dict[str, Points]] = {name: {} for name in names}
    for result in answer["MetricDataResults"]:
        name, label = places[result["Id"]]
        metrics[name][label] = dict(zip(result["Timestamps"], result["Values"]))
    return metrics


def read_facts(cloudwatch: Any, alarm: Optional[Alarm], prefix: str, now: datetime) -> Facts:
    return Facts(now, alarm, alarm_states(cloudwatch, prefix),
                 read_metrics(cloudwatch, list(METRICS), WINDOW_MINUTES, now))


def rounded(points: Points) -> dict[str, float]:
    return {minute.strftime("%Y-%m-%dT%H:%MZ"): round(value, 2) for minute, value in sorted(points.items())}


def as_json(metrics: dict[str, dict[str, Points]]) -> dict[str, dict[str, dict[str, float]]]:
    return {name: {label: rounded(points) for label, points in series.items() if points}
            for name, series in metrics.items()}


def _json_object(text: str) -> dict:
    try:
        value = json.loads(text)
    except ValueError:
        return {}
    return value if isinstance(value, dict) else {}


def _time_or_none(text: Any) -> Optional[str]:
    if not re.fullmatch(r"[0-9T:.+\-Z]{10,40}", str(text)):
        return None
    try:
        parsed = datetime.fromisoformat(str(text))
    except ValueError:
        return None
    if parsed.tzinfo is None:
        return None
    return parsed.astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
