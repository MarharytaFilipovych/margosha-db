package com.margosha.node.coordinator.service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import com.margosha.api.client.ShardClient;
import com.margosha.api.model.HashRange;
import com.margosha.api.model.PullRequest;
import com.margosha.api.model.PullStatus;
import com.margosha.api.model.ReplicaRole;
import com.margosha.node.coordinator.replica.ReplicaClient;
import com.margosha.node.coordinator.replica.ReplicaSet;
import com.margosha.ring.MovedRange;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;

/**
 * Starts the migration when a shard is added. The ring switches at once, and the coordinator only tells
 * the new owner's leader which ranges to pull and from which old owner's leader. The records do not pass through the
 * coordinator. It then checks the pull at a fixed interval, and when it is done, ends the migration: from then on
 * requests go only to the new owner, and the old copies are never read again (the switch-over).
 */
@Slf4j
public class MigrationService implements AutoCloseable {

	private final ShardRegistryService shardRegistryService;

	/** Makes a client for a replica's address. */
	private final Function<String, ShardClient> connect;

	private final Duration checkInterval;

	private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(
			Thread.ofPlatform().name("migration-check").daemon().factory());

	public MigrationService(@NonNull ShardRegistryService shardRegistryService,
			@NonNull Function<String, ShardClient> connect, @NonNull Duration checkInterval) {
		this.shardRegistryService = shardRegistryService;
		this.connect = connect;
		this.checkInterval = checkInterval;
		shardRegistryService.migratingShard().ifPresent(this::checkLater);
	}

	public void addShard(@NonNull String shardId) {
		boolean joins = !shardRegistryService.shards().contains(shardId);
		boolean hasLeader = shardRegistryService.replicaCount(shardId, ReplicaRole.LEADER) > 0;
		if (joins && hasLeader) {
			clearData(shardId);
		}
		List<MovedRange> moved = shardRegistryService.addShard(shardId);
		if (!joins) {
			return;
		}
		if (moved.isEmpty()) {
			shardRegistryService.endMigration();
			return;
		}
		startPulls(shardId, moved);
		checkLater(shardId);
	}

	@Override
	public void close() {
		scheduler.shutdownNow();
	}

	/** Tells the new owner's leader to pull, from each old owner's leader, the ranges that moved from it. */
	private void startPulls(String shardId, List<MovedRange> moved) {
		Map<String, List<HashRange>> rangesByOldOwner = new TreeMap<>();
		moved.forEach(range -> rangesByOldOwner.computeIfAbsent(range.fromShard(), owner -> new ArrayList<>())
				.add(new HashRange(range.start(), range.end())));
		String newLeader = leaderAddress(shardId);
		rangesByOldOwner.forEach((oldOwner, ranges) -> {
			String oldLeader = leaderAddress(oldOwner);
			connect.apply(newLeader).startPull(new PullRequest(oldLeader, ranges));
			log.info("Shard {} pulls {} ranges from shard {} at {}", shardId, ranges.size(), oldOwner, oldLeader);
		});
	}

	private void checkLater(String shardId) {
		scheduler.schedule(() -> check(shardId), checkInterval.toMillis(), TimeUnit.MILLISECONDS);
	}

	private void check(String shardId) {
		try {
			PullStatus.State state = connect.apply(leaderAddress(shardId)).pullStatus().state();
			if (state == PullStatus.State.DONE) {
				shardRegistryService.endMigration();
				log.info("The records of shard {} are copied; requests now go only to their new owner", shardId);
				return;
			}
			if (state == PullStatus.State.IDLE) {
				log.info("Shard {} is not pulling its records; starting the copy again from the beginning", shardId);
				startPulls(shardId, shardRegistryService.movedRanges());
			}
		} catch (RuntimeException e) {
			log.warn("Could not check the migration to shard {}, trying again in {}: {}", shardId, checkInterval,
					e.getMessage());
		}
		checkLater(shardId);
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
