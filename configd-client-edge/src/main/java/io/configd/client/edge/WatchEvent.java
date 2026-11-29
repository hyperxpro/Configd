package io.configd.client.edge;

import java.util.List;
import java.util.Objects;

/**
 * Watch event from exactly one shard. Order guarantee: per-key/per-shard only (same gid, ascending s).
 * Cross-shard events are CONCURRENT; never infer global order from arrival sequence or magnitude. Use
 * {@link #ordered(WatchEvent, WatchEvent)} to test order. commitTs is freshness only, never a cursor.
 *
 * <p>An event is one of two {@link Kind kinds}:
 * <ul>
 *   <li>{@link Kind#CHANGES}: the matching changes of one shard-commit at {@code s}. Apply each {@link ConfigChange}
 *       in order.</li>
 *   <li>{@link Kind#BASE}: the <b>complete</b> state of the watch's target within shard {@code gid} as of {@code s}
 *       (RFC 02 W5-10a). {@code changes} holds a PUT for every key of the target in that shard, and nothing else
 *       exists there: replace, do not merge. Every key of the target that the application holds from shard
 *       {@code gid} and that is not in {@code changes} has been deleted, even when {@code changes} is empty. A
 *       watch emits one whenever it (re)starts a shard from a snapshot: an initial-state request, a catch-up, and
 *       every re-bootstrap after a gap, including one after a process restart. A key always maps to the same
 *       shard, so an application identifies the keys a base replaces by the {@code gid} of the events that
 *       delivered them; for a single-key watch it is simply the whole target.</li>
 * </ul>
 */
public record WatchEvent(int gid, long s, long commitTs, List<ConfigChange> changes, Kind kind) {

    public enum Kind {CHANGES, BASE}

    public WatchEvent {
        if (s < 0) {
            throw new IllegalArgumentException("S must be non-negative: " + s);
        }
        if (commitTs < 0) {
            throw new IllegalArgumentException("commitTs must be non-negative: " + commitTs);
        }
        Objects.requireNonNull(changes, "changes");
        Objects.requireNonNull(kind, "kind");
        changes = List.copyOf(changes);
        if (changes.stream().anyMatch(ConfigChange::isBase)) {
            throw new IllegalArgumentException("a BASE change belongs to a Subscription stream; a watch delivers its "
                    + "base as an event of kind BASE");
        }
        if (kind == Kind.BASE && changes.stream().anyMatch(ConfigChange::isDelete)) {
            throw new IllegalArgumentException("a base lists the keys that exist: PUTs only");
        }
    }

    /** A {@link Kind#CHANGES} event: the matching changes of one shard-commit. */
    public WatchEvent(int gid, long s, long commitTs, List<ConfigChange> changes) {
        this(gid, s, commitTs, changes, Kind.CHANGES);
    }

    /** A {@link Kind#BASE} event: {@code puts} is the whole state of the target within shard {@code gid} at {@code s}. */
    public static WatchEvent base(int gid, long s, long commitTs, List<ConfigChange> puts) {
        return new WatchEvent(gid, s, commitTs, puts, Kind.BASE);
    }

    /** True iff this event replaces the target's state within its shard (see {@link Kind#BASE}). */
    public boolean isBase() {
        return kind == Kind.BASE;
    }

    public long gidUnsigned() {
        return Integer.toUnsignedLong(gid);
    }

    /** True iff a precedes b: same gid and a.s < b.s. Different gids are CONCURRENT (never ordered). */
    public static boolean ordered(WatchEvent a, WatchEvent b) {
        return a.gid == b.gid && a.s < b.s;
    }

    @Override
    public String toString() {
        return "WatchEvent[gid=" + gidUnsigned() + ", s=" + s + (kind == Kind.BASE ? ", base" : "")
                + ", changes=" + changes.size() + "]";
    }
}
