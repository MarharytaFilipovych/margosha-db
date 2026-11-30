package com.margosha.node.shard.service;

import java.util.List;

import com.margosha.api.model.MetricValue;
import com.margosha.api.model.PrimaryKey;
import com.margosha.api.model.ReplicaMetrics;
import com.margosha.node.common.metrics.ClusterMetrics;
import com.margosha.node.common.metrics.MetricsSnapshot;
import com.margosha.node.shard.replication.model.ReplicaIdentity;
import com.margosha.node.shard.replication.storage.ReplicaStorage;
import com.margosha.ring.HashRing;
import com.margosha.ring.RingSettings;
import com.margosha.ring.RoutingKeys;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;

@RequiredArgsConstructor
public class ReplicaMetricsService {

	@NonNull
	private final MeterRegistry registry;

	@NonNull
	private final ReplicaStorage storage;

	@NonNull
	private final ReplicaIdentity identity;

	public ReplicaMetrics metrics(@NonNull List<String> ringShards) {
		List<MetricValue> values = MetricsSnapshot.of(registry);
		if (ringShards.isEmpty()) {
			return new ReplicaMetrics(values);
		}
		long owned = ownedRecords(ringShards);
		return new ReplicaMetrics(values.stream().map(value -> withOwnedRecords(value, owned)).toList());
	}

	private long ownedRecords(List<String> ringShards) {
		HashRing ring = RingSettings.load().newRing();
		ringShards.forEach(ring::addShard);
		return storage.recordCount(key -> isOwner(ring, key));
	}

	private boolean isOwner(HashRing ring, PrimaryKey key) {
		String owner = ring.shardFor(RoutingKeys.of(key)).orElse(null);
		return identity.shardId().equals(owner);
	}

	private static MetricValue withOwnedRecords(MetricValue value, long owned) {
		if (!value.name().equals(ClusterMetrics.RECORDS)) {
			return value;
		}
		return new MetricValue(value.name(), value.type(), value.tags(), owned, value.unit());
	}
}
