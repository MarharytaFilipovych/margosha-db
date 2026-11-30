package com.margosha.node.coordinator.config;

import static org.springframework.util.StringUtils.hasText;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import com.margosha.api.client.ShardClient;
import com.margosha.api.util.RestClientBuilder;
import com.margosha.node.common.config.ReplicationProperties;
import com.margosha.node.coordinator.service.MigrationService;
import com.margosha.node.common.metrics.RequestMetrics;
import com.margosha.node.common.storage.InMemoryRecordStorage;
import com.margosha.node.common.storage.RecordStorage;
import com.margosha.node.coordinator.replica.QuorumReader;
import com.margosha.node.coordinator.service.RecordService;
import com.margosha.node.coordinator.metrics.ReplicaMetricsRelay;
import com.margosha.node.coordinator.ring.ExtraShardsReader;
import com.margosha.node.coordinator.ring.RingMembership;
import com.margosha.node.coordinator.service.ShardRegistryService;
import com.margosha.node.coordinator.service.TableRegistryService;
import com.margosha.node.coordinator.replica.RemoteReplica;
import com.margosha.node.coordinator.storage.ShardRoutingService;
import com.margosha.ring.RingSettings;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ssm.SsmAsyncClient;

@Configuration(proxyBeanMethods = false)
@Profile("coordinator")
@EnableConfigurationProperties(CoordinatorProperties.class)
public class CoordinatorConfig {

	public static final String TABLES_FILE = "tables.log";
	public static final String RING_FILE = "ring.properties";

	@Bean(destroyMethod = "close")
	@ConditionalOnProperty(name = "margosha.mode", havingValue = "SINGLE")
	public TableRegistryService inMemoryTableRegistry() {
		return new TableRegistryService();
	}

	@Bean(destroyMethod = "close")
	@ConditionalOnProperty(name = "margosha.mode", havingValue = "SHARDED")
	public TableRegistryService durableTableRegistry(@Value("${margosha.data-dir}") String dataDirectory) {
		return TableRegistryService.durable(Path.of(dataDirectory, TABLES_FILE));
	}

	@Bean
	@ConditionalOnProperty(name = "margosha.mode", havingValue = "SINGLE")
	public RecordStorage localRecordStorage() {
		return new InMemoryRecordStorage();
	}

	@Bean
	@ConditionalOnProperty(name = "margosha.mode", havingValue = "SHARDED")
	public ShardRegistryService shardRegistryService(CoordinatorProperties coordinatorProperties,
													 ReplicationProperties replicationProperties,
													 MeterRegistry meterRegistry,
													 ObjectProvider<SsmAsyncClient> ssm,
													 @Value("${margosha.data-dir}") String dataDirectory) {
		Duration timeout = coordinatorProperties.shard().timeout();
		List<String> extra = extraShards(coordinatorProperties.shard(), ssm);
		RingMembership membership = RingMembership.durable(Path.of(dataDirectory, RING_FILE), extra);
		return new ShardRegistryService(RingSettings.load().newRing(),
				replica -> RemoteReplica.connect(replica, timeout),
				coordinatorProperties.shard().skipAfterFailure(),
				replicationProperties.factor(), meterRegistry, membership,
				coordinatorProperties.shard().registrationExpiry());
	}

	@Bean(destroyMethod = "close")
	@ConditionalOnProperty(name = "margosha.mode", havingValue = "SHARDED")
	public MigrationService migrationService(ShardRegistryService shardRegistryService,
											 CoordinatorProperties coordinatorProperties,
											 MeterRegistry meterRegistry) {
		Duration timeout = coordinatorProperties.shard().timeout();
		return new MigrationService(shardRegistryService,
				address -> new ShardClient(RestClientBuilder.withTimeout(timeout), address),
				coordinatorProperties.migration().checkInterval(), meterRegistry);
	}

	@Bean(destroyMethod = "close")
	@ConditionalOnProperty(name = "margosha.mode", havingValue = "SHARDED")
	public QuorumReader quorumReader(ReplicationProperties replicationProperties,
									 CoordinatorProperties coordinatorProperties) {
		return new QuorumReader(replicationProperties.readQuorum(), coordinatorProperties.shard().readHedgeDelay());
	}

	@Bean
	@ConditionalOnProperty(name = "margosha.mode", havingValue = "SHARDED")
	public RecordStorage shardRoutingService(ShardRegistryService shardRegistryService,
											 QuorumReader quorumReader,
											 RequestMetrics requestMetrics) {
		return new ShardRoutingService(shardRegistryService, quorumReader, requestMetrics);
	}

	@Bean(destroyMethod = "close")
	@ConditionalOnProperty(name = "margosha.mode", havingValue = "SHARDED")
	public ReplicaMetricsRelay replicaMetricsRelay(ShardRegistryService shardRegistryService,
												   MeterRegistry meterRegistry,
												   CoordinatorProperties coordinatorProperties) {
		CoordinatorProperties.Metrics metrics = coordinatorProperties.metrics();
		return new ReplicaMetricsRelay(shardRegistryService, meterRegistry, metrics.relayInterval(),
				metrics.expectedReplicaGrace());
	}

	@Bean
	public RecordService recordService(TableRegistryService tableRegistryService, RecordStorage recordStorage) {
		return new RecordService(tableRegistryService, recordStorage);
	}

	private static List<String> extraShards(CoordinatorProperties.Shard shard, ObjectProvider<SsmAsyncClient> ssm) {
		if (!hasText(shard.region()) || !hasText(shard.extraParameter())) {
			return shard.extra();
		}
		SsmAsyncClient provided = ssm.getIfAvailable();
		if (provided != null) {
			return new ExtraShardsReader(provided).read(shard.extraParameter(), shard.extra());
		}
		try (SsmAsyncClient client = SsmAsyncClient.builder().region(Region.of(shard.region())).build()) {
			return new ExtraShardsReader(client).read(shard.extraParameter(), shard.extra());
		}
	}
}
