package com.margosha.node.coordinator.controller;

import static com.margosha.node.data.TestData.SHARD_A;
import static com.margosha.node.data.TestData.SHARD_B;
import static com.margosha.node.data.TestData.USERS;
import static com.margosha.node.data.TestData.unique;
import static com.margosha.node.data.TestData.user;
import static com.margosha.node.data.TestData.userAttributes;
import static com.margosha.node.data.TestData.userKeys;
import static com.margosha.node.data.TestData.usersTable;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.List;

import com.margosha.api.client.CoordinatorClient;
import com.margosha.api.model.PrimaryKey;
import com.margosha.api.model.PullStatus;
import com.margosha.api.model.ReplicaRole;
import com.margosha.node.data.InProcessNode;
import org.junit.jupiter.api.Test;

class MigrationTest {

	private static final int RECORD_COUNT = 10_000;
	private static final Duration WAIT = Duration.ofSeconds(60);

	private final String users = unique(USERS);

	@Test
	void addedShardGetsOnlyRecordsItNowOwnsAndEveryRecordReadsCorrectly() {
		// Arrange
		try (InProcessNode coordinator = InProcessNode.shardedCoordinator(0, "--margosha.shard.extra=" + SHARD_B);
				InProcessNode shardA = InProcessNode.shardRegisteringWith(SHARD_A, coordinator.address());
				InProcessNode shardB = InProcessNode.shardRegisteringWith(SHARD_B, coordinator.address())) {
			await().atMost(WAIT).until(() -> shardA.coordinatorRegistration().isRegistered()
					&& shardB.coordinatorRegistration().isRegistered());
			CoordinatorClient client = coordinator.client();
			client.registerTable(usersTable(users));
			List<PrimaryKey> keys = userKeys(RECORD_COUNT);
			keys.forEach(key -> shardA.storage().create(users, key, userAttributes(key)));

			// Act
			client.addShardToRing(SHARD_B);
			await().atMost(WAIT).until(() -> shardB.shardClient().pullStatus().state() == PullStatus.State.DONE);

			// Assert
			List<PrimaryKey> ownedByB = keys.stream()
					.filter(key -> coordinator.shardRegistry().shardIdFor(key).equals(SHARD_B)).toList();
			assertThat(ownedByB).hasSizeBetween(RECORD_COUNT * 40 / 100, RECORD_COUNT * 60 / 100);
			assertThat(shardB.replica().recordCount()).isEqualTo(ownedByB.size());
			assertThat(shardB.shardClient().pullStatus().copied()).isEqualTo(ownedByB.size());
			assertThat(keys).allSatisfy(key -> assertThat(client.readRecord(users, key)).isEqualTo(user(key)));
		}
	}

	@Test
	void shardAddedAgainHoldsNoRecordFromItsLastTimeInRing() {
		// Arrange
		try (InProcessNode coordinator = InProcessNode.shardedCoordinator(0, "--margosha.shard.extra=" + SHARD_B);
				InProcessNode shardA = InProcessNode.shardRegisteringWith(SHARD_A, coordinator.address());
				InProcessNode shardB = InProcessNode.shardRegisteringWith(SHARD_B, coordinator.address())) {
			await().atMost(WAIT).until(() -> shardA.coordinatorRegistration().isRegistered()
					&& shardB.coordinatorRegistration().isRegistered());
			CoordinatorClient client = coordinator.client();
			client.registerTable(usersTable(users));
			client.addShardToRing(SHARD_B);
			await().atMost(WAIT).until(() -> shardB.shardClient().pullStatus().state() == PullStatus.State.DONE);
			userKeys(50).forEach(key -> client.createRecord(users, user(key)));
			long heldInFirstTime = shardB.replica().recordCount();
			client.removeShardFromRing(SHARD_B);
			await().atMost(WAIT).until(() -> coordinator.shardRegistry().replicaCount(SHARD_B, ReplicaRole.LEADER) == 1);

			// Act
			client.addShardToRing(SHARD_B);
			await().atMost(WAIT).until(() -> shardB.shardClient().pullStatus().state() == PullStatus.State.DONE);

			// Assert
			assertThat(heldInFirstTime).isPositive();
			assertThat(shardB.replica().recordCount()).isEqualTo(shardB.shardClient().pullStatus().stored());
		}
	}
}
