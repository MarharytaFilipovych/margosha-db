package com.margosha.node.shard.health;

import static com.margosha.api.util.PathConstants.HEALTH;
import static com.margosha.node.data.InProcessNode.follower;
import static com.margosha.node.data.InProcessNode.leader;
import static com.margosha.node.data.TestData.ANN_ATTRIBUTES;
import static com.margosha.node.data.TestData.SHARD_A;
import static com.margosha.node.data.TestData.USERS;
import static com.margosha.node.data.TestData.USER_42;
import static com.margosha.node.data.TestData.eventually;
import static com.margosha.node.data.TestData.freePort;
import static com.margosha.node.data.TestData.localAddress;
import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Duration;

import com.margosha.node.data.InProcessNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.client.RestClient;

class FollowerCatchUpHealthTest {

	private static final Duration CATCH_UP = Duration.ofSeconds(10);

	@TempDir
	Path leaderDir;

	@TempDir
	Path follower2Dir;

	@TempDir
	Path follower3Dir;

	@Test
	void emptyFollowerIsDownUntilItHasCaughtUpWithItsLeader() {
		// Arrange
		int leaderPort = freePort();
		try (InProcessNode leader = leader(SHARD_A, leaderDir, leaderPort);
				InProcessNode follower2 = follower(SHARD_A, SHARD_A + "-2", follower2Dir, leader)) {
			leader.shardClient().createRecord(USERS, USER_42, ANN_ATTRIBUTES);
		}
		try (InProcessNode follower3 = follower(SHARD_A, SHARD_A + "-3", follower3Dir, localAddress(leaderPort))) {

			// Act
			int whileBehind = healthStatus(follower3);
			try (InProcessNode restartedLeader = leader(SHARD_A, leaderDir, leaderPort)) {

				// Assert
				assertThat(whileBehind).isEqualTo(503);
				eventually(CATCH_UP, () -> assertThat(healthStatus(follower3)).isEqualTo(200));
			}
		}
	}

	private static int healthStatus(InProcessNode node) {
		return RestClient.create(node.address()).get().uri(HEALTH)
				.exchange((request, response) -> response.getStatusCode().value());
	}
}
