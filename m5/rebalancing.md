# Rebalancing: how records move when a shard is added or removed

This page describes how M5 moves records between shards when `shard-b` is added to the ring or removed from it.
The decision behind it is [ADR 0025](../adr/0025-rebalancing-algorithm.md). The limit of 1 to 2 shards comes from [ADR 0022](../adr/0022-capacity-within-instance-limit.md).

## The idea in short

- **The ring switches at once.** As soon as `shard-b` is added, every write for a key that now belongs to `shard-b`
  goes to `shard-b`.
- **The new owner pulls.** `shard-b`'s leader asks `shard-a`'s leader for the records that moved, one page at a time,
  and stores them. The records do not pass through the coordinator.
- **The old owner helps during the copy.** While the copy runs, the coordinator keeps the old ring too. A read of a
  key the new owner doesn't have yet goes to the old owner. A write operation to such a key first copies that one key.
- **Newer wins.** A copied record keeps its record version from M4 ([lww.md](../m4/lww.md)). The new owner stores a
  copy only if it is newer than what it already holds. So a copy never overwrites a write operation made during the copy.
- **Switch-over.** When every moved record is copied, the coordinator drops the old ring. From then on requests go
  only to the new owner, and the old copies on `shard-a` are never read again.

Removing `shard-b` is the same in reverse: `shard-a`'s leader pulls all of `shard-b`'s records.

## Adding `shard-b`

`shard-b` is an extra shard (`margosha.shard.extra=shard-b` in the coordinator's settings).
Its replicas register, but it stays out of the ring until `PUT /ring/shards/shard-b` is called.

1. **Checks.** The add is refused (400) if `shard-b` has no registered leader, or if another migration is still running. Only one migration runs at a time.
2. **Clear old data.** The coordinator calls `POST /migration/clear` on every registered replica of `shard-b`, the leader first.
   So nothing from `shard-b`'s last time in the ring comes back. The leader goes first so that a follower can't copy old entries back from it.
3. **Switch the ring.** `shard-b` joins the ring. The coordinator keeps the ring from before,
   and saves the migration in `ring.properties` in its data folder (`migrating=` and `previous=`).
4. **Find what moved.** The coordinator compares the two rings and gets the hash ranges that changed owner. 
   With 2 shards, about half of the ring moves from `shard-a` to `shard-b`.
5. **Start the pull.** The coordinator calls `POST /migration/pull` on `shard-b`'s leader with `shard-a`'s leader address and the ranges.
    The answer comes at once, and the copy runs in the background.
6. **Copy in pages.** `shard-b`'s leader calls `POST /migration/records` on `shard-a`'s leader again and again.
   - Each page holds up to 500 records in log order, deletes included, each with its record version.
   - Between pages the leader waits 50 ms, so the copy doesn't take all the shards' time.
   - A page that fails is tried again after a growing pause.
   - Each stored copy is a normal replicated write, so `shard-b`'s followers get it too.
7. **Check.** Every 5 s the coordinator calls `GET /migration/pull` on `shard-b`'s leader. 
   It keeps the numbers of records copied and left for `GET /migration` and the metrics.
8. **Switch-over.** When the pull is `DONE`, the coordinator drops the previous ring and saves that the migration ended. From now on only the new ring is used.

## Removing `shard-b`

`DELETE /ring/shards/shard-b` does the same steps with the roles swapped:

1. It is refused (400) for the last shard in the ring, or while another migration runs.
2. `shard-b` leaves the ring at once. Its ID is saved as removed, so its replicas don't add it back when they register again every 10 s.
3. Its replicas are **kept** while the copy runs, because reads and the pull still use them.
4. `shard-a`'s leader pulls all of `shard-b`'s records from `shard-b`'s leader.
5. When the pull is done, the migration ends, and only then does the coordinator forget `shard-b`'s replicas.

So `shard-b`'s nodes may be stopped only after `GET /migration` shows `running: false`.

## Reads and writes during the copy

The coordinator decides where a request goes. A key that did not change owner works as in M4. 
For a key that moved, it works like this:

```mermaid
sequenceDiagram
    actor Client
    participant C as Coordinator<br/>(ShardRoutingService)
    participant B as shard-b<br/>(new owner)
    participant A as shard-a<br/>(old owner)

    Note over B,A: the copy runs in the background:<br/>shard-b's leader pulls pages from shard-a's leader

    rect rgba(127, 127, 127, 0.1)
    Note over Client,A: Read of a moved key
    Client->>C: GET /tables/users/records/42
    C->>B: READ from R = 2 replicas
    alt shard-b has a version of the key (a delete counts)
        B-->>C: record (or 404 with a version)
        C-->>Client: shard-b's answer
    else shard-b has no version yet (not copied)
        B-->>C: 404, no version
        C->>A: READ from R = 2 replicas
        A-->>C: record
        C-->>Client: shard-a's answer
    end
    end

    rect rgba(127, 127, 127, 0.1)
    Note over Client,A: Write (create, update or delete) of a moved key
    Client->>C: PUT /tables/users/records/42
    C->>A: READ the key's current version
    A-->>C: record with its version (or nothing)
    opt shard-a has a version of the key
        C->>B: POST /migration/copies (this one key)
        B->>B: store only if newer than its own
    end
    C->>B: PUT to shard-b's leader
    B-->>C: 200 after W = 2 replicas stored it
    C-->>Client: 200
    end
```

Why each part is needed:

- **Read falls back only when the new owner has no version at all.** A key deleted on `shard-b` has a version, 
  so the read answers "not found" and does not bring the old record back from `shard-a`.
- **A write operation copies the key first.** Without it, an update of a key not copied yet would get 404 from `shard-b`, and
  a creation of an existing key would succeed and make a second record. With the copy, the update finds the record, and the creation still fails with 409.
- **The pull can't overwrite a write operation made during the copy.** The client's write gets a newer record version than the copy.
  When the pull later brings the older copy, `shard-b` sees it is not newer and ignores it.

## After the switch-over

The old copies of moved records stay on `shard-a`. They are not deleted, but they are never read again, because the
coordinator now uses only the new ring. So a key deleted after the switch-over does not come back from `shard-a`.

The record counts in CloudWatch leave the old copies out. The coordinator tells each replica which shards are in the
ring, and the replica counts only the records that ring gives to its shard. So right after a scale-up the count of
`shard-a` drops to about half, and the count of `shard-b` grows during the copy.

When `shard-b` is added again later, its old data is cleared first (step 2 of adding). The old copies on `shard-a`
are not a problem either. If `shard-b` is removed, its records are copied back to `shard-a`, and a newer copy wins
over the old one there.

## Restarts during a migration

- **The coordinator restarts.** It reads `ring.properties`, rebuilds the previous ring from the saved shard list, and
  goes on checking. If `shard-b`'s leader is still pulling, the copy just goes on. Requests during and after the
  restart are routed with both rings, as before.
- **The receiving leader restarts.** Its pull job is lost, so its status is `IDLE`. At the next check the coordinator
  sees this and starts the copy again from the beginning. Records it already holds are ignored, because a copy that
  is not newer is not stored. So nothing is lost and nothing is stored twice.

## Seeing the progress

`GET /migration` on the coordinator shows the migration:

```json
{ "running": true, "shardId": "shard-b", "copied": 1500, "left": 3500, "completedAt": null }
```

- `copied` counts the records the new owner received so far.
- `left` counts the records still on the old owner. It is 0 until the first page arrives.
- `completedAt` shows when the last migration ended. It is kept only in memory, so it is empty after a coordinator restart until the next migration ends.

The same values are sent to CloudWatch as `margosha.migration.running` (1 or 0), `margosha.migration.copied` and
`margosha.migration.left`.

## The internal endpoints

All of them are described in [openapi.yaml](../app/api/src/main/resources/openapi.yaml).

On the coordinator:
- `PUT /ring/shards/{shardId}` adds a shard and starts its migration.
- `DELETE /ring/shards/{shardId}` removes a shard and starts its migration.
- `GET /migration` shows the progress.

On the replicas:
- `POST /migration/records` lists one page of the moving records (old owner).
- `POST /migration/copies` stores copies that are newer (new owner's leader).
- `POST /migration/pull` starts the pull, and `GET /migration/pull` shows it (new owner's leader).
- `POST /migration/clear` deletes all records and the log of a replica.

## Settings

- `margosha.migration.page-size=500` is the number of records in one page (replicas).
- `margosha.migration.pause=50ms` is the wait between pages (replicas).
- `margosha.migration.timeout=5s` is the timeout of a single page request (replicas).
- `margosha.migration.check-interval=5s` is how often the coordinator checks the pull.

## What it doesn't do

- **Only one migration at a time.** A second add or remove is refused until the first one ends.
- **Old copies are not deleted** from the old owner. They take disk space until that shard's data is cleared.
- **A replica that was not registered** when `shard-b` was added is not cleared. It catches up from its leader, which was cleared.
- **The removed shard's leader must stay up** until the copy ends. If it stops, the pull keeps trying again and the migration doesn't end.

## The steps and the tests that check them

Each step above is checked by an in-process test.

| Step | What the test checks | Test |
|---|---|---|
| Adding a shard | Only the keys that change owner move, and they are about half of all keys | `HashRingTest.addingSecondShardMovesOnlyKeysToItAndAboutHalfOfThem` |
| Adding a shard | The moved ranges hold exactly the keys that change owner | `HashRingTest.movedRangesOfAdditionHoldExactlyKeysThatChangeOwner` |
| Adding a shard | With 10,000 records, the added shard gets exactly the records it now owns (40% to 60%), and every record reads correctly | `MigrationTest.addedShardGetsOnlyRecordsItNowOwnsAndEveryRecordReadsCorrectly` |
| Adding a shard | A shard added again holds no record from its last time in the ring | `MigrationTest.shardAddedAgainHoldsNoRecordFromItsLastTimeInRing` |
| Adding a shard | An add is refused when the shard has no registered leader | `ShardRegistryServiceTest.addingShardWithoutRegisteredLeaderIsRefused` |
| Adding a shard | An add is refused while another migration runs | `ShardRegistryServiceTest.addingShardWhileMigrationRunsIsRefused` |
| During the copy | A read of a key not copied yet comes from the old shard | `RoutingDuringMigrationTest.readOfKeyNotCopiedYetReturnsRecordFromOldShard` |
| During the copy | A read of a key already copied comes from the new shard | `RoutingDuringMigrationTest.readOfKeyAlreadyCopiedReturnsRecord` |
| During the copy | An update of a key not copied yet works | `RoutingDuringMigrationTest.updateOfKeyNotCopiedYetSucceeds` |
| During the copy | A creation of an existing key not copied yet fails with 409 | `RoutingDuringMigrationTest.createOfExistingKeyNotCopiedYetFails` |
| During the copy | An update made during the copy is kept after it | `RoutingDuringMigrationTest.updateDuringCopyIsKeptAfterMigration` |
| During the copy | A deletion made during the copy is still "not found" after it | `RoutingDuringMigrationTest.deleteDuringCopyIsNotFoundAfterMigration` |
| The copy itself | Records are listed in pages, in the order they were written | `RecordCopyControllerTest.recordsAreListedInPagesInOrderTheyWereWritten` |
| The copy itself | Only records whose key falls in the ranges are listed | `RecordCopyControllerTest.onlyRecordsWhoseKeyHashesIntoRangesAreListed` |
| The copy itself | A deleted record is listed too, with its version | `RecordCopyControllerTest.deletedRecordIsListedWithItsVersion` |
| The copy itself | A newer copy is stored with its own version | `RecordCopyControllerTest.newerCopyIsStoredWithItsOwnVersion` |
| The copy itself | An older copy is ignored | `RecordCopyControllerTest.olderCopyIsIgnored` |
| The copy itself | A stored copy reaches the followers | `RecordCopyControllerTest.storedCopyReachesTheFollowers` |
| The copy itself | A follower refuses copies (421) | `RecordCopyControllerTest.followerRefusesCopies` |
| The copy itself | A cleared leader and follower start again from an empty log | `RecordCopyControllerTest.clearedLeaderAndFollowerStartAgainFromEmptyLog` |
| Switch-over | A key deleted after the switch-over doesn't come back from the old shard | `MigrationTest.keyDeletedAfterSwitchOverDoesNotComeBackFromOldShard` |
| Switch-over | An old copy is never read after the switch-over | `MigrationTest.oldCopyIsNeverReadAfterSwitchOver` |
| Restart | The coordinator restarts in the middle, and every record ends readable with none stored twice | `MigrationTest.migrationGoesOnAfterCoordinatorRestartsInTheMiddle` |
| Restart | A running migration is kept in `ring.properties` after a restart | `RingMembershipTest.runningMigrationIsKeptAfterRestart` |
| Restart | An ended migration is gone after a restart | `RingMembershipTest.endedMigrationIsGoneAfterRestart` |
| Removing a shard | Only the removed shard's keys move back | `HashRingTest.removingShardMovesOnlyItsKeysBack` |
| Removing a shard | All moved ranges go from the removed shard to the one left | `HashRingTest.movedRangesOfRemovalGoFromRemovedShardToOneLeft` |
| Removing a shard | The removed shard's replicas are kept while its records move | `ShardRegistryServiceTest.removedShardLeavesRingButKeepsItsReplicasWhileItsRecordsMove` |
| Removing a shard | The removed shard's replicas are forgotten when the migration ends | `ShardRegistryServiceTest.removedShardsReplicasAreForgottenWhenMigrationEnds` |
| Removing a shard | Every record is still readable after the removal | `MigrationTest.removingShardKeepsEveryRecordReadable` |
| After the switch-over | Each shard reports only the records it owns, while `shard-a` still holds them all | `MigrationTest.afterScaleUpEachShardReportsOnlyRecordsItOwns` |
| Progress | During the copy, the status shows the shard, and copied + left equals the moved records | `MigrationTest.statusDuringMigrationShowsShardAndRecordsCopiedAndLeft` |
| Progress | After the copy, the status shows when it completed and nothing left | `MigrationTest.statusAfterMigrationShowsWhenItCompletedAndNothingLeft` |

To run them, from `app/`:

Windows PowerShell:
```powershell
.\mvnw.cmd verify -pl api,ring,node -am "-Dtest=MigrationTest,RoutingDuringMigrationTest,RecordCopyControllerTest,HashRingTest,ShardRegistryServiceTest,RingMembershipTest" "-Dsurefire.failIfNoSpecifiedTests=false"
```

macOS/Linux:
```bash
./mvnw verify -pl api,ring,node -am -Dtest=MigrationTest,RoutingDuringMigrationTest,RecordCopyControllerTest,HashRingTest,ShardRegistryServiceTest,RingMembershipTest -Dsurefire.failIfNoSpecifiedTests=false
```

The checks on AWS (record counts per shard before and after, and reads during a migration) are in `m5/checks/rebalancing.md`.
