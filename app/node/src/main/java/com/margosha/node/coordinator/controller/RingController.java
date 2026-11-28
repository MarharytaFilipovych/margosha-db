package com.margosha.node.coordinator.controller;

import static com.margosha.api.util.PathConstants.MIGRATION;
import static com.margosha.api.util.PathConstants.RING;
import static com.margosha.api.util.PathConstants.RING_SHARD;

import java.util.List;

import com.margosha.api.model.MigrationStatus;
import com.margosha.api.model.RingStatus;
import com.margosha.node.coordinator.service.MigrationService;
import com.margosha.node.coordinator.service.ShardRegistryService;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("coordinator")
@ConditionalOnProperty(name = "margosha.mode", havingValue = "SHARDED")
@RequiredArgsConstructor
public class RingController {

	private final MigrationService migrationService;
	private final ShardRegistryService shardRegistryService;

	@GetMapping(RING)
	public RingStatus ringStatus() {
		List<String> shards = shardRegistryService.shards().stream().sorted().toList();
		return new RingStatus(shards, shardRegistryService.registeredReplicas());
	}

	@PutMapping(RING_SHARD)
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void addShard(@PathVariable String shardId) {
		migrationService.addShard(shardId);
	}

	@DeleteMapping(RING_SHARD)
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void removeShard(@PathVariable String shardId) {
		migrationService.removeShard(shardId);
	}

	@GetMapping(MIGRATION)
	public MigrationStatus migrationStatus() {
		return migrationService.status();
	}
}
