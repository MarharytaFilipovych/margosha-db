package com.margosha.node.coordinator.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;

import com.margosha.api.client.ShardClient;
import com.margosha.api.model.HashRange;
import com.margosha.api.model.PullRequest;
import com.margosha.api.model.ReplicaRole;
import com.margosha.node.coordinator.replica.ReplicaClient;
import com.margosha.node.coordinator.replica.ReplicaSet;
import com.margosha.ring.MovedRange;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Starts the migration when a shard is added. The ring switches at once, and the coordinator only tells
 * the new owner's leader which ranges to pull and from which old owner's leader. The records do not pass through the
 * coordinator.
 */
@Slf4j
@RequiredArgsConstructor
public class MigrationService {

	@NonNull
	private final ShardRegistryService shardRegistryService;

	/** Makes a client for a replica's address. */
	@NonNull
	private final Function<String, ShardClient> connect;

	public void addShard(@NonNull String shardId) {
		boolean joins = !shardRegistryService.shards().contains(shardId);
		boolean hasLeader = shardRegistryService.replicaCount(shardId, ReplicaRole.LEADER) > 0;
		if (joins && hasLeader) {
			clearData(shardId);
		}
		List<MovedRange> moved = shardRegistryService.addShard(shardId);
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
		return shardRegistryService.replicaSet(shardId).orElseThrow().leader().registration().address();
	}
}
