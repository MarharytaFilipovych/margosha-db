package com.margosha.node.coordinator.controller;

import static com.margosha.node.data.TestData.SHARD_A;
import static com.margosha.node.data.TestData.SHARD_B;
import static com.margosha.node.data.TestData.USERS;
import static com.margosha.node.data.TestData.apiError;
import static com.margosha.node.data.TestData.freePort;
import static com.margosha.node.data.TestData.localAddress;
import static com.margosha.node.data.TestData.testDataDir;
import static com.margosha.node.data.TestData.unique;
import static com.margosha.node.data.TestData.user;
import static com.margosha.node.data.TestData.userAttributes;
import static com.margosha.node.data.TestData.userKeys;
import static com.margosha.node.data.TestData.usersTable;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;

import com.margosha.api.client.CoordinatorClient;
import com.margosha.api.exception.ApiException;
import com.margosha.api.model.ErrorCode;
import com.margosha.api.model.MetricValue;
import com.margosha.api.model.MigrationStatus;
import com.margosha.api.model.PrimaryKey;
import com.margosha.api.model.PullStatus;
import com.margosha.api.model.ReplicaRole;
import com.margosha.node.common.metrics.ClusterMetrics;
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
		try (InProcessNode coordinator = InProcessNode.shardedCoordinator(0, "--margosha.shard.extra=" + SHARD_B,
				"--margosha.migration.check-interval=200ms");
				InProcessNode shardA = InProcessNode.shardRegisteringWith(SHARD_A, coordinator.address());
				InProcessNode shardB = InProcessNode.shardRegisteringWith(SHARD_B, coordinator.address())) {
			await().atMost(WAIT).until(() -> shardA.coordinatorRegistration().isRegistered()
					&& shardB.coordinatorRegistration().isRegistered());
			CoordinatorClient client = coordinator.client();
			client.registerTable(usersTable(users));
			client.addShardToRing(SHARD_B);
			await().atMost(WAIT).until(() -> coordinator.shardRegistry().migratingShard().isEmpty());
			userKeys(50).forEach(key -> client.createRecord(users, user(key)));
			long heldInFirstTime = shardB.replica().recordCount();
			client.removeShardFromRing(SHARD_B);
			await().atMost(WAIT).until(() -> coordinator.shardRegistry().migratingShard().isEmpty());
			await().atMost(WAIT).until(() -> coordinator.shardRegistry().replicaCount(SHARD_B, ReplicaRole.LEADER) == 1);

			// Act
			client.addShardToRing(SHARD_B);
			await().atMost(WAIT).until(() -> shardB.shardClient().pullStatus().state() == PullStatus.State.DONE);

			// Assert
			assertThat(heldInFirstTime).isPositive();
			assertThat(shardB.replica().recordCount()).isEqualTo(shardB.shardClient().pullStatus().stored());
		}
	}

	@Test
	void keyDeletedAfterSwitchOverDoesNotComeBackFromOldShard() {
		// Arrange
		try (InProcessNode coordinator = InProcessNode.shardedCoordinator(0, "--margosha.shard.extra=" + SHARD_B,
				"--margosha.migration.check-interval=200ms");
				InProcessNode shardA = InProcessNode.shardRegisteringWith(SHARD_A, coordinator.address());
				InProcessNode shardB = InProcessNode.shardRegisteringWith(SHARD_B, coordinator.address())) {
			List<PrimaryKey> moved = loadAndSwitchOver(coordinator, shardA, shardB, userKeys(20));
			PrimaryKey deleted = moved.getFirst();

			// Act
			coordinator.client().deleteRecord(users, deleted);

			// Assert
			ApiException error = apiError(() -> coordinator.client().readRecord(users, deleted));
			assertThat(error.code()).isEqualTo(ErrorCode.RECORD_NOT_FOUND);
			assertThat(shardA.storage().exists(users, deleted)).isTrue();
		}
	}

	@Test
	void oldCopyIsNeverReadAfterSwitchOver() {
		// Arrange
		try (InProcessNode coordinator = InProcessNode.shardedCoordinator(0, "--margosha.shard.extra=" + SHARD_B,
				"--margosha.migration.check-interval=200ms");
				InProcessNode shardA = InProcessNode.shardRegisteringWith(SHARD_A, coordinator.address());
				InProcessNode shardB = InProcessNode.shardRegisteringWith(SHARD_B, coordinator.address())) {
			List<PrimaryKey> keys = userKeys(40);
			loadAndSwitchOver(coordinator, shardA, shardB, keys.subList(0, 20));
			PrimaryKey onlyOnOldShard = keys.subList(20, 40).stream()
					.filter(key -> coordinator.shardRegistry().shardIdFor(key).equals(SHARD_B)).findFirst().orElseThrow();
			shardA.storage().create(users, onlyOnOldShard, userAttributes(onlyOnOldShard));

			// Act
			ApiException error = apiError(() -> coordinator.client().readRecord(users, onlyOnOldShard));

			// Assert
			assertThat(error.code()).isEqualTo(ErrorCode.RECORD_NOT_FOUND);
		}
	}

	@Test
	void migrationGoesOnAfterCoordinatorRestartsInTheMiddle() {
		// Arrange
		int port = freePort();
		Path coordinatorDir = testDataDir("coordinator");
		String[] coordinatorArgs = {"--margosha.shard.extra=" + SHARD_B, "--margosha.migration.check-interval=200ms"};
		List<PrimaryKey> keys = userKeys(20);
		try (InProcessNode shardA = InProcessNode.shardRegisteringWith(SHARD_A, localAddress(port));
				InProcessNode shardB = InProcessNode.shardRegisteringWith(SHARD_B, localAddress(port),
						"--margosha.migration.page-size=1", "--margosha.migration.pause=300ms")) {
			List<PrimaryKey> moved;
			try (InProcessNode first = InProcessNode.shardedCoordinator(port, coordinatorDir, coordinatorArgs)) {
				await().atMost(WAIT).until(() -> shardA.coordinatorRegistration().isRegistered()
						&& shardB.coordinatorRegistration().isRegistered());
				first.client().registerTable(usersTable(users));
				keys.forEach(key -> shardA.storage().create(users, key, userAttributes(key)));
				first.client().addShardToRing(SHARD_B);
				moved = keys.stream().filter(key -> first.shardRegistry().shardIdFor(key).equals(SHARD_B)).toList();
				await().atMost(WAIT).until(() -> shardB.shardClient().pullStatus().copied() >= 1);
			}

			// Act
			try (InProcessNode restarted = InProcessNode.shardedCoordinator(port, coordinatorDir, coordinatorArgs)) {

				// Assert
				await().atMost(WAIT).until(() -> restarted.shardRegistry().migratingShard().isEmpty());
				assertThat(keys).allSatisfy(key -> assertThat(restarted.client().readRecord(users, key))
						.isEqualTo(user(key)));
				assertThat(shardB.replica().recordCount()).isEqualTo(moved.size());
			}
		}
	}

	@Test
	void removingShardKeepsEveryRecordReadable() {
		// Arrange
		try (InProcessNode coordinator = InProcessNode.shardedCoordinator(0, "--margosha.shard.extra=" + SHARD_B,
				"--margosha.migration.check-interval=200ms");
				InProcessNode shardA = InProcessNode.shardRegisteringWith(SHARD_A, coordinator.address());
				InProcessNode shardB = InProcessNode.shardRegisteringWith(SHARD_B, coordinator.address())) {
			List<PrimaryKey> keys = userKeys(40);
			loadAndSwitchOver(coordinator, shardA, shardB, keys.subList(0, 20));
			keys.subList(20, 40).forEach(key -> coordinator.client().createRecord(users, user(key)));

			// Act
			coordinator.client().removeShardFromRing(SHARD_B);
			await().atMost(WAIT).until(() -> coordinator.shardRegistry().migratingShard().isEmpty());

			// Assert
			assertThat(coordinator.shardRegistry().shards()).containsExactly(SHARD_A);
			assertThat(keys).allSatisfy(key -> assertThat(coordinator.client().readRecord(users, key))
					.isEqualTo(user(key)));
			assertThat(shardA.replica().recordCount()).isEqualTo(keys.size());
		}
	}

	@Test
	void statusDuringMigrationShowsShardAndRecordsCopiedAndLeft() {
		// Arrange
		try (InProcessNode coordinator = InProcessNode.shardedCoordinator(0, "--margosha.shard.extra=" + SHARD_B,
				"--margosha.migration.check-interval=200ms");
				InProcessNode shardA = InProcessNode.shardRegisteringWith(SHARD_A, coordinator.address());
				InProcessNode shardB = InProcessNode.shardRegisteringWith(SHARD_B, coordinator.address(),
						"--margosha.migration.page-size=1", "--margosha.migration.pause=300ms")) {
			await().atMost(WAIT).until(() -> shardA.coordinatorRegistration().isRegistered()
					&& shardB.coordinatorRegistration().isRegistered());
			CoordinatorClient client = coordinator.client();
			client.registerTable(usersTable(users));
			List<PrimaryKey> keys = userKeys(20);
			keys.forEach(key -> shardA.storage().create(users, key, userAttributes(key)));
			client.addShardToRing(SHARD_B);
			long moved = keys.stream().filter(key -> coordinator.shardRegistry().shardIdFor(key).equals(SHARD_B)).count();

			// Act
			MigrationStatus status = await().atMost(WAIT)
					.until(client::migrationStatus, current -> current.copied() >= 1 && current.left() >= 1);

			// Assert
			assertThat(status.running()).isTrue();
			assertThat(status.shardId()).isEqualTo(SHARD_B);
			assertThat(status.copied() + status.left()).isEqualTo(moved);
			assertThat(gauge(coordinator, ClusterMetrics.MIGRATION_RUNNING)).isEqualTo(1.0);
		}
	}

	@Test
	void statusAfterMigrationShowsWhenItCompletedAndNothingLeft() {
		// Arrange
		try (InProcessNode coordinator = InProcessNode.shardedCoordinator(0, "--margosha.shard.extra=" + SHARD_B,
				"--margosha.migration.check-interval=200ms");
				InProcessNode shardA = InProcessNode.shardRegisteringWith(SHARD_A, coordinator.address());
				InProcessNode shardB = InProcessNode.shardRegisteringWith(SHARD_B, coordinator.address())) {
			List<PrimaryKey> moved = loadAndSwitchOver(coordinator, shardA, shardB, userKeys(20));

			// Act
			MigrationStatus status = await().atMost(WAIT)
					.until(coordinator.client()::migrationStatus, current -> !current.running());

			// Assert
			assertThat(status.running()).isFalse();
			assertThat(status.shardId()).isEqualTo(SHARD_B);
			assertThat(status.copied()).isEqualTo(moved.size());
			assertThat(status.left()).isZero();
			assertThat(status.completedAt()).isNotNull();
			assertThat(gauge(coordinator, ClusterMetrics.MIGRATION_RUNNING)).isZero();
			assertThat(gauge(coordinator, ClusterMetrics.MIGRATION_COPIED)).isEqualTo(moved.size());
			assertThat(gauge(coordinator, ClusterMetrics.MIGRATION_LEFT)).isZero();
		}
	}

	@Test
	void afterScaleUpEachShardReportsOnlyRecordsItOwns() {
		// Arrange
		try (InProcessNode coordinator = InProcessNode.shardedCoordinator(0, "--margosha.shard.extra=" + SHARD_B,
				"--margosha.migration.check-interval=200ms", "--margosha.metrics.relay-interval=200ms");
				InProcessNode shardA = InProcessNode.shardRegisteringWith(SHARD_A, coordinator.address());
				InProcessNode shardB = InProcessNode.shardRegisteringWith(SHARD_B, coordinator.address())) {
			List<PrimaryKey> keys = userKeys(1_000);

			// Act
			List<PrimaryKey> moved = loadAndSwitchOver(coordinator, shardA, shardB, keys);

			// Assert
			await().atMost(WAIT).untilAsserted(() -> {
				assertThat(reportedRecords(coordinator, SHARD_A)).isEqualTo(keys.size() - moved.size());
				assertThat(reportedRecords(coordinator, SHARD_B)).isEqualTo(moved.size()).isBetween(400.0, 600.0);
			});
			assertThat(shardA.replica().recordCount()).isEqualTo(keys.size());
		}
	}

	@Test
	void metricsWithoutRingCountEveryRecordTheReplicaHolds() {
		// Arrange
		try (InProcessNode shardA = InProcessNode.shard(SHARD_A)) {
			userKeys(20).forEach(key -> shardA.storage().create(users, key, userAttributes(key)));

			// Act
			List<MetricValue> metrics = shardA.shardClient().metrics(Set.of()).metrics();

			// Assert
			assertThat(metrics).filteredOn(metric -> metric.name().equals(ClusterMetrics.RECORDS))
					.extracting(MetricValue::value).containsExactly(20.0);
		}
	}

	private static double reportedRecords(InProcessNode coordinator, String shardId) {
		return coordinator.meterRegistry().get(ClusterMetrics.RECORDS).tag("shard", shardId).gauge().value();
	}

	private static double gauge(InProcessNode node, String name) {
		return node.meterRegistry().get(name).gauge().value();
	}

	private List<PrimaryKey> loadAndSwitchOver(InProcessNode coordinator, InProcessNode shardA, InProcessNode shardB,
			List<PrimaryKey> keys) {
		await().atMost(WAIT).until(() -> shardA.coordinatorRegistration().isRegistered()
				&& shardB.coordinatorRegistration().isRegistered());
		coordinator.client().registerTable(usersTable(users));
		keys.forEach(key -> shardA.storage().create(users, key, userAttributes(key)));
		coordinator.client().addShardToRing(SHARD_B);
		List<PrimaryKey> moved = keys.stream()
				.filter(key -> coordinator.shardRegistry().shardIdFor(key).equals(SHARD_B)).toList();
		await().atMost(WAIT).until(() -> coordinator.shardRegistry().oldOwnerFor(moved.getFirst()).isEmpty());
		return moved;
	}
}
