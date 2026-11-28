package com.margosha.node.coordinator.ring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.ssm.SsmAsyncClient;
import software.amazon.awssdk.services.ssm.model.GetParameterRequest;
import software.amazon.awssdk.services.ssm.model.GetParameterResponse;
import software.amazon.awssdk.services.ssm.model.Parameter;
import software.amazon.awssdk.services.ssm.model.ParameterNotFoundException;

class ExtraShardsReaderTest {

	private static final String PARAMETER = "/margosha/extra-shards";

	private final SsmAsyncClient ssm = mock(SsmAsyncClient.class);
	private final ExtraShardsReader reader = new ExtraShardsReader(ssm);

	@Test
	void extraShardsAreTheShardIdsInTheParameter() {
		// Arrange
		GetParameterResponse response = GetParameterResponse.builder()
				.parameter(Parameter.builder().name(PARAMETER).value("shard-b, shard-c").build())
				.build();
		when(ssm.getParameter(any(GetParameterRequest.class))).thenReturn(CompletableFuture.completedFuture(response));

		// Act
		List<String> extra = reader.read(PARAMETER, List.of());

		// Assert
		assertThat(extra).containsExactly("shard-b", "shard-c");
	}

	@Test
	void parameterThatCannotBeReadKeepsConfiguredExtraShards() {
		// Arrange
		when(ssm.getParameter(any(GetParameterRequest.class))).thenReturn(CompletableFuture.failedFuture(
				ParameterNotFoundException.builder().message("Parameter not found").build()));

		// Act
		List<String> extra = reader.read(PARAMETER, List.of("shard-b"));

		// Assert
		assertThat(extra).containsExactly("shard-b");
	}
}
