package com.margosha.node.coordinator.service;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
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

	public static final Duration DEFAULT_REGISTRATION_EXPIRY = Duration.ofSeconds(30);

	private final HashRing ring;
	private final Function<ShardRegistration, ReplicaClient> connect;
	private final Duration skipAfterFailure;
	private final int replicationFactor;
	private final MeterRegistry meterRegistry;
	private final RingMembership membership;
	private final Duration registrationExpiry;

	private final Map<String, ReplicaSet> replicaSets = new ConcurrentHashMap<>();

	/** Replica ID -> when it last registered, in nanoseconds. A running replica registers again every few seconds. */
	private final Map<String, Long> lastRegistered = new ConcurrentHashMap<>();

	/** The ring as it was before the last shard was added or removed, kept while the moving records are copied. */
	private volatile HashRing previousRing;

	public ShardRegistryService(HashRing ring, Function<ShardRegistration, ReplicaClient> connect) {
		this(ring, connect, ReplicaSet.DEFAULT_SKIP_AFTER_FAILURE, Integer.MAX_VALUE);
	}

	public ShardRegistryService(HashRing ring, Function<ShardRegistration, ReplicaClient> connect,
			Duration skipAfterFailure, int replicationFactor) {
		this(ring, connect, skipAfterFailure, replicationFactor, new SimpleMeterRegistry(),
				RingMembership.inMemory(Set.of()));
	}

	public ShardRegistryService(HashRing ring, Function<ShardRegistration, ReplicaClient> connect,
			Duration skipAfterFailure, int replicationFactor, MeterRegistry meterRegistry, RingMembership membership) {
		this(ring, connect, skipAfterFailure, replicationFactor, meterRegistry, membership, DEFAULT_REGISTRATION_EXPIRY);
	}

	public ShardRegistryService(@NonNull HashRing ring, @NonNull Function<ShardRegistration, ReplicaClient> connect,
			@NonNull Duration skipAfterFailure, int replicationFactor, @NonNull MeterRegistry meterRegistry,
			@NonNull RingMembership membership, @NonNull Duration registrationExpiry) {
		this.registrationExpiry = registrationExpiry;
		this.ring = ring;
		this.connect = connect;
		this.skipAfterFailure = skipAfterFailure;
		this.replicationFactor = replicationFactor;
		this.meterRegistry = meterRegistry;
		this.membership = membership;
		membership.shards().forEach(this::joinRing);
		ClusterMetrics.registerCluster(meterRegistry, this);
		if (membership.migratingShard().isPresent()) {
			previousRing = ringOf(membership.previousShards());
			log.info("The migration for shard {} was running before the restart; it goes on",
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
			lastRegistered.put(replica.replicaId(), System.nanoTime());
			log.debug("Replica {} of shard {} at {} is still registered", replica.replicaId(), replica.shardId(),
					replica.address());
			return replica;
		}
		replicaSet.checkCanAdd(replica.replicaId(), replica.role());
		replicaSet.put(connect.apply(replica));
		lastRegistered.put(replica.replicaId(), System.nanoTime());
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
		requireNoMigration();
		HashRing before = ring.copy();
		joinRing(shardId);
		previousRing = before;
		membership.migrationStarted(shardId, before.shards());
		log.info("Shard {} is added to the ring, which now holds {}", shardId, ring.shards());
		return HashRing.movedRanges(before, ring);
	}

	/**
	 * Takes a shard out of the ring and returns the parts of the ring that were its, with their new owner. Its replicas
	 * are kept until its records are copied to their new owners (they are read from while the copy runs), and
	 * forgotten when the migration ends. The last shard cannot be removed.
	 */
	public synchronized List<MovedRange> removeShard(@NonNull String shardId) {
		if (!ring.shards().contains(shardId)) {
			log.info("Shard {} is not in the ring", shardId);
			return List.of();
		}
		if (ring.shards().size() == 1) {
			throw new ValidationException("Shard " + shardId + " is the last shard in the ring, so it cannot be removed");
		}
		requireNoMigration();
		HashRing before = ring.copy();
		ring.removeShard(shardId);
		membership.left(shardId);
		previousRing = before;
		membership.migrationStarted(shardId, before.shards());
		log.info("Shard {} is removed from the ring, which now holds {}; its records move to their new owners",
				shardId, ring.shards());
		return HashRing.movedRanges(before, ring);
	}

	/** Only one migration runs at a time: adding or removing a shard waits until the running one ends. */
	public synchronized void requireNoMigration() {
		if (previousRing != null) {
			throw new ValidationException("A migration for shard " + membership.migratingShard().orElse("?")
					+ " is running; add or remove a shard after it ends");
		}
	}

	public String shardIdFor(PrimaryKey key) {
		return ring.shardFor(RoutingKeys.of(key)).orElseThrow(ShardUnavailableException::noShardRegistered);
	}

	public ReplicaSet replicaSetFor(PrimaryKey key) {
		return replicaSetOf(shardIdFor(key));
	}

	/**
	 * Ends the running migration (the switch-over): the old ring is dropped, so requests go only to the owners on the
	 * current ring. The replicas of a shard that was removed are forgotten now, since its records were copied.
	 */
	public synchronized void endMigration() {
		HashRing previous = previousRing;
		previousRing = null;
		membership.migrationEnded();
		if (previous == null) {
			return;
		}
		for (String shardId : previous.shards()) {
			if (!ring.shards().contains(shardId)) {
				replicaSets.remove(shardId);
				log.info("The records of removed shard {} are copied; its replicas are forgotten", shardId);
			}
		}
	}

	/** The shard being added or removed, while its migration runs. */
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

	public Map<String, Long> registeredReplicas() {
		Map<String, Long> counts = new TreeMap<>();
		replicaSets.forEach((shardId, replicaSet) -> counts.put(shardId,
				replicaSet.replicas().stream().filter(this::stillRegisters).count()));
		return counts;
	}

	private boolean stillRegisters(ReplicaClient replica) {
		Long last = lastRegistered.get(replica.registration().replicaId());
		return last != null && System.nanoTime() - last < registrationExpiry.toNanos();
	}

	public long activeNodes() {
		Map<String, Long> registered = registeredReplicas();
		long replicas = 0;
		for (String shardId : ring.shards()) {
			replicas += registered.getOrDefault(shardId, 0L);
		}
		return 1 + replicas;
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
