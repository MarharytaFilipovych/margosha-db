# kv-api Specification

## Purpose
Defines the client-facing contract of the key-value store: the API specification document, table definitions with a compound primary key, and the record operations with their results and errors.

## Requirements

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

### Requirement: Register a table definition
The API SHALL let a client register a table with a name, the name of its partition key attribute and, optionally, the name of its sort key attribute. Together, the partition key and the sort key (if defined) form the table's primary key.

#### Scenario: Table with partition key only
- **WHEN** a client registers table `users` with partition key `user_id`
- **THEN** the table is created and every record in it is identified by `user_id` alone

#### Scenario: Table with partition key and sort key
- **WHEN** a client registers table `orders` with partition key `customer_id` and sort key `order_id`
- **THEN** the table is created and every record in it is identified by the pair (`customer_id`, `order_id`)

#### Scenario: Invalid table definition
- **WHEN** a client registers a table with an empty name or without a partition key
- **THEN** the request is rejected with a validation error and no table is created

#### Scenario: Table already exists
- **WHEN** table `users` exists and a client registers `users` again
- **THEN** the request is rejected with a conflict error and the existing table is kept

### Requirement: Record shape
A record SHALL consist of its primary key values and a set of named attributes with string values. Primary key values SHALL be non-empty strings.

#### Scenario: Missing key attribute
- **WHEN** a client sends a record for table `orders` without a value for the sort key `order_id`
- **THEN** the request is rejected with a validation error

### Requirement: CREATE puts a new record
The CREATE operation SHALL store a record under its primary key. If a record with that key already exists, the request SHALL be rejected with a conflict error and the existing record SHALL be kept.

#### Scenario: New record
- **WHEN** a client creates record `user_id=42` with attribute `name=Ann` in table `users`
- **THEN** a later READ of `user_id=42` returns `name=Ann`

#### Scenario: Record already exists
- **WHEN** record `user_id=42` exists and a client creates `user_id=42` again
- **THEN** the request is rejected with a conflict error and the existing record is unchanged

### Requirement: READ returns a record
The READ operation SHALL return the record stored under the given primary key, with all its attributes.

#### Scenario: Record exists
- **WHEN** a client reads a key that has a record
- **THEN** it receives the record's key values and attributes

#### Scenario: Record does not exist
- **WHEN** a client reads a key that has no record
- **THEN** the request fails with a not-found error

### Requirement: EXISTS checks for a record
The EXISTS operation SHALL return whether a record is stored under the given primary key, without returning the record.

#### Scenario: Present and absent keys
- **WHEN** a client checks a key that has a record and a key that has none
- **THEN** it receives true for the first and false for the second

### Requirement: UPDATE replaces a record
The UPDATE operation SHALL replace all attributes of an existing record with the given ones. Updating a key that has no record SHALL fail with a not-found error.

#### Scenario: Update existing record
- **WHEN** record `user_id=42` has attributes `name=Ann, city=Kyiv` and a client updates it with `name=Bob`
- **THEN** a later READ of `user_id=42` returns only `name=Bob`

#### Scenario: Update of missing record
- **WHEN** a client updates a key that has no record
- **THEN** the request fails with a not-found error and no record is created

### Requirement: DELETE removes a record
The DELETE operation SHALL remove the record stored under the given primary key.
Deleting a key that has no record SHALL fail with a not-found error.

#### Scenario: Delete existing record
- **WHEN** a client deletes `user_id=42` and then checks it with EXISTS
- **THEN** EXISTS returns false

#### Scenario: Delete missing record
- **WHEN** a client deletes a key that has no record
- **THEN** the request fails with a not-found error

### Requirement: Unexpected server errors
When an operation fails because of an error the server did not expect, the API SHALL answer with an internal error in the shared error format (an error code and a message), not with a framework-specific error page.

#### Scenario: Unexpected failure
- **WHEN** an operation fails because of an unexpected error in the server
- **THEN** the client receives an internal error with an error code and a message

### Requirement: Operations on unknown tables
Every record operation on a table that is not registered SHALL fail with a not-found error for the table.

#### Scenario: Record operation on unknown table
- **WHEN** a client creates a record in table `ghost` that was never registered
- **THEN** the request fails with a not-found error for the table and nothing is stored

### Requirement: Table definitions survive a coordinator restart
In sharded mode, the coordinator SHALL keep registered table definitions on its disk, so that after a restart the
tables are still registered and their records, kept by the replicas, can be used without registering the tables again.

#### Scenario: Coordinator restarts
- **WHEN** a table is registered, a record is created in it, and the coordinator restarts
- **THEN** the record can be read without registering the table again, and registering the table again fails because it already exists

### Requirement: Client API unchanged apart from the trace ID
The record and table operations SHALL keep their M3 request and response bodies and status codes. The only client
visible addition SHALL be the optional trace ID request header and the trace ID response header.

#### Scenario: Existing client
- **WHEN** the YCSB binding or an M3 client calls the M4 coordinator without a trace ID header
- **THEN** every operation answers with the same bodies and status codes as in M3
