package com.margosha.node.coordinator.storage;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

import com.margosha.api.model.Attributes;
import com.margosha.api.model.PrimaryKey;
import com.margosha.api.model.ReplicationEntry;
import com.margosha.node.common.exception.RecordNotFoundException;
import com.margosha.node.common.metrics.RequestMetrics;
import com.margosha.node.common.storage.RecordStorage;
import com.margosha.node.coordinator.model.ReplicaAnswer;
import com.margosha.node.coordinator.replica.QuorumReader;
import com.margosha.node.coordinator.replica.ReplicaClient;
import com.margosha.node.coordinator.replica.ReplicaSet;
import com.margosha.node.coordinator.service.ShardRegistryService;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;

@RequiredArgsConstructor
public class ShardRoutingService implements RecordStorage {

	@NonNull
	private final ShardRegistryService shardRegistryService;

	@NonNull
	private final QuorumReader quorumReader;

	@NonNull
	private final RequestMetrics metrics;

	@Override
	public void create(String table, PrimaryKey key, Attributes attributes) {
		copyFromOldOwner(table, key);
		owner(key).leader().create(table, key, attributes);
	}

	@Override
	public Attributes read(String table, PrimaryKey key) {
		ReplicaAnswer newest = readWithFallback(key, replica -> replica.read(table, key));
		if (!newest.exists()) {
			throw new RecordNotFoundException(table, key);
		}
		return newest.attributes();
	}

	@Override
	public boolean exists(String table, PrimaryKey key) {
		return readWithFallback(key, replica -> replica.exists(table, key)).exists();
	}

	@Override
	public void update(String table, PrimaryKey key, Attributes attributes) {
		copyFromOldOwner(table, key);
		owner(key).leader().update(table, key, attributes);
	}

	@Override
	public void delete(String table, PrimaryKey key) {
		copyFromOldOwner(table, key);
		owner(key).leader().delete(table, key);
	}

	/** The replica set of the shard that owns the key; counts the request for that shard. */
	private ReplicaSet owner(PrimaryKey key) {
		ReplicaSet replicaSet = shardRegistryService.replicaSetFor(key);
		metrics.shardRequest(replicaSet.getShardId());
		return replicaSet;
	}

	/**
	 * Reads from the owner. When the owner has no version of the key (not even a delete) and the key moved in a
	 * running migration, it was not copied yet, so the old owner's answer is returned.
	 */
	private ReplicaAnswer readWithFallback(PrimaryKey key, Function<ReplicaClient, ReplicaAnswer> request) {
		ReplicaAnswer answer = quorumReader.read(owner(key), request);
		boolean ownerHasKey = answer.recordVersion() != null;
		if (ownerHasKey) {
			return answer;
		}
		Optional<String> oldOwner = shardRegistryService.oldOwnerFor(key);
		if (oldOwner.isEmpty()) {
			return answer;
		}
		ReplicaSet oldReplicas = shardRegistryService.replicaSetOf(oldOwner.get());
		return quorumReader.read(oldReplicas, request);
	}

	/**
	 * Before a write to a key that moved in a running migration, copies the key's current version (a delete too) from
	 * the old owner to the new owner's leader. The new owner keeps the copy only if it is newer than its own, so a key
	 * already copied or already written there is left as it is.
	 */
	private void copyFromOldOwner(String table, PrimaryKey key) {
		Optional<String> oldOwner = shardRegistryService.oldOwnerFor(key);
		if (oldOwner.isEmpty()) {
			return;
		}
		ReplicaSet oldReplicas = shardRegistryService.replicaSetOf(oldOwner.get());
		ReplicaAnswer old = quorumReader.read(oldReplicas, replica -> replica.read(table, key));
		boolean oldOwnerHasKey = old.recordVersion() != null;
		if (!oldOwnerHasKey) {
			return;
		}
		Map<String, String> attributes = null;
		if (old.exists()) {
			attributes = old.attributes().values();
		}
		boolean deleted = !old.exists();
		ReplicationEntry copy = new ReplicationEntry(old.logVersion(), table, key.partitionKey(), key.sortKey(),
				attributes, deleted, old.recordVersion());
		ReplicaClient newLeader = shardRegistryService.replicaSetFor(key).leader();
		newLeader.storeCopies(List.of(copy));
	}
}
