"""
The only AWS calls the ops agent can make.
"""
from typing import Any


class NotAllowedError(Exception):
    """The agent tried a call or a resource that is not in its list."""


class LimitedClient:
    def __init__(self, client: Any, calls: dict[str, dict[str, str]]):
        self._calls = {name: _limited_call(getattr(client, name), name, fixed) for name, fixed in calls.items()}

    def __getattr__(self, name: str) -> Any:
        calls = self.__dict__.get("_calls", {})
        if name not in calls:
            raise NotAllowedError(f"the ops agent may not call {name}")
        return calls[name]


def _limited_call(call: Any, name: str, fixed: dict[str, str]) -> Any:
    def limited(**request: Any) -> Any:
        for argument, value in fixed.items():
            if request.get(argument) != value:
                raise NotAllowedError(f"the ops agent may call {name} only with {argument}={value}")
        return call(**request)

    return limited


def limited_cloudwatch(client: Any) -> LimitedClient:
    return LimitedClient(client, {"get_metric_data": {}, "describe_alarms": {}})


def limited_ssm(client: Any, key_parameter: str) -> LimitedClient:
    return LimitedClient(client, {"get_parameter": {"Name": key_parameter}})


def limited_sns(client: Any, proposals_topic: str) -> LimitedClient:
    return LimitedClient(client, {"publish": {"TopicArn": proposals_topic}})
