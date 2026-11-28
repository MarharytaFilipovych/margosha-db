package com.margosha.node.shard.service;

import java.util.List;
import java.util.Optional;

import com.margosha.api.model.Attributes;
import com.margosha.api.model.CopyResult;
import com.margosha.api.model.HashRange;
import com.margosha.api.model.PrimaryKey;
import com.margosha.api.model.RecordPage;
import com.margosha.api.model.RecordRangesRequest;
import com.margosha.api.model.ReplicationEntry;
import com.margosha.node.common.exception.ValidationException;
import com.margosha.node.shard.replication.exception.NotLeaderException;
import com.margosha.node.shard.replication.exception.WriteNotConfirmedException;
import com.margosha.node.shard.replication.leader.ReplicationLeader;
import com.margosha.node.shard.replication.model.LogEntry;
import com.margosha.node.shard.replication.model.ReplicaIdentity;
import com.margosha.node.shard.replication.storage.ReplicaStorage;
import com.margosha.ring.HashRing;
import com.margosha.ring.RingSettings;
import com.margosha.ring.RoutingKeys;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;

/**
 * The replica's side of a migration: the old owner lists the records of the moving ranges, and the new
 * owner's leader stores each copy that is newer than its own, as a replicated write.
 */
@RequiredArgsConstructor
public class RecordCopyService {

	@NonNull
	private final ReplicaStorage storage;

	@NonNull
	private final ReplicaIdentity identity;

	/** Null on a follower: only the leader stores copies. */
	private final ReplicationLeader leader;

	private final int confirmationsNeeded;

	private final HashRing hashing = RingSettings.load().newRing();

	public void clear() {
		storage.clear();
		if (leader != null) {
			leader.logCleared();
		}
	}

	public RecordPage list(@NonNull RecordRangesRequest request) {
		List<LogEntry> records = storage.recordsAfter(request.after(), request.limit() + 1,
				key -> inRanges(request.ranges(), hashing.hash(RoutingKeys.of(key))));
		boolean more = records.size() > request.limit();
		return new RecordPage(records.stream().limit(request.limit()).map(LogEntry::toReplicationEntry).toList(), more);
	}

	public CopyResult store(@NonNull List<ReplicationEntry> records) {
		requireLeader();
		records.forEach(RecordCopyService::check);
		int stored = 0;
		long lastStored = 0;
		for (ReplicationEntry record : records) {
			Optional<LogEntry> entry = storage.storeIfNewer(record.table(),
					new PrimaryKey(record.partitionKey(), record.sortKey()),
					record.deleted() ? null : Attributes.of(record.attributes()), record.recordVersion());
			if (entry.isPresent()) {
				stored++;
				lastStored = entry.get().logVersion();
				leader.entryAppended(lastStored);
			}
		}
		if (lastStored > 0 && !leader.awaitConfirmations(lastStored)) {
			throw new WriteNotConfirmedException(lastStored, confirmationsNeeded);
		}
		return new CopyResult(stored, records.size() - stored);
	}

	public void requireLeader() {
		if (leader == null) {
			throw new NotLeaderException(identity.shardId(), identity.replicaId());
		}
	}

	private static boolean inRanges(List<HashRange> ranges, long hash) {
		return ranges.stream().anyMatch(range -> range.contains(hash));
	}

	private static void check(ReplicationEntry record) {
		if (record.table() == null || record.partitionKey() == null || record.recordVersion() == null) {
			throw new ValidationException("A copied record needs its table, partition key and record version");
		}
		if (!record.deleted() && record.attributes() == null) {
			throw new ValidationException("A copied record that is not deleted needs its attributes");
		}
	}
}
