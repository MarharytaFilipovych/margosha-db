package com.margosha.node.coordinator.ring;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletionException;

import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import software.amazon.awssdk.services.ssm.SsmAsyncClient;
import software.amazon.awssdk.services.ssm.model.GetParameterRequest;

@Slf4j
@RequiredArgsConstructor
public class ExtraShardsReader {

	@NonNull
	private final SsmAsyncClient ssm;

	public List<String> read(@NonNull String parameter, @NonNull List<String> otherwise) {
		GetParameterRequest request = GetParameterRequest.builder().name(parameter).build();
		try {
			String value = ssm.getParameter(request).join().parameter().value();
			return Arrays.stream(value.split(",")).map(String::trim).filter(id -> !id.isEmpty()).toList();
		} catch (RuntimeException e) {
			Throwable cause = e;
			if (e instanceof CompletionException && e.getCause() != null) {
				cause = e.getCause();
			}
			log.warn("Could not read the extra shards from SSM parameter {}, so the extra shards are {}: {}",
					parameter, otherwise, cause.getMessage());
			return otherwise;
		}
	}
}
