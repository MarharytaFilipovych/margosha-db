"""
The scaling Lambda that starts and stops the extra shard's stopped nodes, and adds or removes that shard
through the coordinator. The rule itself is in two CloudWatch alarms: the Lambda only reads their state.

Each run reads the current state, decides one step and does it. The Lambda keeps nothing in memory between runs.
What it needs to remember is in two SSM parameters:
- the last action (scale-up or scale-down), when it happened, and whether it is finished, for the cooldown and to
  go on with an action that takes more than one run.
- the pause flag, set by the pipeline while it deploys.

The coordinator is in a private subnet, so the Lambda reaches it through SSM Run Command and curl on the coordinator.
"""
import json
import os
import time
import uuid
from dataclasses import dataclass, replace
from datetime import datetime, timedelta, timezone
from enum import StrEnum
from typing import Any, Callable, Optional

RUNNING = "running"
PENDING = "pending"
STOPPED = "stopped"

COMMAND_WAIT_SECONDS = 30


class Action(StrEnum):
    SCALE_UP = "scale-up"
    SCALE_DOWN = "scale-down"


class Step(StrEnum):
    WAIT = "wait"
    START_NODES = "start-nodes"
    ADD_SHARD = "add-shard"
    REMOVE_SHARD = "remove-shard"
    STOP_NODES = "stop-nodes"
    FINISH = "finish"


class CoordinatorError(Exception):
    """The coordinator did not answer through SSM, or refused a change."""


@dataclass(frozen=True)
class Settings:
    shard_id: str
    node_ids: tuple[str, ...]
    coordinator_id: str
    coordinator_url: str
    scale_up_alarm: str
    scale_down_alarm: str
    alarm_prefix: str
    last_action_parameter: str
    paused_parameter: str
    cooldown: timedelta
    replicas: int

    @staticmethod
    def from_environment(env: dict[str, str]) -> "Settings":
        return Settings(
            shard_id=env.get("SHARD_ID", "shard-b"),
            node_ids=tuple(env["SHARD_NODE_IDS"].split(",")),
            coordinator_id=env["COORDINATOR_ID"],
            coordinator_url=env.get("COORDINATOR_URL", "http://localhost:8080"),
            scale_up_alarm=env["SCALE_UP_ALARM"],
            scale_down_alarm=env["SCALE_DOWN_ALARM"],
            alarm_prefix=env["ALARM_PREFIX"],
            last_action_parameter=env.get("LAST_ACTION_PARAMETER", "/margosha/scaling/last-action"),
            paused_parameter=env.get("PAUSED_PARAMETER", "/margosha/scaling/paused"),
            cooldown=timedelta(minutes=int(env.get("COOLDOWN_MINUTES", "10"))),
            replicas=int(env.get("REPLICAS", "3")),
        )


@dataclass(frozen=True)
class LastAction:
    action: Action
    at: datetime
    done: bool
    trace_id: str = ""

    def to_json(self) -> str:
        return json.dumps({"action": self.action, "at": self.at.isoformat(), "done": self.done,
                           "traceId": self.trace_id})

    @staticmethod
    def from_json(text: str) -> "LastAction":
        value = json.loads(text)
        return LastAction(Action(value["action"]), datetime.fromisoformat(value["at"]), value["done"],
                          value.get("traceId", ""))


@dataclass(frozen=True)
class State:
    paused: bool
    last_action: Optional[LastAction]
    node_states: tuple[str, ...]
    in_ring: bool
    registered_replicas: int
    migration_running: bool
    scale_up_alarm: bool
    scale_down_alarm: bool
    nodes_down: tuple[str, ...]
    alarm_reason: str = ""


@dataclass(frozen=True)
class Decision:
    step: Step
    reason: str
    save: Optional[LastAction] = None


@dataclass(frozen=True)
class Aws:
    ec2: Any
    ssm: Any
    cloudwatch: Any
    sleep: Callable[[float], None] = time.sleep


def decide(state: State, settings: Settings, now: datetime) -> Decision:
    match state:
        case State(paused=True):
            return Decision(Step.WAIT, "scaling is paused while the pipeline deploys")
        case State(migration_running=True):
            return Decision(Step.WAIT, "a migration is running")
        case State(last_action=LastAction(action=Action.SCALE_UP, done=False)):
            return _go_on_scaling_up(state, settings, now)
        case State(last_action=LastAction(action=Action.SCALE_DOWN, done=False)):
            return _go_on_scaling_down(state, settings, now)
        case State(in_ring=False) if _any_running(state.node_states):
            return Decision(Step.STOP_NODES, f"{settings.shard_id} is not in the ring, so its running nodes are idle")
        case _ if _in_cooldown(state.last_action, settings, now):
            return Decision(Step.WAIT, f"cooldown until {(state.last_action.at + settings.cooldown).isoformat()}")
        case State(in_ring=True):
            return _maybe_scale_down(state, settings, now)
        case _:
            return _maybe_scale_up(state, settings, now)


def _maybe_scale_up(state: State, settings: Settings, now: datetime) -> Decision:
    match state:
        case State(scale_down_alarm=True):
            return Decision(Step.WAIT, "p99 is low, but the store already runs its minimum of 1 shard")
        case State(scale_up_alarm=False):
            return Decision(Step.WAIT, "the scale-up alarm is not firing")
        case _:
            return Decision(Step.START_NODES, f"the scale-up alarm fires, starting the nodes of {settings.shard_id}",
                            LastAction(Action.SCALE_UP, now, False))


def _maybe_scale_down(state: State, settings: Settings, now: datetime) -> Decision:
    match state:
        case State(scale_up_alarm=True):
            return Decision(Step.WAIT, "p99 is high, but the store already runs its maximum of 2 shards")
        case State(scale_down_alarm=False):
            return Decision(Step.WAIT, "the scale-down alarm is not firing")
        case State(nodes_down=(_, *_)):
            return Decision(Step.WAIT, f"a node-down alarm fires: {', '.join(state.nodes_down)}")
        case _:
            return Decision(Step.REMOVE_SHARD, f"the scale-down alarm fires, removing {settings.shard_id} from the ring",
                            LastAction(Action.SCALE_DOWN, now, False))


def _go_on_scaling_up(state: State, settings: Settings, now: datetime) -> Decision:
    shard = settings.shard_id
    match state:
        case State(in_ring=True):
            return Decision(Step.FINISH, f"{shard} is in the ring and its records are copied",
                            LastAction(Action.SCALE_UP, now, True))
        case _ if STOPPED in state.node_states:
            return Decision(Step.START_NODES, f"some nodes of {shard} are stopped, starting them")
        case _ if not _all_running(state.node_states):
            return Decision(Step.WAIT, f"the nodes of {shard} are starting")
        case _ if state.registered_replicas < settings.replicas:
            return Decision(Step.WAIT, f"{state.registered_replicas} of {settings.replicas} replicas of {shard} registered")
        case _:
            return Decision(Step.ADD_SHARD, f"all {settings.replicas} replicas of {shard} registered, adding it to the ring")


def _go_on_scaling_down(state: State, settings: Settings, now: datetime) -> Decision:
    shard = settings.shard_id
    match state:
        case State(in_ring=True):
            return Decision(Step.REMOVE_SHARD, f"{shard} is still in the ring, removing it again")
        case _ if _any_running(state.node_states):
            return Decision(Step.STOP_NODES, f"the records of {shard} moved to the other shard, stopping its nodes",
                            LastAction(Action.SCALE_DOWN, now, True))
        case _:
            return Decision(Step.FINISH, f"the nodes of {shard} are stopped", LastAction(Action.SCALE_DOWN, now, True))


def _in_cooldown(last: Optional[LastAction], settings: Settings, now: datetime) -> bool:
    return last is not None and now < last.at + settings.cooldown


def _any_running(node_states: tuple[str, ...]) -> bool:
    return any(node_state in (RUNNING, PENDING) for node_state in node_states)


def _all_running(node_states: tuple[str, ...]) -> bool:
    return all(node_state == RUNNING for node_state in node_states)


def read_state(aws: Aws, settings: Settings) -> State:
    paused = _parameter(aws.ssm, settings.paused_parameter) == "true"
    saved = _parameter(aws.ssm, settings.last_action_parameter)
    ring, migration = _coordinator_status(aws, settings)
    alarms = _alarms(aws.cloudwatch, [settings.scale_up_alarm, settings.scale_down_alarm])
    scale_up = alarms.get(settings.scale_up_alarm, {})
    scale_down = alarms.get(settings.scale_down_alarm, {})
    return State(
        paused=paused,
        last_action=LastAction.from_json(saved) if saved is not None else None,
        node_states=_node_states(aws.ec2, settings.node_ids),
        in_ring=settings.shard_id in ring["shards"],
        registered_replicas=ring["replicas"].get(settings.shard_id, 0),
        migration_running=migration["running"],
        scale_up_alarm=scale_up.get("StateValue") == "ALARM",
        scale_down_alarm=scale_down.get("StateValue") == "ALARM",
        nodes_down=_nodes_down(aws.cloudwatch, settings),
        alarm_reason=_firing_reason(scale_up, scale_down),
    )


def execute(aws: Aws, settings: Settings, decision: Decision, trace_id: str) -> None:
    match decision.step:
        case Step.START_NODES:
            aws.ec2.start_instances(InstanceIds=list(settings.node_ids))
        case Step.STOP_NODES:
            aws.ec2.stop_instances(InstanceIds=list(settings.node_ids))
        case Step.ADD_SHARD:
            _change_ring(aws, settings, "PUT", trace_id)
        case Step.REMOVE_SHARD:
            _change_ring(aws, settings, "DELETE", trace_id)
    if decision.save is not None:
        aws.ssm.put_parameter(Name=settings.last_action_parameter, Value=decision.save.to_json(),
                              Type="String", Overwrite=True)


def run(aws: Aws, settings: Settings, now: datetime) -> Decision:
    state = read_state(aws, settings)
    trace_id = _trace_id(state.last_action)
    decision = decide(state, settings, now)
    if decision.save is not None:
        decision = replace(decision, save=replace(decision.save, trace_id=trace_id))
    execute(aws, settings, decision, trace_id)
    action = decision.save or state.last_action
    print(json.dumps({"time": now.isoformat(), "traceId": trace_id, "step": decision.step,
                      "action": action.action if action is not None else None, "shard": settings.shard_id,
                      "reason": decision.reason, "alarm": state.alarm_reason, "inRing": state.in_ring,
                      "nodes": list(state.node_states), "migrationRunning": state.migration_running}))
    return decision


def _trace_id(last: Optional[LastAction]) -> str:
    if last is not None and not last.done and last.trace_id:
        return last.trace_id
    return uuid.uuid4().hex


def handler(_event: dict, _context: Any) -> dict:
    """The Lambda's entry point. The event (an alarm through SNS, or the minute schedule) is not read: every run
    looks at the current state instead."""
    import boto3
    aws = Aws(boto3.client("ec2"), boto3.client("ssm"), boto3.client("cloudwatch"))
    decision = run(aws, Settings.from_environment(dict(os.environ)), datetime.now(timezone.utc))
    return {"step": decision.step, "reason": decision.reason}


def _parameter(ssm: Any, name: str) -> Optional[str]:
    try:
        return ssm.get_parameter(Name=name)["Parameter"]["Value"]
    except ssm.exceptions.ParameterNotFound:
        return None


def _node_states(ec2: Any, node_ids: tuple[str, ...]) -> tuple[str, ...]:
    answer = ec2.describe_instances(InstanceIds=list(node_ids))
    states = {instance["InstanceId"]: instance["State"]["Name"]
              for reservation in answer["Reservations"] for instance in reservation["Instances"]}
    return tuple(states[node_id] for node_id in node_ids)


def _alarms(cloudwatch: Any, names: list[str]) -> dict[str, dict]:
    answer = cloudwatch.describe_alarms(AlarmNames=names)
    return {alarm["AlarmName"]: alarm for alarm in answer["MetricAlarms"]}


def _firing_reason(*alarms: dict) -> str:
    """Why the scaling alarm that fires is in ALARM. CloudWatch puts the p99 values that crossed the threshold in it."""
    return next((alarm.get("StateReason", "") for alarm in alarms if alarm.get("StateValue") == "ALARM"), "")


def _nodes_down(cloudwatch: Any, settings: Settings) -> tuple[str, ...]:
    answer = cloudwatch.describe_alarms(AlarmNamePrefix=settings.alarm_prefix, StateValue="ALARM")
    scaling_alarms = (settings.scale_up_alarm, settings.scale_down_alarm)
    return tuple(sorted(alarm["AlarmName"] for alarm in answer["MetricAlarms"]
                        if alarm["AlarmName"].endswith("-down") and alarm["AlarmName"] not in scaling_alarms))


def _coordinator_status(aws: Aws, settings: Settings) -> tuple[dict, dict]:
    url = settings.coordinator_url
    output = _run_on_coordinator(aws, settings, [f"curl -sf {url}/ring", "echo", f"curl -sf {url}/migration"])
    lines = output.strip().splitlines()
    if len(lines) != 2:
        raise CoordinatorError(f"the coordinator gave no ring or migration status: {output!r}")
    return json.loads(lines[0]), json.loads(lines[1])


def _change_ring(aws: Aws, settings: Settings, method: str, trace_id: str) -> None:
    url = f"{settings.coordinator_url}/ring/shards/{settings.shard_id}"
    command = f"curl -s -o /dev/null -w '%{{http_code}}' -H 'X-Trace-Id: {trace_id}' -X {method} {url}"
    output = _run_on_coordinator(aws, settings, [command])
    if output.strip() != "204":
        raise CoordinatorError(f"{method} {url} answered {output.strip()}")


def _run_on_coordinator(aws: Aws, settings: Settings, commands: list[str]) -> str:
    answer = aws.ssm.send_command(InstanceIds=[settings.coordinator_id], DocumentName="AWS-RunShellScript",
                                  Parameters={"commands": commands})
    command_id = answer["Command"]["CommandId"]
    for _ in range(COMMAND_WAIT_SECONDS):
        aws.sleep(1)
        try:
            result = aws.ssm.get_command_invocation(CommandId=command_id, InstanceId=settings.coordinator_id)
        except aws.ssm.exceptions.InvocationDoesNotExist:
            continue
        match result["Status"]:
            case "Success":
                return result["StandardOutputContent"]
            case "Failed" | "Cancelled" | "TimedOut":
                raise CoordinatorError(f"the command on the coordinator ended with {result['Status']}")
    raise CoordinatorError(f"the coordinator did not answer within {COMMAND_WAIT_SECONDS} s")
