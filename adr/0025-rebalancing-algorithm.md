# ADR 0025: Rebalancing algorithm

## Context

[ADR 0022](0022-capacity-within-instance-limit.md) lets the store grow from `shard-a` to `shard-a` and `shard-b`, and shrink back.
Each time, about half of the records change owner on the ring ([ADR 0005](0005-hash-function-and-vnodes.md)).
The Lambda of [ADR 0023](0023-autoscaling-mechanism.md) tells the coordinator to add or remove `shard-b`.

We need to move only the keys that now belong to another shard, in a background job,
and to keep the old shard serving reads until the move is done. 
A scale-up happens when the store is busy, and in M2 the coordinator was the first node to run out of CPU.

Every replica keeps the version of each record, also of a deleted one ([ADR 0016](0016-record-versioning.md)), 
and Last-Write-Wins picks the newer version.

## Alternatives considered

- **The coordinator copies the records.** Simple, but half of the records would pass through the coordinator exactly when it is busy. Rejected.
- **Reads and writes stay on the old owner until the copy is done.** Reads stay simple, but the busy shard keeps all
  the load during the copy, and the switch needs a short pause of writes. Rejected.
- **Delete the old copies after the move.** Frees memory, but each delete gets a newer version,
  which would beat the older versions copied back on a scale-down. Rejected.
- **Save the copy's progress, to continue after a restart.** Needs a cursor file and a sorted listing on the source,
  to save about a minute after a rare restart. Rejected.

## Decision

**The new owner's leader pulls the moving records from the old owner's leader, and the ring switches at once.**

- **The copy** keeps each record's version, deletes included. A record is stored only if it is newer.
- **During the copy,** reads and writes go to the new owner. 
   For a key it doesn't have yet, the coordinator asks the old owner (a read) or copies that key first (a write).
- **After the copy,** the old copies stay on the old shard and are never read. `shard-b`'s data is cleared before it is added again.
- **After a restart,** the copy starts again from the beginning.

## Consequences

- Only the moved keys are copied, and the coordinator does little of the work.
- Copying a record twice is harmless, because a copy that is not newer is ignored.
- During the copy, a read or write of a key not yet copied takes one more call.
- `shard-a` keeps its old copies after a scale-up. It held all records before, so this needs no more memory.
- A restart in the middle costs a new copy from the start, about a minute for 50,000 records.
