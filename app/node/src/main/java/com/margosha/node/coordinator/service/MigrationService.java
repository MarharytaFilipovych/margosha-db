package com.margosha.node.coordinator.service;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import com.margosha.api.client.ShardClient;
import com.margosha.api.model.HashRange;
import com.margosha.api.model.MigrationStatus;
import com.margosha.api.model.PullRequest;
import com.margosha.api.model.PullStatus;
import com.margosha.api.model.ReplicaRole;
import com.margosha.node.common.metrics.ClusterMetrics;
import com.margosha.node.coordinator.replica.ReplicaClient;
import com.margosha.node.coordinator.replica.ReplicaSet;
import com.margosha.ring.MovedRange;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;

/**
 * Moves records when a shard is added or removed. The ring switches at once, and the coordinator only
 * tells each new owner's leader which ranges to pull and from which old owner's leader. The records do not pass
 * through the coordinator. It then checks the pulls at a fixed interval, and when they are all done, ends the
 * migration: from then on requests go only to the new owners, and the old copies are never read again.
 */
@Slf4j
public class MigrationService implements AutoCloseable {

	private final ShardRegistryService shardRegistryService;

	/** Makes a client for a replica's address. */
	private final Function<String, ShardClient> connect;

	private final Duration checkInterval;

	private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(
			Thread.ofPlatform().name("migration-check").daemon().factory());

	/** Written only under this object's lock. Read without the lock by the status endpoint and the metrics. */
	private volatile MigrationStatus status = MigrationStatus.none();

	/** When the last migration completed. Read and written only under this object's lock. */
	private Instant completedAt;

	public MigrationService(@NonNull ShardRegistryService shardRegistryService,
			@NonNull Function<String, ShardClient> connect, @NonNull Duration checkInterval,
			@NonNull MeterRegistry meterRegistry) {
		this.shardRegistryService = shardRegistryService;
		this.connect = connect;
		this.checkInterval = checkInterval;
		ClusterMetrics.registerMigration(meterRegistry, this::status);
		Optional<String> migrating = shardRegistryService.migratingShard();
		if (migrating.isPresent()) {
			status = new MigrationStatus(true, migrating.get(), 0, 0, null);
			checkLater();
		}
	}

	public MigrationStatus status() {
		return status;
	}

	/** Clears the shard's old data, puts it in the ring, and has it pull the records it now owns. */
	public synchronized void addShard(@NonNull String shardId) {
		boolean joins = !shardRegistryService.shards().contains(shardId);
		boolean hasLeader = shardRegistryService.replicaCount(shardId, ReplicaRole.LEADER) > 0;
		if (joins) {
			shardRegistryService.requireNoMigration();
		}
		if (joins && hasLeader) {
			clearData(shardId);
		}
		List<MovedRange> moved = shardRegistryService.addShard(shardId);
		if (!joins) {
			return;
		}
		start(shardId, moved);
	}

	/** Takes the shard out of the ring, and has the shards that now own its records pull them from it. */
	public synchronized void removeShard(@NonNull String shardId) {
		boolean leaves = shardRegistryService.shards().contains(shardId);
		List<MovedRange> moved = shardRegistryService.removeShard(shardId);
		if (!leaves) {
			return;
		}
		start(shardId, moved);
	}

	@Override
	public void close() {
		scheduler.shutdownNow();
	}

	private void start(String shardId, List<MovedRange> moved) {
		if (moved.isEmpty()) {
			finish(shardId, 0);
			return;
		}
		status = new MigrationStatus(true, shardId, 0, 0, completedAt);
		startPulls(moved);
		checkLater();
	}

	/** Tells each new owner's leader to pull, from each old owner's leader, the ranges that moved between them. */
	private void startPulls(List<MovedRange> moved) {
		Map<String, Map<String, List<HashRange>>> rangesByNewAndOldOwner = new TreeMap<>();
		for (MovedRange range : moved) {
			rangesByNewAndOldOwner.computeIfAbsent(range.toShard(), newOwner -> new TreeMap<>())
					.computeIfAbsent(range.fromShard(), oldOwner -> new ArrayList<>())
					.add(new HashRange(range.start(), range.end()));
		}
		rangesByNewAndOldOwner.forEach((newOwner, rangesByOldOwner) -> {
			String newLeader = leaderAddress(newOwner);
			rangesByOldOwner.forEach((oldOwner, ranges) -> {
				String oldLeader = leaderAddress(oldOwner);
				connect.apply(newLeader).startPull(new PullRequest(oldLeader, ranges));
				log.info("Shard {} pulls {} ranges from shard {} at {}", newOwner, ranges.size(), oldOwner, oldLeader);
			});
		});
	}

	private void checkLater() {
		scheduler.schedule(this::check, checkInterval.toMillis(), TimeUnit.MILLISECONDS);
	}

	/**
	 * Looks at the pull of every shard that receives records, and keeps the records copied and left for the status.
	 * When they are all done, the migration ends. A leader that is not pulling (it restarted and lost the job) starts
	 * its copy again from the beginning. Records copied twice are ignored, because a copy that is not newer is not
	 * stored. Leaders' addresses are looked up each time, because after a coordinator restart the replicas register
	 * again.
	 */
	private void check() {
		List<MovedRange> moved = shardRegistryService.movedRanges();
		Optional<String> migrating = shardRegistryService.migratingShard();
		if (moved.isEmpty() || migrating.isEmpty()) {
			return;
		}
		String shardId = migrating.get();
		try {
			Set<String> newOwners = new TreeSet<>();
			moved.forEach(range -> newOwners.add(range.toShard()));
			boolean allDone = true;
			long copied = 0;
			long left = 0;
			for (String newOwner : newOwners) {
				PullStatus pull = connect.apply(leaderAddress(newOwner)).pullStatus();
				copied += pull.copied();
				left += pull.left();
				if (pull.state() == PullStatus.State.DONE) {
					continue;
				}
				allDone = false;
				if (pull.state() == PullStatus.State.IDLE) {
					log.info("Shard {} is not pulling its records; starting the copy again from the beginning", newOwner);
					startPulls(moved.stream().filter(range -> range.toShard().equals(newOwner)).toList());
				}
			}
			if (allDone) {
				finish(shardId, copied);
				log.info("Every moved record is copied ({}); requests now go only to the shards that own them", copied);
				return;
			}
			progress(shardId, copied, left);
		} catch (RuntimeException e) {
			log.warn("Could not check the migration, trying again in {}: {}", checkInterval, e.getMessage());
		}
		checkLater();
	}

	private synchronized void finish(String shardId, long copied) {
		shardRegistryService.endMigration();
		completedAt = Instant.now();
		status = new MigrationStatus(false, shardId, copied, 0, completedAt);
	}

	private synchronized void progress(String shardId, long copied, long left) {
		status = new MigrationStatus(true, shardId, copied, left, completedAt);
	}

	private void clearData(String shardId) {
		ReplicaSet replicaSet = shardRegistryService.replicaSetOf(shardId);
		ReplicaClient leader = replicaSet.leader();
		leader.clearData();
		for (ReplicaClient replica : replicaSet.replicas()) {
			if (replica != leader) {
				replica.clearData();
			}
		}
		log.info("Cleared the data of shard {} before it is added to the ring", shardId);
	}

	private String leaderAddress(String shardId) {
		return shardRegistryService.replicaSetOf(shardId).leader().registration().address();
	}
}
