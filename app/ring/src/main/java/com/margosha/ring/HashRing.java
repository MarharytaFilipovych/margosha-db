package com.margosha.ring;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import static org.springframework.util.StringUtils.hasText;

public final class HashRing {

    private record Snapshot(NavigableMap<Long, String> positions, Set<String> shards) { }

    private final HashFunction hashFunction;
    private final int virtualNodes;
    private volatile Snapshot snapshot = new Snapshot(Collections.emptyNavigableMap(), Set.of());

    public HashRing(HashFunction hashFunction, int virtualNodes) {
        if (virtualNodes < 1) {
            throw new IllegalArgumentException("virtualNodes must be at least 1, was " + virtualNodes);
        }
        this.hashFunction = Objects.requireNonNull(hashFunction, "hashFunction");
        this.virtualNodes = virtualNodes;
    }

    public HashRing copy() {
        HashRing copy = new HashRing(hashFunction, virtualNodes);
        copy.snapshot = snapshot;
        return copy;
    }

    public synchronized boolean addShard(String shardId) {
        checkShardId(shardId);
        Set<String> current = snapshot.shards();
        if (current.contains(shardId)) {
            return false;
        }
        TreeSet<String> shards = new TreeSet<>(current);
        shards.add(shardId);
        snapshot = build(shards);
        return true;
    }

    public synchronized boolean removeShard(String shardId) {
        checkShardId(shardId);
        Set<String> current = snapshot.shards();
        if (!current.contains(shardId)) {
            return false;
        }
        TreeSet<String> shards = new TreeSet<>(current);
        shards.remove(shardId);
        snapshot = build(shards);
        return true;
    }

    public Optional<String> shardFor(String routingKey) {
        Objects.requireNonNull(routingKey, "routingKey");
        NavigableMap<Long, String> positions = snapshot.positions();
        if (positions.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(ownerOf(positions, hashFunction.hash(routingKey)));
    }

    public long hash(String routingKey) {
        Objects.requireNonNull(routingKey, "routingKey");
        return hashFunction.hash(routingKey);
    }

    public Set<String> shards() {
        return snapshot.shards();
    }

    public int size() {
        return snapshot.positions().size();
    }

    public int virtualNodes() {
        return virtualNodes;
    }

    public static List<MovedRange> movedRanges(HashRing before, HashRing after) {
        NavigableMap<Long, String> from = before.snapshot.positions();
        NavigableMap<Long, String> to = after.snapshot.positions();
        if (from.isEmpty() || to.isEmpty()) {
            return List.of();
        }
        TreeSet<Long> boundaries = new TreeSet<>(from.keySet());
        boundaries.addAll(to.keySet());
        List<Long> points = new ArrayList<>(boundaries);
        List<MovedRange> moved = new ArrayList<>();
        for (int i = 0; i < points.size(); i++) {
            long start = points.get(i);
            long end = points.get((i + 1) % points.size());
            String oldOwner = ownerOf(from, start);
            String newOwner = ownerOf(to, start);
            if (oldOwner.equals(newOwner)) {
                continue;
            }
            MovedRange last = moved.isEmpty() ? null : moved.getLast();
            if (last != null && last.end() == start && last.fromShard().equals(oldOwner)
                    && last.toShard().equals(newOwner)) {
                moved.set(moved.size() - 1, new MovedRange(last.start(), end, oldOwner, newOwner));
            } else {
                moved.add(new MovedRange(start, end, oldOwner, newOwner));
            }
        }
        return List.copyOf(moved);
    }

    private static String ownerOf(NavigableMap<Long, String> positions, long hash) {
        Map.Entry<Long, String> owner = positions.higherEntry(hash);
        return (owner != null ? owner : positions.firstEntry()).getValue();
    }

    private Snapshot build(Set<String> shards) {
        TreeMap<Long, String> positions = new TreeMap<>();
        for (String shardId : shards) {
            for (int i = 0; i < virtualNodes; i++) {
                // On a (very unlikely) collision the smaller shard ID wins, so the result does not depend on add order.
                positions.merge(hashFunction.hash(shardId + "#" + i), shardId,
                        (a, b) -> a.compareTo(b) <= 0 ? a : b);
            }
        }
        return new Snapshot(Collections.unmodifiableNavigableMap(positions),
                Collections.unmodifiableSet(new TreeSet<>(shards)));
    }

    private static void checkShardId(String shardId) {
        if (!hasText(shardId)) {
            throw new IllegalArgumentException("shardId must be set");
        }
    }
}
