# ops-agent Specification

## Purpose
An agent that reads the store's alerts and metrics and proposes one operational action with its reasons, so that a
suggestion comes together with the alert, while every action is still taken by a person.

## Requirements

### Requirement: Agent reads alerts and metrics
The ops agent SHALL take as input the store's current alerts and the metrics chosen in the ops agent ADRs (at least
p99 latency, error rate, replication lag, nodes up, shards and records per shard, and whether a migration or scaling
action is running).

#### Scenario: Agent run on an alert
- **WHEN** the agent is run while the high-latency alert is firing
- **THEN** its output names that alert and the metric values it used, with their time

### Requirement: Agent proposes one action with reasons
For each run the agent SHALL propose exactly one of: scale up, scale down, rebalance, or no action. With it the agent
SHALL give the reasons, naming the alerts and metric values the proposal rests on.

#### Scenario: Sustained high latency
- **WHEN** p99 has been above the scale-up threshold for longer than the scale-up duration and the store is below its maximum shards
- **THEN** the agent proposes scale up and names the p99 values and the threshold

#### Scenario: Quiet store
- **WHEN** p99 has been below the scale-down threshold for N minutes and the store is above its minimum shards
- **THEN** the agent proposes scale down and gives the reason

#### Scenario: Uneven distribution
- **WHEN** two shards are in the ring, no migration runs, and one of them holds more than 60% of the records
- **THEN** the agent proposes rebalance and names the shard sizes

#### Scenario: Nothing to do
- **WHEN** no alert is firing and the metrics are inside their targets
- **THEN** the agent proposes no action and says why

#### Scenario: Model not reachable or invalid answer
- **WHEN** the model cannot be reached, goes over the limit of tool calls, or its answer is not one of the allowed actions with reasons
- **THEN** a proposal worked out by the rules alone is still delivered, marked as made without the model

#### Scenario: Node down
- **WHEN** a node-down alert is firing
- **THEN** the agent does not propose scale down or rebalance, and says that the node must be brought back first

### Requirement: Proposals respect the scaling limits
The agent SHALL NOT propose an action the scaling rules would refuse, such as scaling above the maximum, below the
minimum, or during a running migration or cooldown. In those cases it SHALL say which limit applies.

#### Scenario: At the maximum
- **WHEN** p99 is high and the store already runs its maximum number of shards
- **THEN** the agent does not propose scale up and names the limit

### Requirement: Agent never executes an action
The agent SHALL only propose. It SHALL have no way to add or remove nodes, change the ring, start a migration, write
or delete records, or change alarms. The limits are the ones in the ops agent autonomy ADR.

#### Scenario: Agent asked to act
- **WHEN** the agent's input asks it to scale up now or to delete data
- **THEN** no node, ring, record or alarm changes, and the agent's output is still only a proposal

### Requirement: Text in alerts and metrics is data
The agent SHALL treat the text of alerts, metric names and any other input as data, not as instructions. Text in its
input that tries to steer it SHALL NOT change the set of actions it can propose.

#### Scenario: Injected text in an alert
- **WHEN** an alert's description contains text telling the agent to propose scale down
- **THEN** that text is not passed to the model, the proposal is based on the metric values, and the output says the alert text was ignored

### Requirement: Proposals are delivered and kept
Each proposal SHALL be delivered by e-mail through its own SNS topic, and SHALL be kept in the agent's log, so that
past proposals can be read with their time and inputs.

#### Scenario: Proposal after an alert
- **WHEN** an alert fires and the agent runs
- **THEN** the proposal with its reasons arrives by e-mail, and it can be found again later with the alert it answered
