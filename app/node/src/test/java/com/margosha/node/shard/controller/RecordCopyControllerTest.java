package com.margosha.node.shard.controller;

import static com.margosha.node.data.InProcessNode.follower;
import static com.margosha.node.data.InProcessNode.leader;
import static com.margosha.node.data.InProcessNode.shard;
import static com.margosha.node.data.TestData.ANN_ATTRIBUTES;
import static com.margosha.node.data.TestData.BOB_ATTRIBUTES;
import static com.margosha.node.data.TestData.SHARD_A;
import static com.margosha.node.data.TestData.USERS;
import static com.margosha.node.data.TestData.USER_42;
import static com.margosha.node.data.TestData.apiError;
import static com.margosha.node.data.TestData.eventually;
import static com.margosha.node.data.TestData.unique;
import static com.margosha.node.data.TestData.userAttributes;
import static com.margosha.node.data.TestData.userKeys;
import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.margosha.api.client.ShardClient;
import com.margosha.api.exception.ApiException;
import com.margosha.api.model.Attributes;
import com.margosha.api.model.CopyResult;
import com.margosha.api.model.ErrorCode;
import com.margosha.api.model.HashRange;
import com.margosha.api.model.Hlc;
import com.margosha.api.model.PrimaryKey;
import com.margosha.api.model.RecordPage;
import com.margosha.api.model.RecordRangesRequest;
import com.margosha.api.model.RecordVersion;
import com.margosha.api.model.ReplicaRecord;
import com.margosha.api.model.ReplicationEntry;
import com.margosha.node.data.InProcessNode;
import com.margosha.ring.HashRing;
import com.margosha.ring.RingSettings;
import com.margosha.ring.RoutingKeys;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RecordCopyControllerTest {

	private static final List<HashRange> WHOLE_RING = List.of(new HashRange(0, 0));
	private static final Duration CATCH_UP = Duration.ofSeconds(10);

	private final String users = unique(USERS);

	@TempDir
	Path leaderDir;

	@TempDir
	Path followerDir;

	@Test
	void recordsAreListedInPagesInOrderTheyWereWritten() {
		// Arrange
		try (InProcessNode node = shard(SHARD_A)) {
			ShardClient client = node.shardClient();
			List<PrimaryKey> keys = userKeys(25);
			keys.forEach(key -> client.createRecord(users, key, userAttributes(key)));

			// Act
			List<RecordPage> pages = new ArrayList<>();
			long after = 0;
			do {
				RecordPage page = client.listRecords(new RecordRangesRequest(WHOLE_RING, after, 10));
				pages.add(page);
				after = page.records().getLast().logVersion();
			} while (pages.getLast().more());

			// Assert
			assertThat(pages).extracting(page -> page.records().size()).containsExactly(10, 10, 5);
			assertThat(pages.stream().flatMap(page -> page.records().stream()).map(ReplicationEntry::partitionKey))
					.containsExactlyElementsOf(keys.stream().map(PrimaryKey::partitionKey).toList());
		}
	}

	@Test
	void onlyRecordsWhoseKeyHashesIntoRangesAreListed() {
		// Arrange
		try (InProcessNode node = shard(SHARD_A)) {
			ShardClient client = node.shardClient();
			List<PrimaryKey> keys = userKeys(50);
			keys.forEach(key -> client.createRecord(users, key, userAttributes(key)));
			HashRing hashing = RingSettings.load().newRing();
			HashRange upperHalf = new HashRange(0, Long.MIN_VALUE);

			// Act
			RecordPage page = client.listRecords(new RecordRangesRequest(List.of(upperHalf), 0, 1000));

			// Assert
			assertThat(page.records()).extracting(ReplicationEntry::partitionKey).containsExactlyInAnyOrderElementsOf(
					keys.stream().filter(key -> hashing.hash(RoutingKeys.of(key)) >= 0)
							.map(PrimaryKey::partitionKey).toList());
		}
	}

	@Test
	void deletedRecordIsListedWithItsVersion() {
		// Arrange
		try (InProcessNode node = shard(SHARD_A)) {
			ShardClient client = node.shardClient();
			client.createRecord(users, USER_42, ANN_ATTRIBUTES);
			client.deleteRecord(users, USER_42);

			// Act
			RecordPage page = client.listRecords(new RecordRangesRequest(WHOLE_RING, 0, 1000));

			// Assert
			assertThat(page.records()).singleElement().satisfies(record -> {
				assertThat(record.deleted()).isTrue();
				assertThat(record.recordVersion().vector()).containsEntry(SHARD_A + "-1", 2L);
			});
		}
	}

	@Test
	void newerCopyIsStoredWithItsOwnVersion() {
		// Arrange
		try (InProcessNode node = shard(SHARD_A)) {
			ShardClient client = node.shardClient();
			client.createRecord(users, USER_42, ANN_ATTRIBUTES);
			RecordVersion local = client.readVersioned(users, USER_42).recordVersion();
			RecordVersion newer = local.next("shard-b-1", new Hlc(local.hlc().l() + 1, 0));

			// Act
			CopyResult result = client.storeCopies(List.of(copy(USER_42, BOB_ATTRIBUTES, newer)));

			// Assert
			assertThat(result).isEqualTo(new CopyResult(1, 0));
			ReplicaRecord stored = client.readVersioned(users, USER_42);
			assertThat(stored.attributes()).isEqualTo(BOB_ATTRIBUTES);
			assertThat(stored.recordVersion()).isEqualTo(newer);
		}
	}

	@Test
	void olderCopyIsIgnored() {
		// Arrange
		try (InProcessNode node = shard(SHARD_A)) {
			ShardClient client = node.shardClient();
			client.createRecord(users, USER_42, ANN_ATTRIBUTES);
			RecordVersion first = client.readVersioned(users, USER_42).recordVersion();
			client.updateRecord(users, USER_42, BOB_ATTRIBUTES);
			ReplicaRecord before = client.readVersioned(users, USER_42);

			// Act
			CopyResult result = client.storeCopies(List.of(copy(USER_42, ANN_ATTRIBUTES, first)));

			// Assert
			assertThat(result).isEqualTo(new CopyResult(0, 1));
			assertThat(client.readVersioned(users, USER_42)).isEqualTo(before);
		}
	}

	@Test
	void storedCopyReachesTheFollowers() {
		// Arrange
		try (InProcessNode leader = leader(SHARD_A, leaderDir);
				InProcessNode follower = follower(SHARD_A, SHARD_A + "-2", followerDir, leader)) {
			RecordVersion version = RecordVersion.first("shard-b-1", new Hlc(1_000, 0));

			// Act
			CopyResult result = leader.shardClient().storeCopies(List.of(copy(USER_42, ANN_ATTRIBUTES, version)));

			// Assert
			assertThat(result).isEqualTo(new CopyResult(1, 0));
			eventually(CATCH_UP, () -> assertThat(follower.replica().readVersioned(users, USER_42))
					.hasValueSatisfying(record -> {
						assertThat(record.attributes()).isEqualTo(ANN_ATTRIBUTES);
						assertThat(record.recordVersion()).isEqualTo(version);
					}));
		}
	}

	@Test
	void followerRefusesCopies() {
		// Arrange
		try (InProcessNode leader = leader(SHARD_A, leaderDir);
				InProcessNode follower = follower(SHARD_A, SHARD_A + "-2", followerDir, leader)) {
			RecordVersion version = RecordVersion.first("shard-b-1", new Hlc(1_000, 0));

			// Act
			ApiException error = apiError(() -> follower.shardClient()
					.storeCopies(List.of(copy(USER_42, ANN_ATTRIBUTES, version))));

			// Assert
			assertThat(error.code()).isEqualTo(ErrorCode.NOT_LEADER);
			assertThat(follower.replica().readVersioned(users, USER_42)).isEmpty();
		}
	}

	@Test
	void clearedLeaderAndFollowerStartAgainFromEmptyLog() {
		// Arrange
		try (InProcessNode leader = leader(SHARD_A, leaderDir);
				InProcessNode follower = follower(SHARD_A, SHARD_A + "-2", followerDir, leader)) {
			userKeys(5).forEach(key -> leader.shardClient().createRecord(users, key, userAttributes(key)));
			eventually(CATCH_UP, () -> assertThat(follower.replica().lastVersion()).isEqualTo(5));
			leader.shardClient().clearData();
			follower.shardClient().clearData();

			// Act
			leader.shardClient().createRecord(users, USER_42, ANN_ATTRIBUTES);

			// Assert
			assertThat(leader.replica().recordCount()).isEqualTo(1);
			eventually(CATCH_UP, () -> {
				assertThat(follower.replica().recordCount()).isEqualTo(1);
				assertThat(follower.replica().entriesAfter(0, 10)).isEqualTo(leader.replica().entriesAfter(0, 10));
				assertThat(follower.replica().logId()).isEqualTo(leader.replica().logId());
			});
		}
	}

	private ReplicationEntry copy(PrimaryKey key, Attributes attributes, RecordVersion version) {
		Map<String, String> values = attributes.values();
		return new ReplicationEntry(1, users, key.partitionKey(), key.sortKey(), values, false, version);
	}
}
