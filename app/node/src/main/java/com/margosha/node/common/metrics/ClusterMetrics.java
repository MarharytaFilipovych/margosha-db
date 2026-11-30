package com.margosha.node.common.metrics;

import java.util.function.Supplier;

import com.margosha.api.model.MigrationStatus;
import com.margosha.api.model.ReplicaRole;
import com.margosha.node.coordinator.service.ShardRegistryService;
import com.margosha.node.shard.replication.storage.ReplicaStorage;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

public final class ClusterMetrics {

	public static final String REPLICAS = "margosha.cluster.replicas";
	public static final String RECORDS = "margosha.replica.records";
	public static final String UP = "margosha.replica.up";
	public static final String MIGRATION_RUNNING = "margosha.migration.running";
	public static final String MIGRATION_COPIED = "margosha.migration.copied";
	public static final String MIGRATION_LEFT = "margosha.migration.left";

	public static final String ACTIVE_SHARDS = "margosha.cluster.shards";
	public static final String ACTIVE_NODES = "margosha.cluster.nodes";

	private ClusterMetrics() { }

	public static void registerCluster(MeterRegistry registry, ShardRegistryService shardRegistryService) {
		Gauge.builder(ACTIVE_SHARDS, shardRegistryService, s -> s.shards().size())
				.description("Shards in the ring")
				.strongReference(true)
				.register(registry);
		Gauge.builder(ACTIVE_NODES, shardRegistryService, ShardRegistryService::activeNodes)
				.description("The coordinator and the replicas of the shards in the ring that still register")
				.strongReference(true)
				.register(registry);
	}

	public static void registerMigration(MeterRegistry registry, Supplier<MigrationStatus> status) {
		Gauge.builder(MIGRATION_RUNNING, status, s -> runningValue(s.get()))
				.description("1 while records move to a shard that was added or away from one that was removed, 0 otherwise")
				.strongReference(true)
				.register(registry);
		Gauge.builder(MIGRATION_COPIED, status, s -> s.get().copied())
				.description("Records copied so far by the running or last migration")
				.strongReference(true)
				.register(registry);
		Gauge.builder(MIGRATION_LEFT, status, s -> s.get().left())
				.description("Records the running migration still has to copy")
				.strongReference(true)
				.register(registry);
	}

	private static double runningValue(MigrationStatus status) {
		if (status.running()) {
			return 1;
		}
		return 0;
	}

	public static void registerShard(MeterRegistry registry, ShardRegistryService shardRegistryService, String shardId) {
		for (ReplicaRole role : ReplicaRole.values()) {
			Gauge.builder(REPLICAS, shardRegistryService, s -> s.replicaCount(shardId, role))
					.description("Replicas registered with the coordinator")
					.tag("shard", shardId)
					.tag("role", role.argument())
					.strongReference(true)
					.register(registry);
		}
	}

	public static void registerRecords(MeterRegistry registry, ReplicaStorage storage) {
		Gauge.builder(RECORDS, storage, ReplicaStorage::recordCount)
				.description("Records of this replica. The coordinator sends only those its shard owns")
				.strongReference(true)
				.register(registry);
	}
}
