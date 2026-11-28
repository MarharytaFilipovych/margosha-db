package com.margosha.node.common.metrics;

import static com.margosha.node.data.TestData.ANN;
import static com.margosha.node.data.TestData.BOB_ATTRIBUTES;
import static com.margosha.node.data.TestData.USERS;
import static com.margosha.node.data.TestData.USER_42;
import static com.margosha.node.data.TestData.unique;
import static com.margosha.node.data.TestData.usersTable;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.List;
import java.util.stream.IntStream;

import com.margosha.api.client.CoordinatorClient;
import com.margosha.node.data.FakeCloudWatch;
import com.margosha.node.data.InProcessNode;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.cloudwatch.model.MetricDatum;

class ScalingMetricsTest {

	private static final String P99 = RequestMetrics.REQUESTS + ".percentile.value";
	private static final String COUNT = RequestMetrics.REQUESTS + ".count";
	private static final Duration WAIT = Duration.ofSeconds(30);

	@Test
	void coordinatorSendsP99AndRequestCountOfEachOperationAtEveryStep() {
		// Arrange
		try (InProcessNode coordinator = InProcessNode.singleModeCoordinator(
				"--margosha.metrics.cloudwatch.region=us-east-1", "--margosha.metrics.cloudwatch.step=1s",
				FakeCloudWatch.SOURCE)) {
			FakeCloudWatch cloudWatch = coordinator.bean(FakeCloudWatch.class);
			CoordinatorClient client = coordinator.client();
			String users = unique(USERS);
			client.registerTable(usersTable(users));
			client.createRecord(users, ANN);

			// Act
			IntStream.range(0, 5).forEach(i -> client.readRecord(users, USER_42));
			IntStream.range(0, 3).forEach(i -> client.updateRecord(users, USER_42, BOB_ATTRIBUTES));

			// Assert
			await().atMost(WAIT).untilAsserted(() -> {
				assertThat(countSent(cloudWatch, Operation.CREATE)).isEqualTo(1);
				assertThat(countSent(cloudWatch, Operation.READ)).isEqualTo(5);
				assertThat(countSent(cloudWatch, Operation.UPDATE)).isEqualTo(3);
				assertThat(countSteps(cloudWatch, Operation.READ)).isGreaterThanOrEqualTo(2);
				assertThat(p99Steps(cloudWatch, Operation.READ)).isGreaterThanOrEqualTo(2);
				assertThat(p99Steps(cloudWatch, Operation.UPDATE)).isGreaterThanOrEqualTo(2);
			});
		}
	}

	private static double countSent(FakeCloudWatch cloudWatch, Operation operation) {
		return sent(cloudWatch, COUNT, operation).stream().mapToDouble(MetricDatum::value).sum();
	}

	private static long countSteps(FakeCloudWatch cloudWatch, Operation operation) {
		return sent(cloudWatch, COUNT, operation).stream().map(MetricDatum::timestamp).distinct().count();
	}

	private static long p99Steps(FakeCloudWatch cloudWatch, Operation operation) {
		return sent(cloudWatch, P99, operation).stream()
				.filter(datum -> FakeCloudWatch.has(datum, "phi", "0.99"))
				.map(MetricDatum::timestamp).distinct().count();
	}

	private static List<MetricDatum> sent(FakeCloudWatch cloudWatch, String name, Operation operation) {
		return cloudWatch.sent().stream()
				.filter(datum -> datum.metricName().equals(name))
				.filter(datum -> FakeCloudWatch.has(datum, "role", "coordinator"))
				.filter(datum -> FakeCloudWatch.has(datum, "operation", operation.tag()))
				.toList();
	}
}
