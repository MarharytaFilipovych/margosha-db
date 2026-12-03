# Spec Delta

## ADDED Requirements

### Requirement: Benchmark with autoscaling
The M5 benchmark SHALL run YCSB against the deployed store with autoscaling turned on, in three phases: a gradual load
increase, a sudden spike, and sustained high load. The target rate and length of each phase SHALL be written down.

#### Scenario: Three load phases
- **WHEN** a reviewer opens the M5 benchmark results
- **THEN** they see the gradual, spike and sustained phases, each with its target rate, its length and the YCSB output

### Requirement: Results over time
For each phase, the M5 results SHALL show latency (p99 at least), throughput and the number of active nodes over
time, on one time axis, together with the times scaling actions started and ended.

#### Scenario: Scale-up during the benchmark
- **WHEN** a scale-up happens during the benchmark
- **THEN** the results show when it started, when the new nodes took traffic, and how latency and throughput changed around it

### Requirement: Final comparison with the M2 baseline
The M5 results SHALL be compared with the M2 baseline, using the same workload and record count for the comparable
part: throughput and the average, 95th and 99th percentile latency per operation, with an explanation of where M5 is
better and where it is worse, and why.

#### Scenario: Reviewer compares M2 and M5
- **WHEN** a reviewer opens the M5 benchmark results
- **THEN** they see the M2 and M5 numbers side by side for each operation, and the explanation of each difference
