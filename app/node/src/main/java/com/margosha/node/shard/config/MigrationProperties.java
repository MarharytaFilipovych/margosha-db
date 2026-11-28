package com.margosha.node.shard.config;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "margosha.migration")
public record MigrationProperties(int pageSize, Duration pause, Duration timeout) { }
