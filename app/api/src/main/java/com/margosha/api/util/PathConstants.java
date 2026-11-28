package com.margosha.api.util;

public final class PathConstants {

    public static final String TABLES = "/tables";
    public static final String SHARDS = "/shards";
    public static final String RING = "/ring";
    public static final String RING_SHARD = RING + "/shards/{shardId}";
    public static final String RECORDS = TABLES + "/{tableName}/records";
    public static final String RECORD = RECORDS + "/{partitionKey}";
    public static final String EXISTS = RECORD + "/exists";

    public static final String REPLICATION = "/replication";
    public static final String REPLICATION_LOG = REPLICATION + "/log";
    public static final String REPLICATION_STATUS = REPLICATION + "/status";
    public static final String METRICS = "/metrics";

    public static final String MIGRATION = "/migration";
    public static final String MIGRATION_RECORDS = MIGRATION + "/records";
    public static final String MIGRATION_COPIES = MIGRATION + "/copies";
    public static final String MIGRATION_PULL = MIGRATION + "/pull";
    public static final String MIGRATION_CLEAR = MIGRATION + "/clear";

    public static final String HEALTH = "/actuator/health";
    public static final String INFO = "/actuator/info";

    private PathConstants() { }
}
