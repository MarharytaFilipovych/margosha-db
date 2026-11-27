package com.margosha.node.coordinator.ring;

import java.io.IOException;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.Collection;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;

import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;

@Slf4j
public final class RingMembership {

	static final String SHARDS = "shards";
	static final String REMOVED = "removed";

	private final Path file;
	private final Set<String> extraShards;
	private final Set<String> shards = new TreeSet<>();
	private final Set<String> removed = new TreeSet<>();

	private RingMembership(Path file, Collection<String> extraShards) {
		this.file = file;
		this.extraShards = Set.copyOf(extraShards);
	}

	public static RingMembership inMemory(@NonNull Collection<String> extraShards) {
		return new RingMembership(null, extraShards);
	}

	public static RingMembership durable(@NonNull Path file, @NonNull Collection<String> extraShards) {
		RingMembership membership = new RingMembership(file, extraShards);
		membership.load();
		return membership;
	}

	public synchronized Set<String> shards() {
		return Set.copyOf(shards);
	}

	public synchronized boolean joinsWhenRegistered(@NonNull String shardId) {
		return !extraShards.contains(shardId) && !removed.contains(shardId);
	}

	public synchronized void joined(@NonNull String shardId) {
		boolean addedToRing = shards.add(shardId);
		boolean wasRemoved = removed.remove(shardId);
		if (addedToRing || wasRemoved) {
			save();
		}
	}

	public synchronized void left(@NonNull String shardId) {
		boolean wasInRing = shards.remove(shardId);
		boolean markedRemoved = removed.add(shardId);
		if (wasInRing || markedRemoved) {
			save();
		}
	}

	private void load() {
		if (!Files.exists(file)) {
			return;
		}
		Properties properties = new Properties();
		try (Reader in = Files.newBufferedReader(file)) {
			properties.load(in);
		} catch (IOException e) {
			throw new UncheckedIOException("Cannot read " + file, e);
		}
		shards.addAll(split(properties.getProperty(SHARDS, "")));
		removed.addAll(split(properties.getProperty(REMOVED, "")));
		log.info("The ring starts with shards {} saved in {}; removed shards: {}", shards, file, removed);
	}

	private void save() {
		if (file == null) {
			return;
		}
		Properties properties = new Properties();
		properties.setProperty(SHARDS, String.join(",", shards));
		properties.setProperty(REMOVED, String.join(",", removed));
		try {
			Files.createDirectories(file.toAbsolutePath().getParent());
			Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
			try (Writer out = Files.newBufferedWriter(temporary)) {
				properties.store(out, "Shards in the ring and removed shards, written by the coordinator");
			}
			Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
		} catch (IOException e) {
			throw new UncheckedIOException("Cannot save " + file, e);
		}
	}

	private static Set<String> split(String value) {
		Set<String> ids = new TreeSet<>(Arrays.asList(value.split(",")));
		ids.removeIf(String::isBlank);
		return ids;
	}
}
