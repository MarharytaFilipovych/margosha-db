package com.margosha.node;

import static com.margosha.api.util.PathConstants.HEALTH;
import static com.margosha.api.util.PathConstants.INFO;
import static com.margosha.node.data.InProcessNode.shard;
import static com.margosha.node.data.InProcessNode.singleModeCoordinator;
import static com.margosha.node.data.TestData.SHARD_A;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import com.margosha.node.data.InProcessNode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.web.client.RestClient;

class ManagementEndpointsTest {

	private static final ParameterizedTypeReference<Map<String, Object>> JSON = new ParameterizedTypeReference<>() { };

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
	@ValueSource(strings = {"/actuator", "/actuator/env", "/actuator/beans", "/actuator/metrics", "/actuator/loggers",
			"/actuator/configprops", "/actuator/threaddump", "/actuator/heapdump", "/actuator/shutdown"})
	void noOtherManagementEndpointAnswers(String path) {
		// Arrange
		try (InProcessNode coordinator = singleModeCoordinator()) {

			// Act
			int status = RestClient.create(coordinator.address()).get().uri(path)
					.exchange((request, response) -> response.getStatusCode().value());

			// Assert
			assertThat(status).isEqualTo(404);
		}
	}

	private static Map<String, Object> get(InProcessNode node, String path) {
		return RestClient.create(node.address()).get().uri(path).retrieve().body(JSON);
	}

	private static String expectedVersion() {
		return System.getProperty("margosha.build.version", "local");
	}
}
