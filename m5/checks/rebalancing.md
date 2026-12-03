# Rebalancing on AWS

This check shows how the records split between the shards when `shard-b` is added and removed, and that every key can
be read while records move. After the add, each shard must hold between 40% and 60% of the records (the
`shard-rebalancing` spec). How the copy works is in [../rebalancing.md](../rebalancing.md).

The counts leave out the old copies that stay on `shard-a` after a scale-up: the coordinator tells each replica which
shards are in the ring, and the replica counts only the records that ring gives it.

Checked on 2026-12-02, during [scale_up.md](scale_up.md) and [scale_down.md](scale_down.md). All times are UTC.

## 1. Record counts per shard

The newest count of each shard's leader from the last 5 minutes:
```powershell
Records
```
```bash
records
```

| Moment | `shard-a` | `shard-b` | Split |
|---|---|---|---|
| Before the add (19:00) | 0 | none | the store was empty |
| After the add, all records loaded (19:29) | 37,036 | 32,964 | 52.9% to 47.1% |
| After the removal (20:05) | 70,000 | none | 100% on `shard-a` |

**After the addition** the split is 52.9% to 47.1%, inside the 40–60% limit. It is almost the same as the 52.8% to 47.2%
that [ADR 0005](../../adr/0005-hash-function-and-vnodes.md) measured for this ring. The two counts add up to 70,000:
the 50,000 YCSB records and the 20,000 check records, so none is counted twice and none is missing.

**Before the addition** the store was empty. The load scaled it up at 19:06 ([scale_up.md, step 2](scale_up.md#2-load-the-records)), when `shard-a` held about 17,500 records.
The migration copied 8,781 of them, about half, and the rest of the load went straight to the shard that owns each key.

**After the removal** `shard-a` holds all 70,000 records, the same total as before. At 20:05 `Records` still shows
32,964 for `shard-b`. That is its last count from before it left the ring, because a shard outside the ring sends none.

The dashboard shows the same. In "Shard distribution: records per replica", the 3 replicas of each shard grow together to about 37,000 and 33,000. 
At each removal (20:00, 20:37, 21:16) `shard-a`'s replicas rise to 70,000 and `shard-b`'s line ends. 
At each later add (20:12, 20:49) they fall back to about 37,000 and `shard-b`'s line comes back at about 33,000.
So every add and every removal gave the same split.

![Records after the add](images/rebalancing/1-records-after-add.png)

![Records after the removal](images/rebalancing/1-records-after-removal.png)

![Records per replica over 3 hours](images/rebalancing/1-records-per-replica-3h.png)

## 2. Reads during the migrations

`keys.py` reads all 20,000 check records again and again while a migration runs, and once more after it ends:

Windows (PowerShell):
```powershell
Bench "source /etc/profile.d/margosha-bench.sh && python3 keys.py read 20000 --during-migration"
```

macOS / Linux:
```bash
bench "source /etc/profile.d/margosha-bench.sh && python3 keys.py read 20000 --during-migration"
```

It was started at 20:31:40 and waited. The output:
```
20:31:40 waiting for a migration to start (up to an hour)
20:36:53 the migration runs, reading
20:46:24 found 20000, not found 0, other errors 0
20:58:49 found 19992, not found 0, other errors 8
2 passes, not found in all passes: 0
```

- **The first pass** started at 20:36:53, when `shard-b` was being removed, and its records moved to `shard-a` until
  20:37:28. So it read keys while they moved, and right after. All 20,000 were found.
- **The second pass** ran while the store scaled up again at 20:48–20:51 ([scale_down.md, step 6](scale_down.md#6-the-cycles-after-it)),
  so it read while records moved the other way. No key was "not found". 8 reads got another error.

A one-time read from 20:09 to 20:19 also crossed a scale-up migration (20:12–20:15):
```
20:19:46 found 19996, not found 0, other errors 4
```

So during 3 migrations, about 60,000 reads, not one key was "not found".

The 12 "other errors" were not caused by the moving records. The coordinator's error panel shows a few failed reads at
about 20:07 and 20:55, not at the migrations (20:12–20:15 and 20:49–20:51). At those times one shard was serving about
2,000 reads a minute with a p99 of 600–800 ms, so a few reads failed because a shard didn't answer in time. 
A client would retry them. They don't mean a record was missing.

The replicas' error panel shows bursts of "not found" answers from the replicas at the moments records moved (19:08,
20:00, 20:13, 20:51), up to about 700 a minute. Those stayed inside the store: while a migration runs, a key the new
owner doesn't have yet is read from the old owner, which keeps its copy ([ADR 0025](../../adr/0025-rebalancing-algorithm.md),
[../rebalancing.md](../rebalancing.md)).
No "not found" reached the client.

![Coordinator errors over 3 hours](images/overview/3h-coordinator-errors.png)

![Replica errors over 3 hours](images/overview/3h-replica-errors.png)

The first scale-up's migration (19:06–19:07) was not read: it ended in less than a minute, before the read check was started.

![Reads during the migrations](images/rebalancing/2-reads-during-migration.png)

![Read during the second scale-up](images/rebalancing/2-read-during-second-scale-up.png)

## Summary

After the addition the records split 52.9% to 47.1%, inside the spec's 40–60%, and after the removal all 70,000 were back on `shard-a`. 
Every later add and removal gave the same split. During 3 migrations no read of the 20,000 check records was "not found". 
12 reads out of about 60,000 failed because the single overloaded shard didn't answer in time, not because of the migrations.
