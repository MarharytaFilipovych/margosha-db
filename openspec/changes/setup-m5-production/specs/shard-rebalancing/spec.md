# Spec Delta

## Purpose

Moves records to their new shard when a shard is added to or removed from the ring, without losing records and
without stopping reads, so that data spreads evenly over the shards that are running.

## ADDED Requirements

### Requirement: Only moved keys are copied
When the ring changes, the store SHALL copy only the records whose owner is different on the new ring, from their
old shard to their new one. Records whose owner did not change SHALL NOT be copied.

#### Scenario: Third shard added
- **WHEN** a third shard joins a ring of 2 shards that holds 10,000 records
- **THEN** only the records the new ring gives to the new shard are copied, they are at most 45% of all records, and no record is copied between the 2 old shards

#### Scenario: Shard removed
- **WHEN** one of 3 shards is removed
- **THEN** only the records of the removed shard are copied, each to the shard that owns it on the new ring

### Requirement: Migration runs in the background
The copy SHALL run as a background job on the store, as the rebalancing ADR decides. Client requests SHALL keep
being served while it runs.

#### Scenario: Requests during a migration
- **WHEN** clients read and write while records are being copied to a new shard
- **THEN** their requests succeed as they would without a migration, apart from the added latency

### Requirement: Old shard serves reads until the migration completes
While a record is being moved, a read or an exists check for it SHALL return the record as it was before the move
started, or a newer version. A record SHALL NOT read as "not found" because of the move.

#### Scenario: Read of a key not copied yet
- **WHEN** a client reads a key whose owner changed on the ring and which has not been copied yet
- **THEN** the store returns the record from the old shard

#### Scenario: Read of a key already copied
- **WHEN** a client reads a key that has already been copied to its new shard
- **THEN** the store returns the record

### Requirement: Writes during a migration are not lost
A write to a moving key while the copy runs SHALL be kept after the migration completes. An older copy SHALL NOT
replace a newer write, under the Last-Write-Wins rule.

#### Scenario: Update during the copy
- **WHEN** a client updates a key while it is being moved and later reads it
- **THEN** the read returns the updated record, not the copied older one

#### Scenario: Update of a key not copied yet
- **WHEN** a client updates a moving key that has not been copied to its new shard yet
- **THEN** the update succeeds as if no migration ran, and a later read returns the updated record

#### Scenario: Create of an existing key not copied yet
- **WHEN** a client creates a record whose key already exists on the old shard and has not been copied yet
- **THEN** the create fails with the already-exists error

#### Scenario: Delete during the copy
- **WHEN** a client deletes a key while it is being moved and later reads it
- **THEN** the record is not found

### Requirement: Switch-over after the copy
When every moved record has been copied, the new ring SHALL become the only one used for requests. What happens to
the old copies left on the old shard SHALL be as the rebalancing ADR decides, and they SHALL NOT be returned to
clients after the switch-over.

#### Scenario: Migration completes
- **WHEN** every moved record has been copied to its new shard
- **THEN** requests for those keys go only to the new owner, and a key deleted after the switch-over does not come back from the old shard

### Requirement: Migration survives a restart
If the coordinator or a replica involved in a migration restarts while it runs, the migration SHALL continue or start
again until it completes, and SHALL NOT lose or duplicate records.

#### Scenario: Coordinator restarts during a migration
- **WHEN** the coordinator restarts while records are being copied
- **THEN** the migration completes after the restart, and every record can be read from its owner on the new ring

### Requirement: Migration progress is visible
The store SHALL show whether a migration is running, which shard it is for, how many records have been copied and how
many are left, and when it completed.

#### Scenario: Checking a running migration
- **WHEN** the migration status is read while a migration runs
- **THEN** it shows the shard it is for, the records copied so far and the records left

### Requirement: Distribution before and after is shown
The number of records each shard holds SHALL be visible on the M4 dashboard, so that the before and after sizes of a
rebalance can be read and written down.

#### Scenario: Distribution after adding a shard
- **WHEN** records are written to 1 shard and then a second shard is added and the migration completes
- **THEN** the dashboard shows the record count of each shard before and after, and after it each of the 2 shards holds between 40% and 60% of the records
