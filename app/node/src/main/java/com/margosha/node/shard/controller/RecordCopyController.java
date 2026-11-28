package com.margosha.node.shard.controller;

import static com.margosha.api.util.PathConstants.MIGRATION_CLEAR;
import static com.margosha.api.util.PathConstants.MIGRATION_COPIES;
import static com.margosha.api.util.PathConstants.MIGRATION_PULL;
import static com.margosha.api.util.PathConstants.MIGRATION_RECORDS;

import java.util.List;

import com.margosha.api.model.CopyResult;
import com.margosha.api.model.PullRequest;
import com.margosha.api.model.PullStatus;
import com.margosha.node.shard.migration.RecordPuller;
import org.springframework.web.bind.annotation.GetMapping;
import com.margosha.api.model.RecordPage;
import com.margosha.api.model.RecordRangesRequest;
import com.margosha.api.model.ReplicationEntry;
import com.margosha.node.shard.service.RecordCopyService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("shard")
@RequiredArgsConstructor
public class RecordCopyController {

	private final RecordCopyService recordCopyService;
	private final RecordPuller recordPuller;

	@PostMapping(MIGRATION_RECORDS)
	public RecordPage listRecords(@Valid @RequestBody RecordRangesRequest request) {
		return recordCopyService.list(request);
	}

	@PostMapping(MIGRATION_COPIES)
	public CopyResult storeCopies(@RequestBody List<ReplicationEntry> records) {
		return recordCopyService.store(records);
	}

	@PostMapping(MIGRATION_PULL)
	public PullStatus startPull(@Valid @RequestBody PullRequest request) {
		return recordPuller.start(request);
	}

	@GetMapping(MIGRATION_PULL)
	public PullStatus pullStatus() {
		return recordPuller.status();
	}

	@PostMapping(MIGRATION_CLEAR)
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void clearData() {
		recordPuller.clearData();
	}
}
