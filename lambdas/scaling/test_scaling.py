import io
import json
import re
import unittest
from contextlib import redirect_stdout
from dataclasses import replace
from datetime import datetime, timedelta, timezone
from types import SimpleNamespace

import scaling

NOW = datetime(2026, 11, 28, 12, 0, tzinfo=timezone.utc)
NODES = ("i-b1", "i-b2", "i-b3")
SETTINGS = scaling.Settings(
    shard_id="shard-b",
    node_ids=NODES,
    coordinator_id="i-coordinator",
    coordinator_url="http://localhost:8080",
    scale_up_alarm="margosha-app-scale-up",
    scale_down_alarm="margosha-app-scale-down",
    alarm_prefix="margosha-app-",
    last_action_parameter="/margosha/scaling/last-action",
    paused_parameter="/margosha/scaling/paused",
    cooldown=timedelta(minutes=10),
    replicas=3,
)


class ParameterNotFound(Exception):
    pass


class InvocationDoesNotExist(Exception):
    pass


class FakeCoordinator:

    def __init__(self):
        self.shards = ["shard-a"]
        self.replicas = {"shard-a": 3}
        self.migration_running = False
        self.changes = []
        self.trace_ids = []

    def run(self, commands):
        output = ""
        for command in commands:
            output += self._answer(command)
        return output

    def _answer(self, command):
        if command == "echo":
            return "\n"
        if "-X PUT" in command:
            self.changes.append("add")
            self.trace_ids.append(re.search(r"X-Trace-Id: (\w+)'", command).group(1))
            return "204"
        if "-X DELETE" in command:
            self.changes.append("remove")
            self.trace_ids.append(re.search(r"X-Trace-Id: (\w+)'", command).group(1))
            return "204"
        if command.endswith("/ring"):
            return json.dumps({"shards": self.shards, "replicas": self.replicas})
        if command.endswith("/migration"):
            return json.dumps({"running": self.migration_running, "shardId": "shard-b", "copied": 0, "left": 0,
                               "completedAt": None})
        raise AssertionError(f"unexpected command {command}")


class FakeSsm:
    def __init__(self, coordinator):
        self.coordinator = coordinator
        self.parameters = {}
        self.outputs = []
        self.exceptions = SimpleNamespace(ParameterNotFound=ParameterNotFound,
                                          InvocationDoesNotExist=InvocationDoesNotExist)

    def get_parameter(self, **request):
        name = request["Name"]
        if name not in self.parameters:
            raise ParameterNotFound(name)
        return {"Parameter": {"Name": name, "Value": self.parameters[name]}}

    def put_parameter(self, **request):
        self.parameters[request["Name"]] = request["Value"]

    def send_command(self, **request):
        self.outputs.append(self.coordinator.run(request["Parameters"]["commands"]))
        return {"Command": {"CommandId": str(len(self.outputs) - 1)}}

    def get_command_invocation(self, **request):
        return {"Status": "Success", "StandardOutputContent": self.outputs[int(request["CommandId"])]}


class FakeEc2:
    def __init__(self):
        self.states = {node_id: scaling.STOPPED for node_id in NODES}
        self.calls = []

    def describe_instances(self, **request):
        instances = [{"InstanceId": node_id, "State": {"Name": self.states[node_id]}}
                     for node_id in request["InstanceIds"]]
        return {"Reservations": [{"Instances": instances}]}

    def start_instances(self, **request):
        self.calls.append("start")
        for node_id in request["InstanceIds"]:
            self.states[node_id] = scaling.PENDING

    def stop_instances(self, **request):
        self.calls.append("stop")
        for node_id in request["InstanceIds"]:
            self.states[node_id] = "stopping"


class FakeCloudWatch:
    def __init__(self):
        self.states = {SETTINGS.scale_up_alarm: "OK", SETTINGS.scale_down_alarm: "OK"}

    def describe_alarms(self, **request):
        names = request.get("AlarmNames", list(self.states))
        prefix = request.get("AlarmNamePrefix", "")
        state_value = request.get("StateValue")
        alarms = [{"AlarmName": name, "StateValue": state, "StateReason": self._reason(state)}
                  for name, state in self.states.items()
                  if name in names and name.startswith(prefix) and state_value in (None, state)]
        return {"MetricAlarms": alarms, "CompositeAlarms": []}

    @staticmethod
    def _reason(state):
        if state == "ALARM":
            return "Threshold Crossed: 3 datapoints [72.5, 66.1, 61.8] were greater than the threshold (60.0)."
        return "Threshold Crossed: no datapoints were greater than the threshold."


class Store:
    def __init__(self):
        self.coordinator = FakeCoordinator()
        self.ec2 = FakeEc2()
        self.ssm = FakeSsm(self.coordinator)
        self.cloudwatch = FakeCloudWatch()
        self.aws = scaling.Aws(self.ec2, self.ssm, self.cloudwatch, sleep=lambda seconds: None)

    def with_shard_b_in_ring(self):
        self.coordinator.shards = ["shard-a", "shard-b"]
        self.coordinator.replicas["shard-b"] = 3
        self.nodes(scaling.RUNNING)
        return self

    def nodes(self, state):
        for node_id in NODES:
            self.ec2.states[node_id] = state
        return self

    def alarm(self, name, state="ALARM"):
        self.cloudwatch.states[name] = state
        return self

    def last_action(self, action, at, done, trace_id=""):
        last = scaling.LastAction(action, at, done, trace_id)
        self.ssm.parameters[SETTINGS.last_action_parameter] = last.to_json()
        return self

    def paused(self):
        self.ssm.parameters[SETTINGS.paused_parameter] = "true"
        return self

    def saved_action(self):
        """The saved last action without its trace ID, which is new and random for every action."""
        saved = scaling.LastAction.from_json(self.ssm.parameters[SETTINGS.last_action_parameter])
        return replace(saved, trace_id="")

    def saved_trace_id(self):
        return scaling.LastAction.from_json(self.ssm.parameters[SETTINGS.last_action_parameter]).trace_id

    def run(self):
        return scaling.run(self.aws, SETTINGS, NOW)

    def run_and_read_log_line(self):
        output = io.StringIO()
        with redirect_stdout(output):
            scaling.run(self.aws, SETTINGS, NOW)
        return json.loads(output.getvalue())


class ScaleUpTest(unittest.TestCase):

    def test_long_high_p99_starts_shard_b_nodes(self):
        # Arrange
        store = Store().alarm(SETTINGS.scale_up_alarm)

        # Act
        decision = store.run()

        # Assert
        self.assertEqual(scaling.Step.START_NODES, decision.step)
        self.assertEqual(["start"], store.ec2.calls)
        self.assertEqual(scaling.LastAction(scaling.Action.SCALE_UP, NOW, False), store.saved_action())

    def test_short_spike_does_not_scale_up(self):
        # Arrange
        store = Store().alarm(SETTINGS.scale_up_alarm, "OK")

        # Act
        decision = store.run()

        # Assert
        self.assertEqual(scaling.Step.WAIT, decision.step)
        self.assertEqual([], store.ec2.calls)
        self.assertNotIn(SETTINGS.last_action_parameter, store.ssm.parameters)

    def test_no_scale_up_at_maximum(self):
        # Arrange
        store = Store().with_shard_b_in_ring().alarm(SETTINGS.scale_up_alarm)

        # Act
        decision = store.run()

        # Assert
        self.assertEqual(scaling.Step.WAIT, decision.step)
        self.assertIn("maximum", decision.reason)
        self.assertEqual([], store.ec2.calls)
        self.assertEqual([], store.coordinator.changes)

    def test_no_scale_up_during_migration(self):
        # Arrange
        store = Store().alarm(SETTINGS.scale_up_alarm)
        store.coordinator.migration_running = True

        # Act
        decision = store.run()

        # Assert
        self.assertEqual(scaling.Step.WAIT, decision.step)
        self.assertIn("migration", decision.reason)
        self.assertEqual([], store.ec2.calls)

    def test_no_scale_up_during_cooldown(self):
        # Arrange
        store = Store().alarm(SETTINGS.scale_up_alarm).last_action(scaling.Action.SCALE_DOWN, NOW - timedelta(minutes=9),
                                                                   True)

        # Act
        decision = store.run()

        # Assert
        self.assertEqual(scaling.Step.WAIT, decision.step)
        self.assertIn("cooldown", decision.reason)
        self.assertEqual([], store.ec2.calls)

    def test_scale_up_once_cooldown_has_passed(self):
        # Arrange
        store = Store().alarm(SETTINGS.scale_up_alarm).last_action(scaling.Action.SCALE_DOWN, NOW - timedelta(minutes=10),
                                                                   True)

        # Act
        decision = store.run()

        # Assert
        self.assertEqual(scaling.Step.START_NODES, decision.step)
        self.assertEqual(["start"], store.ec2.calls)

    def test_no_scale_up_during_deploy(self):
        # Arrange
        store = Store().alarm(SETTINGS.scale_up_alarm).paused()

        # Act
        decision = store.run()

        # Assert
        self.assertEqual(scaling.Step.WAIT, decision.step)
        self.assertIn("paused", decision.reason)
        self.assertEqual([], store.ec2.calls)

    def test_shard_b_is_not_added_before_all_its_replicas_registered(self):
        # Arrange
        store = Store().nodes(scaling.RUNNING).last_action(scaling.Action.SCALE_UP, NOW - timedelta(minutes=2), False)
        store.coordinator.replicas["shard-b"] = 2

        # Act
        decision = store.run()

        # Assert
        self.assertEqual(scaling.Step.WAIT, decision.step)
        self.assertIn("2 of 3", decision.reason)
        self.assertEqual([], store.coordinator.changes)

    def test_shard_b_is_added_once_all_its_replicas_registered(self):
        # Arrange
        store = Store().nodes(scaling.RUNNING).last_action(scaling.Action.SCALE_UP, NOW - timedelta(minutes=2), False)
        store.coordinator.replicas["shard-b"] = 3

        # Act
        decision = store.run()

        # Assert
        self.assertEqual(scaling.Step.ADD_SHARD, decision.step)
        self.assertEqual(["add"], store.coordinator.changes)

    def test_scale_up_finishes_when_records_are_copied(self):
        # Arrange
        store = Store().with_shard_b_in_ring().last_action(scaling.Action.SCALE_UP, NOW - timedelta(minutes=5), False)

        # Act
        decision = store.run()

        # Assert
        self.assertEqual(scaling.Step.FINISH, decision.step)
        self.assertEqual(scaling.LastAction(scaling.Action.SCALE_UP, NOW, True), store.saved_action())


class ScaleDownTest(unittest.TestCase):

    def test_fifteen_quiet_minutes_remove_shard_b(self):
        # Arrange
        store = Store().with_shard_b_in_ring().alarm(SETTINGS.scale_down_alarm)

        # Act
        decision = store.run()

        # Assert
        self.assertEqual(scaling.Step.REMOVE_SHARD, decision.step)
        self.assertEqual(["remove"], store.coordinator.changes)
        self.assertEqual([], store.ec2.calls)
        self.assertEqual(scaling.LastAction(scaling.Action.SCALE_DOWN, NOW, False), store.saved_action())

    def test_no_scale_down_at_minimum(self):
        # Arrange
        store = Store().alarm(SETTINGS.scale_down_alarm)

        # Act
        decision = store.run()

        # Assert
        self.assertEqual(scaling.Step.WAIT, decision.step)
        self.assertIn("minimum", decision.reason)
        self.assertEqual([], store.coordinator.changes)

    def test_no_scale_down_while_node_down_alarm_fires(self):
        # Arrange
        store = Store().with_shard_b_in_ring().alarm(SETTINGS.scale_down_alarm).alarm("margosha-app-shard-a-2-down")

        # Act
        decision = store.run()

        # Assert
        self.assertEqual(scaling.Step.WAIT, decision.step)
        self.assertIn("margosha-app-shard-a-2-down", decision.reason)
        self.assertEqual([], store.coordinator.changes)

    def test_nodes_are_not_stopped_while_records_move(self):
        # Arrange
        store = Store().nodes(scaling.RUNNING).last_action(scaling.Action.SCALE_DOWN, NOW - timedelta(minutes=1), False)
        store.coordinator.migration_running = True

        # Act
        decision = store.run()

        # Assert
        self.assertEqual(scaling.Step.WAIT, decision.step)
        self.assertEqual([], store.ec2.calls)

    def test_nodes_stop_once_records_moved(self):
        # Arrange
        store = Store().nodes(scaling.RUNNING).last_action(scaling.Action.SCALE_DOWN, NOW - timedelta(minutes=3), False)

        # Act
        decision = store.run()

        # Assert
        self.assertEqual(scaling.Step.STOP_NODES, decision.step)
        self.assertEqual(["stop"], store.ec2.calls)
        self.assertEqual(scaling.LastAction(scaling.Action.SCALE_DOWN, NOW, True), store.saved_action())


class IdleNodesTest(unittest.TestCase):

    def test_running_nodes_of_shard_outside_ring_are_stopped(self):
        # Arrange
        store = Store().nodes(scaling.RUNNING)

        # Act
        decision = store.run()

        # Assert
        self.assertEqual(scaling.Step.STOP_NODES, decision.step)
        self.assertEqual(["stop"], store.ec2.calls)
        self.assertNotIn(SETTINGS.last_action_parameter, store.ssm.parameters)


class LogLineTest(unittest.TestCase):

    def test_action_writes_log_line_with_trace_id_and_alarm_values(self):
        # Arrange
        store = Store().alarm(SETTINGS.scale_up_alarm)

        # Act
        line = store.run_and_read_log_line()

        # Assert
        self.assertEqual("start-nodes", line["step"])
        self.assertEqual("scale-up", line["action"])
        self.assertEqual("shard-b", line["shard"])
        self.assertEqual(NOW.isoformat(), line["time"])
        self.assertRegex(line["traceId"], r"^[0-9a-f]{32}$")
        self.assertIn("[72.5, 66.1, 61.8] were greater than the threshold (60.0)", line["alarm"])
        self.assertEqual(line["traceId"], store.saved_trace_id())

    def test_later_step_of_action_keeps_its_trace_id_and_sends_it_to_coordinator(self):
        # Arrange
        trace_id = "3f1c9a2e4b7d4e1a9c3f2a8b6d0e5f71"
        store = Store().nodes(scaling.RUNNING).last_action(scaling.Action.SCALE_UP, NOW - timedelta(minutes=2), False,
                                                           trace_id)
        store.coordinator.replicas["shard-b"] = 3

        # Act
        line = store.run_and_read_log_line()

        # Assert
        self.assertEqual("add-shard", line["step"])
        self.assertEqual(trace_id, line["traceId"])
        self.assertEqual([trace_id], store.coordinator.trace_ids)


if __name__ == "__main__":
    unittest.main()
