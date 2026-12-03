"""Exports what CloudWatch saw during one phase of the M5 benchmark, into the phase's folder.

Runs on the laptop, from the repository root, after the phase folder was copied from the bench client:

    python m5/benchmark/export_metrics.py m5/benchmark/raw/<phase folder> --before 5 --after 0

It reads the phase's steps.txt (written by run-phase.sh) for the time window, and writes:
- cloudwatch-metrics.csv: one line a minute with the coordinator's p99 and request count per operation, operations a
  second, server errors, shards, active nodes and the migration state
- scaling-steps.csv: the scaling Lambda's steps in the window (start-nodes, add-shard, finish, remove-shard, stop-nodes)
- steps-summary.csv: YCSB's own numbers for every step (throughput, avg / p95 / p99, failed operations)
- latency.png and throughput.png: CloudWatch charts of the same window, with the scaling steps and the rate changes
  drawn as vertical lines

Only the Python standard library and the AWS CLI are needed. The CLI must have the lab's credentials and the region.
"""
import argparse
import base64
import csv
import json
import shutil
import subprocess
import sys
import tempfile
from datetime import datetime, timedelta, timezone
from pathlib import Path

NAMESPACE = "MargoshaDB"
SCALING_LOG = "/aws/lambda/margosha-app-scaling"
OPERATIONS = ["read", "update", "create"]
ACTION_STEPS = ["start-nodes", "add-shard", "finish", "remove-shard", "stop-nodes"]
TIME_FORMAT = "%Y-%m-%dT%H:%M:%SZ"
SERVER_ERRORS = ("SUM(SEARCH('{MargoshaDB,code,operation,role} MetricName=\"margosha.errors.count\" "
                 "role=\"coordinator\" (code=\"INTERNAL_ERROR\" OR code=\"SHARD_UNAVAILABLE\")', 'Sum', 60))")


def main():
    parser = argparse.ArgumentParser(description="Export one M5 benchmark phase from CloudWatch.")
    parser.add_argument("phase_dir", help="the phase folder copied from the bench client (has steps.txt)")
    parser.add_argument("--before", type=int, default=5, help="minutes to show before the first step")
    parser.add_argument("--after", type=int, default=0, help="minutes to show after the last step")
    args = parser.parse_args()

    phase_dir = Path(args.phase_dir)
    steps = read_steps(phase_dir / "steps.txt")
    start = steps[0]["start"] - timedelta(minutes=args.before)
    end = steps[-1]["end"] + timedelta(minutes=args.after)
    if end > datetime.now(timezone.utc):
        end = datetime.now(timezone.utc)
    print(f"Window {to_text(start)} to {to_text(end)}")

    write_metrics(phase_dir / "cloudwatch-metrics.csv", start, end)
    scaling = read_scaling_steps(start, end)
    write_scaling_steps(phase_dir / "scaling-steps.csv", scaling)
    write_steps_summary(phase_dir / "steps-summary.csv", phase_dir, steps)

    lines = vertical_lines(steps, scaling)
    write_chart(phase_dir / "latency.png", latency_widget(phase_dir.name, start, end, lines))
    write_chart(phase_dir / "throughput.png", throughput_widget(phase_dir.name, start, end, lines))
    print(f"Written into {phase_dir}")


def read_steps(path):
    steps = []
    with open(path, encoding="utf-8") as file:
        for line in file.read().splitlines()[1:]:
            parts = line.split()
            if len(parts) != 5:
                continue
            steps.append({"step": parts[0], "rate": parts[1], "seconds": parts[2],
                          "start": to_time(parts[3]), "end": to_time(parts[4])})
    if not steps:
        sys.exit(f"No steps in {path}")
    return steps


def write_metrics(path, start, end):
    queries = []
    for operation in OPERATIONS:
        queries.append(stat_query(f"p99_{operation}", "margosha.requests.percentile.value",
                                  {"operation": operation, "phi": "0.99", "role": "coordinator"}, "Maximum"))
        queries.append(stat_query(f"requests_{operation}", "margosha.requests.count",
                                  {"operation": operation, "role": "coordinator"}, "Sum"))
    queries.append({"Id": "server_errors", "Expression": SERVER_ERRORS, "ReturnData": True})
    queries.append(stat_query("shards", "margosha.cluster.shards.value", {"role": "coordinator"}, "Maximum"))
    queries.append(stat_query("nodes", "margosha.cluster.nodes.value", {"role": "coordinator"}, "Maximum"))
    queries.append(stat_query("migration_running", "margosha.migration.running.value", {"role": "coordinator"}, "Maximum"))
    queries.append(stat_query("migration_left", "margosha.migration.left.value", {"role": "coordinator"}, "Maximum"))

    answer = aws("cloudwatch", "get-metric-data", "--metric-data-queries", as_file(queries),
                 "--start-time", to_text(start), "--end-time", to_text(end), "--scan-by", "TimestampAscending")
    values = {}
    for result in answer["MetricDataResults"]:
        for timestamp, value in zip(result["Timestamps"], result["Values"]):
            minute = to_text(datetime.fromisoformat(timestamp.replace("Z", "+00:00")))
            values.setdefault(minute, {})[result["Id"]] = value

    columns = ["p99_read", "p99_update", "p99_create", "requests_read", "requests_update", "requests_create",
               "server_errors", "shards", "nodes", "migration_running", "migration_left"]
    with open(path, "w", newline="", encoding="utf-8") as file:
        writer = csv.writer(file)
        writer.writerow(["time_utc", "p99_read_ms", "p99_update_ms", "p99_create_ms", "requests_read",
                         "requests_update", "requests_create", "ops_per_second", "server_errors", "shards",
                         "active_nodes", "migration_running", "migration_left"])
        for minute in sorted(values):
            row = values[minute]
            requests = 0
            for operation in OPERATIONS:
                requests += row.get(f"requests_{operation}", 0)
            cells = [number(row.get(column)) for column in columns]
            writer.writerow([minute] + cells[:6] + [number(requests / 60)] + cells[6:])
    print(f"{len(values)} minutes of metrics")


def stat_query(query_id, metric_name, dimensions, stat):
    return {"Id": query_id, "ReturnData": True, "MetricStat": {
        "Metric": {"Namespace": NAMESPACE, "MetricName": metric_name,
                   "Dimensions": [{"Name": name, "Value": value} for name, value in dimensions.items()]},
        "Period": 60, "Stat": stat}}


def read_scaling_steps(start, end):
    answer = aws("logs", "filter-log-events", "--log-group-name", SCALING_LOG,
                 "--start-time", str(to_millis(start)), "--end-time", str(to_millis(end)),
                 "--filter-pattern", "\"step\"")
    scaling = []
    for event in answer.get("events", []):
        message = event["message"]
        brace = message.find("{")
        if brace < 0:
            continue
        try:
            line = json.loads(message[brace:])
        except json.JSONDecodeError:
            continue
        if line.get("step") not in ACTION_STEPS:
            continue
        scaling.append({"time": line.get("time", ""), "step": line["step"], "action": line.get("action", ""),
                        "traceId": line.get("traceId", ""), "reason": line.get("reason", "")})
    print(f"{len(scaling)} scaling steps")
    return scaling


def write_scaling_steps(path, scaling):
    with open(path, "w", newline="", encoding="utf-8") as file:
        writer = csv.writer(file)
        writer.writerow(["time_utc", "step", "action", "trace_id", "reason"])
        for line in scaling:
            writer.writerow([line["time"], line["step"], line["action"], line["traceId"], line["reason"]])


def write_steps_summary(path, phase_dir, steps):
    with open(path, "w", newline="", encoding="utf-8") as file:
        writer = csv.writer(file)
        writer.writerow(["step", "target_ops_per_second", "start_utc", "end_utc", "throughput_ops_per_second",
                         "read_avg_ms", "read_p95_ms", "read_p99_ms", "update_avg_ms", "update_p95_ms",
                         "update_p99_ms", "failed_operations"])
        for step in steps:
            numbers = read_ycsb(phase_dir / f"step{step['step']}-r{step['rate']}" / "run.txt")
            writer.writerow([step["step"], step["rate"], to_text(step["start"]), to_text(step["end"]),
                             numbers.get("OVERALL Throughput(ops/sec)", ""),
                             millis(numbers.get("READ AverageLatency(us)")),
                             millis(numbers.get("READ 95thPercentileLatency(us)")),
                             millis(numbers.get("READ 99thPercentileLatency(us)")),
                             millis(numbers.get("UPDATE AverageLatency(us)")),
                             millis(numbers.get("UPDATE 95thPercentileLatency(us)")),
                             millis(numbers.get("UPDATE 99thPercentileLatency(us)")),
                             numbers.get("failed", 0)])


def read_ycsb(path):
    numbers = {"failed": 0}
    if not path.exists():
        return numbers
    for line in path.read_text(encoding="utf-8").splitlines():
        parts = [part.strip() for part in line.split(",")]
        if len(parts) != 3 or not parts[0].startswith("["):
            continue
        name = parts[0].strip("[]")
        if name.endswith("-FAILED") and parts[1] == "Operations":
            numbers["failed"] += int(float(parts[2]))
            continue
        numbers[f"{name} {parts[1]}"] = parts[2]
    return numbers


def vertical_lines(steps, scaling):
    lines = []
    for step in steps:
        lines.append({"value": to_text(step["start"]), "label": f"{step['rate']} ops/s", "color": "#7f7f7f"})
    for line in scaling:
        lines.append({"value": line["time"], "label": line["step"], "color": "#d62728"})
    return lines


def latency_widget(title, start, end, lines):
    metrics = []
    for operation in OPERATIONS:
        metrics.append([NAMESPACE, "margosha.requests.percentile.value", "operation", operation, "phi", "0.99",
                        "role", "coordinator", {"stat": "Maximum", "label": f"{operation} p99 (ms)"}])
    metrics.append([NAMESPACE, "margosha.cluster.nodes.value", "role", "coordinator",
                    {"stat": "Maximum", "label": "active nodes", "yAxis": "right"}])
    horizontal = [{"value": 100, "label": "SLO 100 ms"},
                  {"value": 60, "label": "scale up above 60 ms"},
                  {"value": 30, "label": "scale down below 30 ms"}]
    axes = {"left": {"label": "p99, ms", "min": 0}, "right": {"label": "nodes", "min": 0, "max": 8}}
    return widget(f"{title}: coordinator p99 and active nodes", start, end, metrics, horizontal, lines, axes)


def throughput_widget(title, start, end, lines):
    metrics = []
    for operation in OPERATIONS:
        metrics.append([NAMESPACE, "margosha.requests.count", "operation", operation, "role", "coordinator",
                        {"stat": "Sum", "label": f"{operation} requests a minute"}])
    metrics.append([NAMESPACE, "margosha.cluster.nodes.value", "role", "coordinator",
                    {"stat": "Maximum", "label": "active nodes", "yAxis": "right"}])
    metrics.append([NAMESPACE, "margosha.cluster.shards.value", "role", "coordinator",
                    {"stat": "Maximum", "label": "shards", "yAxis": "right"}])
    metrics.append([NAMESPACE, "margosha.migration.running.value", "role", "coordinator",
                    {"stat": "Maximum", "label": "migration running", "yAxis": "right"}])
    axes = {"left": {"label": "requests a minute", "min": 0}, "right": {"label": "nodes, shards", "min": 0, "max": 8}}
    return widget(f"{title}: coordinator throughput and active nodes", start, end, metrics, [], lines, axes)


def widget(title, start, end, metrics, horizontal, vertical, axes):
    return {"title": title, "width": 1400, "height": 450, "start": to_text(start), "end": to_text(end),
            "timezone": "+0000", "period": 60, "view": "timeSeries", "metrics": metrics, "yAxis": axes,
            "annotations": {"horizontal": horizontal, "vertical": vertical}}


def write_chart(path, chart):
    answer = aws("cloudwatch", "get-metric-widget-image", "--metric-widget", as_file(chart), "--output-format", "png")
    path.write_bytes(base64.b64decode(answer["MetricWidgetImage"]))


def aws(*arguments):
    executable = shutil.which("aws")
    if executable is None:
        sys.exit("The AWS CLI (aws) is not on the PATH.")
    result = subprocess.run([executable, *arguments, "--output", "json"], capture_output=True, text=True,
                            encoding="utf-8")
    if result.returncode != 0:
        sys.exit(f"aws {arguments[0]} {arguments[1]} failed: {result.stderr.strip()}")
    return json.loads(result.stdout)


def as_file(value):
    # A JSON argument goes through a file, so Windows and macOS shells don't change its quotes.
    file = tempfile.NamedTemporaryFile("w", suffix=".json", delete=False, encoding="utf-8")
    with file:
        json.dump(value, file)
    return "file://" + Path(file.name).as_posix()


def to_time(text):
    return datetime.strptime(text, TIME_FORMAT).replace(tzinfo=timezone.utc)


def to_text(moment):
    return moment.astimezone(timezone.utc).strftime(TIME_FORMAT)


def to_millis(moment):
    return int(moment.timestamp() * 1000)


def number(value):
    if value is None:
        return ""
    return f"{value:.1f}"


def millis(micros):
    if micros is None or micros == "":
        return ""
    return f"{float(micros) / 1000:.1f}"


if __name__ == "__main__":
    main()
