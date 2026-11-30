package com.margosha.node.coordinator.replica;

import java.util.List;
import java.util.Set;

import com.margosha.api.model.Attributes;
import com.margosha.api.model.PrimaryKey;
import com.margosha.api.model.ReplicaMetrics;
import com.margosha.api.model.ReplicationEntry;
import com.margosha.api.model.ShardRegistration;
import com.margosha.node.coordinator.model.ReplicaAnswer;

public interface ReplicaClient {

	ShardRegistration registration();

	void create(String table, PrimaryKey key, Attributes attributes);

	void update(String table, PrimaryKey key, Attributes attributes);

	void delete(String table, PrimaryKey key);

	ReplicaAnswer read(String table, PrimaryKey key);

	ReplicaAnswer exists(String table, PrimaryKey key);

	ReplicaMetrics metrics(Set<String> ringShards);

	void storeCopies(List<ReplicationEntry> records);

	void clearData();
}
