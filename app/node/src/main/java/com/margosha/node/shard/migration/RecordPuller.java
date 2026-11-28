package com.margosha.node.shard.migration;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

import com.margosha.api.client.ShardClient;
import com.margosha.api.model.CopyResult;
import com.margosha.api.model.HashRange;
import com.margosha.api.model.PullRequest;
import com.margosha.api.model.PullStatus;
import com.margosha.api.model.PullStatus.State;
import com.margosha.api.model.RecordPage;
import com.margosha.api.model.RecordRangesRequest;
import com.margosha.node.common.exception.ValidationException;
import com.margosha.node.common.util.RetryBackoff;
import com.margosha.node.shard.service.RecordCopyService;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;

/**
 * The migration job on the new owner's leader. It runs in the background: it asks the old owner's leader
 * for the records of the moving ranges, one page at a time, stores the copies that are newer, and pauses between pages
 * so the copy doesn't take all shard's time. A page that fails is tried again after a growing pause.
 */
@Slf4j
public class RecordPuller implements AutoCloseable {

	private final RecordCopyService recordCopyService;
	private final Function<String, ShardClient> connect;
	private final int pageSize;
	private final Duration pause;
	private final RetryBackoff backoff;
	private final ExecutorService executor = Executors.newSingleThreadExecutor(
			Thread.ofPlatform().name("migration-pull").daemon().factory());

	private volatile State state = State.IDLE;
	private final AtomicLong copied = new AtomicLong();
	private final AtomicLong stored = new AtomicLong();

	public RecordPuller(@NonNull RecordCopyService recordCopyService, @NonNull Function<String, ShardClient> connect,
						int pageSize, @NonNull Duration pause, @NonNull RetryBackoff backoff) {
		this.recordCopyService = recordCopyService;
		this.connect = connect;
		this.pageSize = pageSize;
		this.pause = pause;
		this.backoff = backoff;
	}

	public synchronized PullStatus start(@NonNull PullRequest request) {
		recordCopyService.requireLeader();
		if (state == State.RUNNING) {
			throw new ValidationException("A pull is already running on this replica");
		}
		copied.set(0);
		stored.set(0);
		state = State.RUNNING;
		ShardClient source = connect.apply(request.sourceUrl());
		executor.execute(() -> pull(source, request.sourceUrl(), request.ranges()));
		return status();
	}

	public synchronized void clearData() {
		if (state == State.RUNNING) {
			throw new ValidationException("A pull is running on this replica, so its data cannot be cleared");
		}
		recordCopyService.clear();
		copied.set(0);
		stored.set(0);
		state = State.IDLE;
	}

	public PullStatus status() {
		return new PullStatus(state, copied.get(), stored.get());
	}

	private void pull(ShardClient source, String sourceUrl, List<HashRange> ranges) {
		log.info("Pulling the records of {} ranges from {}", ranges.size(), sourceUrl);
		long after = 0;
		Duration retry = null;
		while (!Thread.currentThread().isInterrupted()) {
			try {
				RecordPage page = source.listRecords(new RecordRangesRequest(ranges, after, pageSize));
				if (!page.records().isEmpty()) {
					CopyResult result = recordCopyService.store(page.records());
					copied.addAndGet(page.records().size());
					stored.addAndGet(result.stored());
					after = page.records().getLast().logVersion();
				}
				retry = null;
				if (!page.more()) {
					state = State.DONE;
					log.info("Pull from {} done: {} records received, {} stored", sourceUrl, copied.get(), stored.get());
					return;
				}
				if (shouldNotSleep(pause)) {
					return;
				}
			} catch (RuntimeException e) {
				retry = retry == null ? backoff.first() : backoff.after(retry);
				log.warn("A page of the pull from {} failed, trying it again in {}: {}", sourceUrl, retry, e.getMessage());
				if (shouldNotSleep(retry)) {
					return;
				}
			}
		}
	}

	private static boolean shouldNotSleep(Duration duration) {
		try {
			Thread.sleep(duration);
			return false;
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return true;
		}
	}

	@Override
	public void close() {
		executor.shutdownNow();
	}
}
