package com.margosha.node.coordinator.service;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

import com.margosha.api.model.PrimaryKey;
import com.margosha.api.model.ReplicaRole;
import com.margosha.api.model.ShardRegistration;
import com.margosha.node.common.exception.ValidationException;
import com.margosha.node.common.metrics.ClusterMetrics;
import com.margosha.node.coordinator.exception.ShardUnavailableException;
import com.margosha.node.coordinator.replica.ReplicaClient;
import com.margosha.node.coordinator.replica.ReplicaSet;
import com.margosha.node.coordinator.ring.RingMembership;
import com.margosha.ring.HashRing;
import com.margosha.ring.MovedRange;
import com.margosha.ring.RoutingKeys;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;

@Slf4j
public class ShardRegistryService {

	private final HashRing ring;
	private final Function<ShardRegistration, ReplicaClient> connect;
	private final Duration skipAfterFailure;
	private final int replicationFactor;
	private final MeterRegistry meterRegistry;
	private final RingMembership membership;

	private final Map<String, ReplicaSet> replicaSets = new ConcurrentHashMap<>();

	/** The ring as it was before the last shard was added, kept while that shard's records are copied; else null. */
	private volatile HashRing previousRing;

	public ShardRegistryService(HashRing ring, Function<ShardRegistration, ReplicaClient> connect) {
		this(ring, connect, ReplicaSet.DEFAULT_SKIP_AFTER_FAILURE, Integer.MAX_VALUE);
	}

	public ShardRegistryService(HashRing ring, Function<ShardRegistration, ReplicaClient> connect,
			Duration skipAfterFailure, int replicationFactor) {
		this(ring, connect, skipAfterFailure, replicationFactor, new SimpleMeterRegistry(),
				RingMembership.inMemory(Set.of()));
	}

	public ShardRegistryService(@NonNull HashRing ring, @NonNull Function<ShardRegistration, ReplicaClient> connect,
			@NonNull Duration skipAfterFailure, int replicationFactor, @NonNull MeterRegistry meterRegistry,
			@NonNull RingMembership membership) {
		this.ring = ring;
		this.connect = connect;
		this.skipAfterFailure = skipAfterFailure;
		this.replicationFactor = replicationFactor;
		this.meterRegistry = meterRegistry;
		this.membership = membership;
		membership.shards().forEach(this::joinRing);
		if (membership.migratingShard().isPresent()) {
			previousRing = ringOf(membership.previousShards());
			log.info("The migration to shard {} was running before the restart; it goes on",
					membership.migratingShard().get());
		}
	}

	/**
	 * Registers a replica. Its shard joins the ring with its first replica, unless it is an extra shard or was
	 * removed: then the replica is registered, but the shard joins only when it is added.
	 */
	public synchronized ShardRegistration register(ShardRegistration replica) {
		ReplicaSet replicaSet = replicaSets.computeIfAbsent(replica.shardId(),
				shardId -> new ReplicaSet(shardId, skipAfterFailure, replicationFactor));
		ReplicaClient known = replicaSet.get(replica.replicaId());
		if (known != null && known.registration().equals(replica)) {
			log.debug("Replica {} of shard {} at {} is still registered", replica.replicaId(), replica.shardId(),
					replica.address());
			return replica;
		}
		replicaSet.checkCanAdd(replica.replicaId(), replica.role());
		replicaSet.put(connect.apply(replica));
		boolean newShard = membership.joinsWhenRegistered(replica.shardId()) && joinRing(replica.shardId());
		log.info("{} replica {} ({}) of shard {} at {}{}", known == null ? "Registered" : "Updated",
				replica.replicaId(), replica.role().argument(), replica.shardId(), replica.address(),
				newShard ? "; the shard joins the ring"
						: ring.shards().contains(replica.shardId()) ? "" : "; the shard stays out of the ring until it is added");
		return replica;
	}

	/**
	 * Puts a registered shard in the ring and returns the parts of the ring that now belong to it, with their old
	 * owner. A shard already in the ring is left as it is, and nothing moves.
	 */
	public synchronized List<MovedRange> addShard(@NonNull String shardId) {
		if (ring.shards().contains(shardId)) {
			log.info("Shard {} is already in the ring", shardId);
			return List.of();
		}
		if (replicaCount(shardId, ReplicaRole.LEADER) == 0) {
			throw new ValidationException("Shard " + shardId + " has no registered leader, so it cannot be added to the ring");
		}
		HashRing before = ring.copy();
		joinRing(shardId);
		previousRing = before;
		membership.migrationStarted(shardId, before.shards());
		log.info("Shard {} is added to the ring, which now holds {}", shardId, ring.shards());
		return HashRing.movedRanges(before, ring);
	}

	public synchronized void removeShard(@NonNull String shardId) {
		if (!ring.shards().contains(shardId)) {
			log.info("Shard {} is not in the ring", shardId);
			return;
		}
		if (ring.shards().size() == 1) {
			throw new ValidationException("Shard " + shardId + " is the last shard in the ring, so it cannot be removed");
		}
		ring.removeShard(shardId);
		replicaSets.remove(shardId);
		membership.left(shardId);
		log.info("Shard {} is removed from the ring, which now holds {}", shardId, ring.shards());
	}

	public String shardIdFor(PrimaryKey key) {
		return ring.shardFor(RoutingKeys.of(key)).orElseThrow(ShardUnavailableException::noShardRegistered);
	}

	public ReplicaSet replicaSetFor(PrimaryKey key) {
		return replicaSetOf(shardIdFor(key));
	}

	public void endMigration() {
		previousRing = null;
		membership.migrationEnded();
	}

	/** The shard whose records are being copied to it, when a migration runs. */
	public Optional<String> migratingShard() {
		return previousRing == null ? Optional.empty() : membership.migratingShard();
	}

	public List<MovedRange> movedRanges() {
		HashRing previous = previousRing;
		if (previous == null) {
			return List.of();
		}
		return HashRing.movedRanges(previous, ring);
	}

	public Optional<String> oldOwnerFor(PrimaryKey key) {
		HashRing previous = previousRing;
		if (previous == null) {
			return Optional.empty();
		}
		String routingKey = RoutingKeys.of(key);
		String oldOwner = previous.shardFor(routingKey).orElse(null);
		String owner = ring.shardFor(routingKey).orElse(null);
		if (oldOwner == null || oldOwner.equals(owner)) {
			return Optional.empty();
		}
		return Optional.of(oldOwner);
	}

	public ReplicaSet replicaSetOf(String shardId) {
		return replicaSet(shardId).orElseThrow(() -> ShardUnavailableException.noReplicas(shardId));
	}

	public Optional<ReplicaSet> replicaSet(String shardId) {
		return Optional.ofNullable(replicaSets.get(shardId));
	}

	public Set<String> shards() {
		return ring.shards();
	}

	public int replicationFactor() {
		return replicationFactor;
	}

	public List<ReplicaClient> replicas() {
		return replicaSets.values().stream().flatMap(set -> set.replicas().stream()).toList();
	}

	public long replicaCount(String shardId, ReplicaRole role) {
		return replicaSet(shardId).map(set -> set.replicas().stream()
				.filter(replica -> replica.registration().role() == role)
				.count()).orElse(0L);
	}

	/** A ring with exactly these shards, built with the same hash function and virtual nodes as the current one. */
	private HashRing ringOf(Set<String> shardIds) {
		HashRing copy = ring.copy();
		for (String shardId : ring.shards()) {
			if (!shardIds.contains(shardId)) {
				copy.removeShard(shardId);
			}
		}
		for (String shardId : shardIds) {
			copy.addShard(shardId);
		}
		return copy;
	}

	private boolean joinRing(String shardId) {
		boolean added = ring.addShard(shardId);
		membership.joined(shardId);
		if (added) {
			ClusterMetrics.registerShard(meterRegistry, this, shardId);
		}
		return added;
	}
}
