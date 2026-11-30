package com.margosha.api.client;

import static com.margosha.api.util.ApiCallsUtil.uri;
import static com.margosha.api.util.PathConstants.EXISTS;
import static com.margosha.api.util.PathConstants.METRICS;
import static com.margosha.api.util.PathConstants.MIGRATION_CLEAR;
import static com.margosha.api.util.PathConstants.MIGRATION_COPIES;
import static com.margosha.api.util.PathConstants.MIGRATION_PULL;
import static com.margosha.api.util.PathConstants.MIGRATION_RECORDS;
import static com.margosha.api.util.PathConstants.RECORD;
import static com.margosha.api.util.PathConstants.REPLICATION_LOG;
import static com.margosha.api.util.PathConstants.REPLICATION_STATUS;

import java.util.List;
import java.util.Set;

import org.springframework.http.HttpMethod;
import org.springframework.web.client.RestClient;

import com.margosha.api.model.Attributes;
import com.margosha.api.model.CopyResult;
import com.margosha.api.model.PullRequest;
import com.margosha.api.model.PullStatus;
import com.margosha.api.model.RecordPage;
import com.margosha.api.model.RecordRangesRequest;
import com.margosha.api.model.ReplicationEntry;
import com.margosha.api.model.PrimaryKey;
import com.margosha.api.model.ReplicaExists;
import com.margosha.api.model.ReplicaMetrics;
import com.margosha.api.model.ReplicaRecord;
import com.margosha.api.model.ReplicaStatus;
import com.margosha.api.model.ReplicationBatch;
import com.margosha.api.util.ApiCallsUtil;

public class ShardClient {

    private final ApiCallsUtil calls;

    public ShardClient(RestClient.Builder builder, String baseUrl) {
        this.calls = new ApiCallsUtil(builder, baseUrl);
    }

    public Attributes createRecord(String tableName, PrimaryKey key, Attributes attributes) {
        return calls.call(HttpMethod.POST, uri(RECORD, tableName, key), attributes, Attributes.class);
    }

    public ReplicaRecord readVersioned(String tableName, PrimaryKey key) {
        return calls.call(HttpMethod.GET, uri(RECORD, tableName, key), null, ReplicaRecord.class);
    }

    public Attributes readRecord(String tableName, PrimaryKey key) {
        return readVersioned(tableName, key).attributes();
    }

    public ReplicaExists existsVersioned(String tableName, PrimaryKey key) {
        return calls.call(HttpMethod.GET, uri(EXISTS, tableName, key), null, ReplicaExists.class);
    }

    public boolean recordExists(String tableName, PrimaryKey key) {
        return existsVersioned(tableName, key).exists();
    }

    public Attributes updateRecord(String tableName, PrimaryKey key, Attributes attributes) {
        return calls.call(HttpMethod.PUT, uri(RECORD, tableName, key), attributes, Attributes.class);
    }

    public void deleteRecord(String tableName, PrimaryKey key) {
        calls.call(HttpMethod.DELETE, uri(RECORD, tableName, key), null, Void.class);
    }

    public ReplicationBatch fetchLog(long after, String shardId, String followerId, int maxEntries) {
        return fetchLog(after, shardId, followerId, null, maxEntries);
    }

    public ReplicationBatch fetchLog(long after, String shardId, String followerId, String logId, int maxEntries) {
        return calls.call(HttpMethod.GET, builder -> {
            builder.path(REPLICATION_LOG)
                    .queryParam("after", after)
                    .queryParam("shard", "{shard}")
                    .queryParam("follower", "{follower}")
                    .queryParam("max", maxEntries);
            if (logId == null) {
                return builder.build(shardId, followerId);
            }
            return builder.queryParam("logId", "{logId}").build(shardId, followerId, logId);
        }, null, ReplicationBatch.class);
    }

    public ReplicaStatus status() {
        return calls.call(HttpMethod.GET, uri(REPLICATION_STATUS), null, ReplicaStatus.class);
    }

    public ReplicaMetrics metrics(Set<String> ringShards) {
        return calls.call(HttpMethod.GET, builder -> builder.path(METRICS)
                .queryParam("ring", "{ring}")
                .build(String.join(",", ringShards)), null, ReplicaMetrics.class);
    }

    public RecordPage listRecords(RecordRangesRequest request) {
        return calls.call(HttpMethod.POST, uri(MIGRATION_RECORDS), request, RecordPage.class);
    }

    public CopyResult storeCopies(List<ReplicationEntry> records) {
        return calls.call(HttpMethod.POST, uri(MIGRATION_COPIES), records, CopyResult.class);
    }

    public void startPull(PullRequest request) {
        calls.call(HttpMethod.POST, uri(MIGRATION_PULL), request, Void.class);
    }

    public void clearData() {
        calls.call(HttpMethod.POST, uri(MIGRATION_CLEAR), null, Void.class);
    }

    public PullStatus pullStatus() {
        return calls.call(HttpMethod.GET, uri(MIGRATION_PULL), null, PullStatus.class);
    }
}
