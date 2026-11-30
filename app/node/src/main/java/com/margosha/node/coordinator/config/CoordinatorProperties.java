package com.margosha.node.coordinator.config;

import java.time.Duration;
import java.util.List;

import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "margosha")
public record CoordinatorProperties(Shard shard, Metrics metrics, Migration migration) {

	public record Shard(Duration timeout, Duration readHedgeDelay, Duration skipAfterFailure, Duration registrationExpiry,
			@DefaultValue List<String> extra, @Nullable String region, @Nullable String extraParameter) { }

	public record Metrics(Duration relayInterval, Duration expectedReplicaGrace) { }

	public record Migration(Duration checkInterval) { }
}
