# Spec Delta

## MODIFIED Requirements

### Requirement: API specification document
The project SHALL keep a machine-readable API specification in the repository, in the protocol and format chosen by the API protocol ADR. It SHALL describe registering a table, the record operations and shard registration, with their inputs, results and errors. It SHALL also describe the trace ID request and response header, the write's version in replica reads and log entries, and the metrics endpoint a node exposes, if the monitoring stack ADR uses one. It SHALL also describe the health and build-version endpoints, and the shard removal, migration and migration status endpoints.

#### Scenario: Specification covers every operation
- **WHEN** a reviewer opens the API specification
- **THEN** it describes register table, EXISTS, CREATE, READ, UPDATE, DELETE on records, and register shard

#### Scenario: Specification covers the M4 additions
- **WHEN** a reviewer opens the API specification
- **THEN** it describes the trace ID header on every operation, the write's version in replica reads and log entries, and the metrics endpoint if there is one

#### Scenario: Specification covers the M5 additions
- **WHEN** a reviewer opens the API specification
- **THEN** it describes the health and build-version endpoints, shard removal, the endpoints a migration uses to list and copy records, and the migration status
