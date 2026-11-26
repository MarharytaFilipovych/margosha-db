package com.margosha.node.shard.health;

import com.margosha.node.shard.replication.follower.FollowerReplicator;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;

@RequiredArgsConstructor
public class FollowerCatchUpHealthIndicator implements HealthIndicator {

	@NonNull
	private final FollowerReplicator replicator;

	@Override
	public Health health() {
		return replicator.caughtUp().isDone() ? Health.up().build() : Health.down().build();
	}
}
