package com.margosha.node.shard.config;

import static com.margosha.api.util.RestClientBuilder.withTimeout;
import static org.springframework.util.StringUtils.hasText;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import com.margosha.api.client.CoordinatorClient;
import com.margosha.api.client.ShardClient;
import com.margosha.node.common.config.ReplicationProperties;
import com.margosha.node.common.metrics.ClusterMetrics;
import com.margosha.node.common.metrics.ReplicationLagMetrics;
import com.margosha.node.common.storage.RecordStorage;
import com.margosha.node.shard.health.FollowerCatchUpHealthIndicator;
import com.margosha.node.shard.migration.RecordPuller;
import com.margosha.node.shard.service.CoordinatorRegistrationService;
import com.margosha.node.common.util.RetryBackoff;
import com.margosha.node.shard.replication.follower.FollowerRecordStorage;
import com.margosha.node.shard.replication.follower.FollowerReplicator;
import com.margosha.node.shard.replication.leader.LeaderRecordStorage;
import com.margosha.node.shard.replication.leader.ReplicationLeader;
import com.margosha.node.shard.replication.model.ReplicaIdentity;
import com.margosha.node.shard.replication.storage.ReplicaStorage;
import com.margosha.node.shard.service.RecordCopyService;
import com.margosha.node.shard.service.ReplicaMetricsService;
import com.margosha.node.shard.service.ReplicaReadService;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

@Configuration(proxyBeanMethods = false)
@Profile("shard")
@EnableConfigurationProperties({ShardProperties.class, ReplicaProperties.class, MigrationProperties.class})
public class ShardConfig {

	private static final Duration FETCH_TIMEOUT_MARGIN = Duration.ofSeconds(5);

	@Bean
	public ReplicaIdentity replicaIdentity(ShardProperties shardProperties, ReplicaProperties replicaProperties) {
		return new ReplicaIdentity(shardProperties.id(), replicaProperties.id(), replicaProperties.role());
	}

	@Bean(destroyMethod = "close")
	public ReplicaStorage replicaStorage(@Value("${margosha.data-dir}") String dataDirectory,
										 ReplicaIdentity replicaIdentity, MeterRegistry registry) {
		ReplicaStorage storage = ReplicaStorage.open(Path.of(dataDirectory), replicaIdentity.replicaId(),
				System::currentTimeMillis);
		ClusterMetrics.registerRecords(registry, storage);
		return storage;
	}

	@Bean
	public ReplicaReadService replicaReadService(ReplicaStorage replicaStorage) {
		return new ReplicaReadService(replicaStorage);
	}

	@Bean
	public ReplicaMetricsService replicaMetricsService(MeterRegistry registry, ReplicaStorage replicaStorage,
			ReplicaIdentity replicaIdentity) {
		return new ReplicaMetricsService(registry, replicaStorage, replicaIdentity);
	}

	@Bean
	public RecordCopyService recordCopyService(ReplicaStorage replicaStorage, ReplicaIdentity replicaIdentity,
			ObjectProvider<ReplicationLeader> leader, ReplicationProperties replicationProperties) {
		return new RecordCopyService(replicaStorage, replicaIdentity, leader.getIfAvailable(),
				replicationProperties.followerConfirmations());
	}

	@Bean(destroyMethod = "close")
	public RecordPuller recordPuller(RecordCopyService recordCopyService, MigrationProperties migrationProperties,
			ReplicationProperties replicationProperties) {
		return new RecordPuller(recordCopyService, sourceUrl -> new ShardClient(withTimeout(migrationProperties.timeout()), sourceUrl),
				migrationProperties.pageSize(), migrationProperties.pause(),
				new RetryBackoff(replicationProperties.retryInterval(), replicationProperties.retryMaxInterval()));
	}

	@Bean
	@ConditionalOnProperty(name = "margosha.replica.role", havingValue = "leader")
	public ReplicationLeader replicationLeader(ReplicaStorage replicaStorage, ReplicaIdentity replicaIdentity,
			ReplicationProperties replicationProperties, MeterRegistry meterRegistry) {
		replicaStorage.ensureLogId();
		ReplicationLeader leader = new ReplicationLeader(replicaStorage, replicaIdentity.shardId(), replicaIdentity.replicaId(),
				followerIds(replicaIdentity, replicationProperties.factor()), replicationProperties.followerConfirmations(),
				replicationProperties.ackTimeout(), replicationProperties.longPoll());
		ReplicationLagMetrics.register(meterRegistry, leader);
		return leader;
	}

	static Set<String> followerIds(ReplicaIdentity leader, int factor) {
		return IntStream.rangeClosed(1, factor)
				.mapToObj(number -> leader.shardId() + "-" + number)
				.filter(id -> !id.equals(leader.replicaId()))
				.collect(Collectors.toUnmodifiableSet());
	}

	@Bean
	@ConditionalOnProperty(name = "margosha.replica.role", havingValue = "follower")
	public FollowerReplicator followerReplicator(ReplicaStorage replicaStorage, ReplicaIdentity replicaIdentity,
			ReplicaProperties replicaProperties, ReplicationProperties replicationProperties) {
		if (!hasText(replicaProperties.leaderUrl())) {
			throw new IllegalStateException("A follower needs margosha.replica.leader-url");
		}
		ShardClient leader = new ShardClient(
				withTimeout(replicationProperties.longPoll().plus(FETCH_TIMEOUT_MARGIN)), replicaProperties.leaderUrl());
		return new FollowerReplicator(replicaStorage, leader, replicaIdentity.shardId(), replicaIdentity.replicaId(),
				replicationProperties.fetchMaxEntries(),
				new RetryBackoff(replicationProperties.retryInterval(), replicationProperties.retryMaxInterval()));
	}

	@Bean
	@ConditionalOnProperty(name = "margosha.replica.role", havingValue = "follower")
	public FollowerCatchUpHealthIndicator followerCatchUpHealthIndicator(FollowerReplicator followerReplicator) {
		return new FollowerCatchUpHealthIndicator(followerReplicator);
	}

	@Bean
	public RecordStorage recordStorage(ReplicaIdentity replicaIdentity, ReplicaStorage replicaStorage,
			ReplicationProperties replicationProperties, ObjectProvider<ReplicationLeader> leader) {
		return switch (replicaIdentity.role()) {
			case LEADER -> new LeaderRecordStorage(replicaStorage, leader.getObject(),
					replicationProperties.followerConfirmations());
			case FOLLOWER -> new FollowerRecordStorage(replicaStorage, replicaIdentity);
		};
	}

	@Bean
	@ConditionalOnProperty(name = "margosha.coordinator.url")
	public CoordinatorRegistrationService coordinatorRegistrationService(
			@Value("${margosha.coordinator.url}") String coordinatorUrl,
			ShardProperties shardProperties, ReplicaIdentity replicaIdentity,
			ObjectProvider<FollowerReplicator> follower) {
		CoordinatorClient coordinator = new CoordinatorClient(
				withTimeout(shardProperties.registerTimeout()), coordinatorUrl);
		FollowerReplicator replicator = follower.getIfAvailable();
		return new CoordinatorRegistrationService(coordinator, replicaIdentity,
				hasText(shardProperties.host()) ? shardProperties.host() : localAddress(),
				new RetryBackoff(shardProperties.registerRetryInterval(), shardProperties.registerRetryMaxInterval()),
				shardProperties.registerRefreshInterval(),
				replicator != null ? replicator.caughtUp() : CompletableFuture.completedFuture(null));
	}

	private static String localAddress() {
		try {
			return InetAddress.getLocalHost().getHostAddress();
		} catch (UnknownHostException e) {
			throw new IllegalStateException("Cannot find this shard's address; set margosha.shard.host", e);
		}
	}
}
