package io.configd.client.edge;

import io.configd.distribution.wire.WatchCursor;

import java.util.Objects;
import java.util.Optional;

/**
 * One applied config change: an element of a {@link Subscription}'s reactive stream, or one change inside a
 * {@link WatchEvent}. A {@code PUT} carries the new value; a {@code DELETE} carries none. {@code version} is the
 * {@code toVersion} of the delta the change belongs to (the monotonic applied-mutation sequence), or the snapshot
 * sequence for a change that belongs to a base, so a consumer can correlate a change with the store's version.
 *
 * <p>A change's position is {@code (topologyEpoch, version)}: the topology epoch it was served at and the version
 * within it. Positions compare lexicographically, epoch first: a reshard (a new topology epoch) restarts versions, so
 * a position of a newer epoch is later whatever its version. A change inside a {@link WatchEvent} carries that
 * event's epoch.
 *
 * <p>A {@link Kind#BASE} change appears only on a {@link Subscription}'s stream. It is not a key: its key is the
 * empty string (the root path, the whole subscription) and it carries no value. It closes the run of changes that
 * hand a snapshot to the application, and says that every key of the subscription that exists as of
 * {@code (topologyEpoch, version)} was PUT, at that position, by that run. See {@link Subscription} for the full
 * stream contract and the rule an application whose state outlives the process applies at a base.
 */
public record ConfigChange(String key, Kind kind, byte[] value, long version, long topologyEpoch) {

    public enum Kind {PUT, DELETE, BASE}

    public ConfigChange {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(kind, "kind");
        if (kind == Kind.PUT) {
            Objects.requireNonNull(value, "a PUT change must carry a value");
            value = value.clone();
        } else if (value != null) {
            throw new IllegalArgumentException("a " + kind + " change must not carry a value");
        }
        if (kind == Kind.BASE && !key.isEmpty()) {
            throw new IllegalArgumentException("a BASE change names the whole subscription: its key is empty");
        }
        if (version < 0) {
            throw new IllegalArgumentException("version must be non-negative: " + version);
        }
        if (topologyEpoch <= WatchCursor.EPOCH_UNSET) {
            throw new IllegalArgumentException("topologyEpoch must be in [1, 2^63): " + topologyEpoch);
        }
    }

    /** A change at {@link WatchCursor#INITIAL_TOPOLOGY_EPOCH}. */
    public ConfigChange(String key, Kind kind, byte[] value, long version) {
        this(key, kind, value, version, WatchCursor.INITIAL_TOPOLOGY_EPOCH);
    }

    public static ConfigChange put(String key, byte[] value, long version) {
        return new ConfigChange(key, Kind.PUT, value, version);
    }

    public static ConfigChange put(String key, byte[] value, long version, long topologyEpoch) {
        return new ConfigChange(key, Kind.PUT, value, version, topologyEpoch);
    }

    public static ConfigChange delete(String key, long version) {
        return new ConfigChange(key, Kind.DELETE, null, version);
    }

    public static ConfigChange delete(String key, long version, long topologyEpoch) {
        return new ConfigChange(key, Kind.DELETE, null, version, topologyEpoch);
    }

    /** The change that closes a base at {@code version} (see {@link Kind#BASE}). */
    public static ConfigChange base(long version) {
        return new ConfigChange("", Kind.BASE, null, version);
    }

    /** The change that closes a base at {@code (topologyEpoch, version)} (see {@link Kind#BASE}). */
    public static ConfigChange base(long version, long topologyEpoch) {
        return new ConfigChange("", Kind.BASE, null, version, topologyEpoch);
    }

    /**
     * Compares this change's position with {@code (topologyEpoch, version)}, epoch first: negative if this change is
     * below it, zero at it, positive above it.
     */
    public int comparePosition(long topologyEpoch, long version) {
        int byEpoch = Long.compare(this.topologyEpoch, topologyEpoch);
        return byEpoch != 0 ? byEpoch : Long.compare(this.version, version);
    }

    public boolean isDelete() {
        return kind == Kind.DELETE;
    }

    /** True iff this change closes a base (see {@link Kind#BASE}). */
    public boolean isBase() {
        return kind == Kind.BASE;
    }

    /** The value for a PUT (a defensive copy), or {@code null} for a DELETE or a BASE. */
    @Override
    public byte[] value() {
        return value == null ? null : value.clone();
    }

    /** The value for a PUT (a defensive copy), or empty for a DELETE or a BASE. */
    public Optional<byte[]> valueOptional() {
        return Optional.ofNullable(value).map(byte[]::clone);
    }

    /** The value's length without copying it: 0 for a DELETE or a BASE. */
    int valueLength() {
        return value == null ? 0 : value.length;
    }

    @Override
    public String toString() {
        return "ConfigChange[key=" + key + ", kind=" + kind
                + ", valLen=" + (value == null ? -1 : value.length) + ", version=" + version
                + (topologyEpoch == WatchCursor.INITIAL_TOPOLOGY_EPOCH ? "" : ", topologyEpoch=" + topologyEpoch) + "]";
    }
}
