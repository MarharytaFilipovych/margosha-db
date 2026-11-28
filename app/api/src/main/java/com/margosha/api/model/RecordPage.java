package com.margosha.api.model;

import java.util.List;

public record RecordPage(List<ReplicationEntry> records, boolean more, long left) { }
