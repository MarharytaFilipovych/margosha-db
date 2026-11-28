package com.margosha.node;

import static com.margosha.api.util.PathConstants.HEALTH;
import static com.margosha.api.util.PathConstants.INFO;
import static com.margosha.node.data.InProcessNode.follower;
import static com.margosha.node.data.InProcessNode.leader;
import static com.margosha.node.data.InProcessNode.shard;
import static com.margosha.node.data.InProcessNode.singleModeCoordinator;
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
import java.util.Map;

import com.margosha.node.data.InProcessNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.web.client.RestClient;

class ManagementEndpointsTest {

	private static final ParameterizedTypeReference<Map<String, Object>> JSON = new ParameterizedTypeReference<>() { };
	private static final Duration CATCH_UP = Duration.ofSeconds(10);

	@TempDir
	Path leaderDir;

	@TempDir
	Path follower2Dir;

	@TempDir
	Path follower3Dir;

	@Test
	void coordinatorHealthIsUpWithNoDetails() {
		// Arrange
		try (InProcessNode coordinator = singleModeCoordinator()) {

			// Act
			Map<String, Object> health = get(coordinator, HEALTH);

			// Assert
			assertThat(health).isEqualTo(Map.of("status", "UP"));
		}
	}

	@Test
	void replicaHealthIsUpWithNoDetails() {
		// Arrange
		try (InProcessNode replica = shard(SHARD_A)) {

			// Act
			Map<String, Object> health = get(replica, HEALTH);

			// Assert
			assertThat(health).isEqualTo(Map.of("status", "UP"));
		}
	}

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
			int whileBehind = statusOf(follower3, HEALTH);
			try (InProcessNode restartedLeader = leader(SHARD_A, leaderDir, leaderPort)) {

				// Assert
				assertThat(whileBehind).isEqualTo(503);
				eventually(CATCH_UP, () -> assertThat(statusOf(follower3, HEALTH)).isEqualTo(200));
			}
		}
	}

	@Test
	void coordinatorInfoShowsTheBuildVersionAndTime() {
		// Arrange
		try (InProcessNode coordinator = singleModeCoordinator()) {

			// Act
			Map<?, ?> build = (Map<?, ?>) get(coordinator, INFO).get("build");

			// Assert
			assertThat(build.get("version")).isEqualTo(expectedVersion());
			assertThat(build.get("time")).isNotNull();
		}
	}

	@Test
	void replicaInfoShowsTheBuildVersion() {
		// Arrange
		try (InProcessNode replica = shard(SHARD_A)) {

			// Act
			Map<?, ?> build = (Map<?, ?>) get(replica, INFO).get("build");

			// Assert
			assertThat(build.get("version")).isEqualTo(expectedVersion());
		}
	}

	@ParameterizedTest
	@ValueSource(strings = {"/actuator", "/actuator/env", "/actuator/beans", "/actuator/metrics", "/actuator/prometheus",
			"/actuator/loggers", "/actuator/configprops", "/actuator/threaddump", "/actuator/heapdump",
			"/actuator/shutdown"})
	void noOtherManagementEndpointAnswers(String path) {
		// Arrange
		try (InProcessNode coordinator = singleModeCoordinator()) {

			// Act
			int status = statusOf(coordinator, path);

			// Assert
			assertThat(status).isEqualTo(404);
		}
	}

	private static Map<String, Object> get(InProcessNode node, String path) {
		return RestClient.create(node.address()).get().uri(path).retrieve().body(JSON);
	}

	private static int statusOf(InProcessNode node, String path) {
		return RestClient.create(node.address()).get().uri(path)
				.exchange((request, response) -> response.getStatusCode().value());
	}

	private static String expectedVersion() {
		return System.getProperty("margosha.build.version", "local");
	}
}
