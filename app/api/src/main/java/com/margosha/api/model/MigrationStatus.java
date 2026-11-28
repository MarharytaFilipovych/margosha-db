package com.margosha.api.model;

import java.time.Instant;

public record MigrationStatus(boolean running, String shardId, long copied,
                              long left, Instant completedAt) {

    public static MigrationStatus none() {
        return new MigrationStatus(false, null,
                0, 0, null);
    }
}
