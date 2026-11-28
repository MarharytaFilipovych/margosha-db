package com.margosha.api.model;

import java.util.List;
import java.util.Map;

public record RingStatus(List<String> shards, Map<String, Long> replicas) { }
