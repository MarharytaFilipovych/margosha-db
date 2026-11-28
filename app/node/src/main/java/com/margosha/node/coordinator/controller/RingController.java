package com.margosha.node.coordinator.controller;

import static com.margosha.api.util.PathConstants.RING_SHARD;

import com.margosha.node.coordinator.service.MigrationService;
import com.margosha.node.coordinator.service.ShardRegistryService;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("coordinator")
@ConditionalOnProperty(name = "margosha.mode", havingValue = "SHARDED")
@RequiredArgsConstructor
public class RingController {

	private final ShardRegistryService shardRegistryService;
	private final MigrationService migrationService;

	@PutMapping(RING_SHARD)
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void addShard(@PathVariable String shardId) {
		migrationService.addShard(shardId);
	}

	@DeleteMapping(RING_SHARD)
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void removeShard(@PathVariable String shardId) {
		shardRegistryService.removeShard(shardId);
	}
}
