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
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;

import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;

@Slf4j
public final class RingMembership {

	static final String SHARDS = "shards";
	static final String REMOVED = "removed";
	static final String MIGRATING = "migrating";
	static final String PREVIOUS = "previous";

	private final Path file;
	private final Set<String> extraShards;
	private final Set<String> shards = new TreeSet<>();
	private final Set<String> removed = new TreeSet<>();
	/** The shard whose records are being copied to it, or null when no migration runs. */
	private String migrating;
	/** The shards in the ring before the migrating shard was added. */
	private final Set<String> previous = new TreeSet<>();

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

	public synchronized void migrationStarted(@NonNull String shardId, @NonNull Collection<String> previousShards) {
		migrating = shardId;
		previous.clear();
		previous.addAll(previousShards);
		save();
	}

	public synchronized void migrationEnded() {
		if (migrating == null) {
			return;
		}
		migrating = null;
		previous.clear();
		save();
	}

	/** The shard whose records are being copied to it, when a migration runs. */
	public synchronized Optional<String> migratingShard() {
		return Optional.ofNullable(migrating);
	}

	/** The shards the ring held before the running migration started; empty when none runs. */
	public synchronized Set<String> previousShards() {
		return Set.copyOf(previous);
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
		String migratingShard = properties.getProperty(MIGRATING, "").trim();
		if (!migratingShard.isEmpty()) {
			migrating = migratingShard;
			previous.addAll(split(properties.getProperty(PREVIOUS, "")));
		}
		log.info("The ring starts with shards {} saved in {}; removed shards: {}; migration to: {}", shards, file,
				removed, migrating == null ? "none" : migrating + " from " + previous);
	}

	private void save() {
		if (file == null) {
			return;
		}
		Properties properties = new Properties();
		properties.setProperty(SHARDS, String.join(",", shards));
		properties.setProperty(REMOVED, String.join(",", removed));
		properties.setProperty(MIGRATING, migrating == null ? "" : migrating);
		properties.setProperty(PREVIOUS, String.join(",", previous));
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
