package com.margosha.node.coordinator.ring;

import static com.margosha.node.data.TestData.SHARD_A;
import static com.margosha.node.data.TestData.SHARD_B;
import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RingMembershipTest {

	@TempDir
	Path dataDir;

	@Test
	void shardsInRingAndRemovedShardsAreKeptAfterRestart() {
		// Arrange
		Path file = dataDir.resolve("ring.properties");
		RingMembership before = RingMembership.durable(file, Set.of(SHARD_B));
		before.joined(SHARD_A);
		before.joined(SHARD_B);
		before.left(SHARD_B);

		// Act
		RingMembership after = RingMembership.durable(file, Set.of());

		// Assert
		assertThat(after.shards()).containsExactly(SHARD_A);
		assertThat(after.joinsWhenRegistered(SHARD_A)).isTrue();
		assertThat(after.joinsWhenRegistered(SHARD_B)).isFalse();
	}

	@Test
	void runningMigrationIsKeptAfterRestart() {
		// Arrange
		Path file = dataDir.resolve("ring.properties");
		RingMembership before = RingMembership.durable(file, Set.of(SHARD_B));
		before.joined(SHARD_A);
		before.joined(SHARD_B);
		before.migrationStarted(SHARD_B, Set.of(SHARD_A));

		// Act
		RingMembership after = RingMembership.durable(file, Set.of(SHARD_B));

		// Assert
		assertThat(after.migratingShard()).contains(SHARD_B);
		assertThat(after.previousShards()).containsExactly(SHARD_A);
	}

	@Test
	void endedMigrationIsGoneAfterRestart() {
		// Arrange
		Path file = dataDir.resolve("ring.properties");
		RingMembership before = RingMembership.durable(file, Set.of(SHARD_B));
		before.migrationStarted(SHARD_B, Set.of(SHARD_A));
		before.migrationEnded();

		// Act
		RingMembership after = RingMembership.durable(file, Set.of(SHARD_B));

		// Assert
		assertThat(after.migratingShard()).isEmpty();
		assertThat(after.previousShards()).isEmpty();
	}

	@Test
	void addedExtraShardIsStillInRingAfterRestart() {
		// Arrange
		Path file = dataDir.resolve("ring.properties");
		RingMembership before = RingMembership.durable(file, Set.of(SHARD_B));
		before.joined(SHARD_A);
		before.joined(SHARD_B);

		// Act
		RingMembership after = RingMembership.durable(file, Set.of(SHARD_B));

		// Assert
		assertThat(after.shards()).containsExactlyInAnyOrder(SHARD_A, SHARD_B);
	}

	@Test
	void extraShardDoesNotJoinWhenItRegisters() {
		// Arrange
		RingMembership membership = RingMembership.inMemory(Set.of(SHARD_B));

		// Act
		boolean joins = membership.joinsWhenRegistered(SHARD_B);

		// Assert
		assertThat(joins).isFalse();
		assertThat(membership.joinsWhenRegistered(SHARD_A)).isTrue();
	}
}
