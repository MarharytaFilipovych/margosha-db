package com.margosha.node.coordinator.controller;

import static com.margosha.node.data.TestData.SHARD_A;
import static com.margosha.node.data.TestData.SHARD_B;
import static com.margosha.node.data.TestData.USERS;
import static com.margosha.node.data.TestData.apiError;
import static com.margosha.node.data.TestData.unique;
import static com.margosha.node.data.TestData.user;
import static com.margosha.node.data.TestData.userAttributes;
import static com.margosha.node.data.TestData.userKeys;
import static com.margosha.node.data.TestData.usersTable;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import com.margosha.api.client.CoordinatorClient;
import com.margosha.api.exception.ApiException;
import com.margosha.api.model.Attributes;
import com.margosha.api.model.ErrorCode;
import com.margosha.api.model.PrimaryKey;
import com.margosha.api.model.PullStatus;
import com.margosha.api.model.TableRecord;
import com.margosha.node.data.InProcessNode;
import org.junit.jupiter.api.Test;

class RoutingDuringMigrationTest {

	private static final Duration WAIT = Duration.ofSeconds(30);
	private static final Attributes UPDATED = Attributes.of(Map.of("name", "Updated"));
	private static final String[] ONE_RECORD_THEN_A_LONG_PAUSE = {
			"--margosha.migration.page-size=1", "--margosha.migration.pause=10m"};
	private static final String[] ONE_RECORD_AT_A_TIME = {
			"--margosha.migration.page-size=1", "--margosha.migration.pause=100ms"};

	private final String users = unique(USERS);

	@Test
	void readOfKeyNotCopiedYetReturnsRecordFromOldShard() {
		// Arrange
		try (Store store = Store.start(users, ONE_RECORD_THEN_A_LONG_PAUSE)) {
			PrimaryKey notCopied = store.lastMovedKey();

			// Act
			TableRecord read = store.client().readRecord(users, notCopied);

			// Assert
			assertThat(read).isEqualTo(user(notCopied));
			assertThat(store.shardB().replica().readVersioned(users, notCopied)).isEmpty();
		}
	}

	@Test
	void readOfKeyAlreadyCopiedReturnsRecord() {
		// Arrange
		try (Store store = Store.start(users, ONE_RECORD_THEN_A_LONG_PAUSE)) {
			PrimaryKey copied = store.firstMovedKey();

			// Act
			TableRecord read = store.client().readRecord(users, copied);

			// Assert
			assertThat(read).isEqualTo(user(copied));
			assertThat(store.shardB().replica().readVersioned(users, copied)).isPresent();
		}
	}

	@Test
	void updateOfKeyNotCopiedYetSucceeds() {
		// Arrange
		try (Store store = Store.start(users, ONE_RECORD_THEN_A_LONG_PAUSE)) {
			PrimaryKey notCopied = store.lastMovedKey();

			// Act
			store.client().updateRecord(users, notCopied, UPDATED);

			// Assert
			assertThat(store.client().readRecord(users, notCopied).values()).containsEntry("name", "Updated");
		}
	}

	@Test
	void createOfExistingKeyNotCopiedYetFails() {
		// Arrange
		try (Store store = Store.start(users, ONE_RECORD_THEN_A_LONG_PAUSE)) {
			PrimaryKey notCopied = store.lastMovedKey();

			// Act
			ApiException error = apiError(() -> store.client().createRecord(users, user(notCopied)));

			// Assert
			assertThat(error.code()).isEqualTo(ErrorCode.RECORD_ALREADY_EXISTS);
			assertThat(store.client().readRecord(users, notCopied)).isEqualTo(user(notCopied));
		}
	}

	@Test
	void updateDuringCopyIsKeptAfterMigration() {
		// Arrange
		try (Store store = Store.start(users, ONE_RECORD_AT_A_TIME)) {
			PrimaryKey moving = store.lastMovedKey();

			// Act
			store.client().updateRecord(users, moving, UPDATED);
			store.awaitMigrationDone();

			// Assert
			assertThat(store.client().readRecord(users, moving).values()).containsEntry("name", "Updated");
		}
	}

	@Test
	void deleteDuringCopyIsNotFoundAfterMigration() {
		// Arrange
		try (Store store = Store.start(users, ONE_RECORD_AT_A_TIME)) {
			PrimaryKey moving = store.lastMovedKey();

			// Act
			store.client().deleteRecord(users, moving);
			store.awaitMigrationDone();

			// Assert
			ApiException error = apiError(() -> store.client().readRecord(users, moving));
			assertThat(error.code()).isEqualTo(ErrorCode.RECORD_NOT_FOUND);
		}
	}

	private record Store(InProcessNode coordinator, InProcessNode shardA, InProcessNode shardB, List<PrimaryKey> moved)
			implements AutoCloseable {

		static Store start(String users, String... shardBArgs) {
			InProcessNode coordinator = InProcessNode.shardedCoordinator(0, "--margosha.shard.extra=" + SHARD_B);
			InProcessNode shardA = InProcessNode.shardRegisteringWith(SHARD_A, coordinator.address());
			InProcessNode shardB = InProcessNode.shardRegisteringWith(SHARD_B, coordinator.address(), shardBArgs);
			await().atMost(WAIT).until(() -> shardA.coordinatorRegistration().isRegistered()
					&& shardB.coordinatorRegistration().isRegistered());
			coordinator.client().registerTable(usersTable(users));
			List<PrimaryKey> keys = userKeys(20);
			keys.forEach(key -> shardA.storage().create(users, key, userAttributes(key)));
			coordinator.client().addShardToRing(SHARD_B);
			List<PrimaryKey> moved = keys.stream()
					.filter(key -> coordinator.shardRegistry().shardIdFor(key).equals(SHARD_B)).toList();
			await().atMost(WAIT).until(() -> shardB.shardClient().pullStatus().copied() >= 1);
			return new Store(coordinator, shardA, shardB, moved);
		}

		CoordinatorClient client() {
			return coordinator.client();
		}

		PrimaryKey firstMovedKey() {
			return moved.getFirst();
		}

		PrimaryKey lastMovedKey() {
			return moved.getLast();
		}

		void awaitMigrationDone() {
			await().atMost(WAIT).until(() -> shardB.shardClient().pullStatus().state() == PullStatus.State.DONE);
		}

		@Override
		public void close() {
			shardB.close();
			shardA.close();
			coordinator.close();
		}
	}
}
