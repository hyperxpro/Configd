package io.configd.client.edge;

import io.configd.distribution.wire.WatchCursor;

import java.util.List;
import java.util.Objects;

/**
 * Watch event from exactly one shard. Order guarantee: per-key/per-shard only (same gid, ascending position).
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
 *       every re-bootstrap after a gap, including one after a process restart or a reconnect of a shared
 *       connection. A shard that holds no data gets an empty one at {@code s = 0}. Within one topology epoch a key
 *       always maps to the same shard, so an application identifies the keys a base replaces by the {@code gid} of
 *       the events that delivered them; for a single-key watch it is simply the whole target. A reshard (a new
 *       topology epoch) can renumber shards and move a key to another {@code gid}: the watch then emits, at the new
 *       epoch, an empty base for every shard of the old epoch that the new one does not have, and a base for every
 *       shard of the new one, so an application that records each key's {@code gid} from the latest event that
 *       delivered it converges.</li>
 * </ul>
 *
 * <p><b>Position.</b> An event's position is {@code (topologyEpoch, s)}: the topology epoch the watch was served at
 * and the shard's commit sequence within it. Positions compare lexicographically, epoch first: a reshard restarts
 * every shard's sequence, so a position of a newer epoch is later whatever its {@code s}. Every {@link ConfigChange}
 * of an event carries the event's epoch.
 *
 * <p><b>Applying the stream.</b> A base of shard {@code gid} at {@code (e, s)} replaces every key the application
 * holds from shard {@code gid}. A {@link Kind#CHANGES} event at or below the position the application holds for its
 * shard is a redelivery (delivery is at-least-once): drop it. An application whose state outlives the process
 * persists, with that state, the position of the last event it applied for each shard, and ignores a base of that
 * shard whose position is below it. The watch persists its cursor only once the application has every event before
 * it (RFC 02 W6-1), so after a crash between the application applying an event and the watch saving its cursor, the
 * watch resumes from an older cursor, and a serving node that lags behind the application may answer with an older
 * base. Applying that base would move the application back until a caught-up node streams the newer commits again.
 * Within one process the watch itself never delivers a base below a position it has handed over: it keeps that
 * position as the shard's floor and reconnects instead. Across a restart only the application knows what it applied.
 */
public record WatchEvent(int gid, long s, long commitTs, List<ConfigChange> changes, Kind kind, long topologyEpoch) {

    public enum Kind {CHANGES, BASE}

    public WatchEvent {
        if (s < 0) {
            throw new IllegalArgumentException("S must be non-negative: " + s);
        }
        if (commitTs < 0) {
            throw new IllegalArgumentException("commitTs must be non-negative: " + commitTs);
        }
        if (topologyEpoch <= WatchCursor.EPOCH_UNSET) {
            throw new IllegalArgumentException("topologyEpoch must be in [1, 2^63): " + topologyEpoch);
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
        if (changes.stream().anyMatch(c -> c.topologyEpoch() != topologyEpoch)) {
            throw new IllegalArgumentException("every change of an event carries the event's topology epoch "
                    + topologyEpoch);
        }
    }

    /** An event at {@link WatchCursor#INITIAL_TOPOLOGY_EPOCH}. */
    public WatchEvent(int gid, long s, long commitTs, List<ConfigChange> changes, Kind kind) {
        this(gid, s, commitTs, changes, kind, WatchCursor.INITIAL_TOPOLOGY_EPOCH);
    }

    /** A {@link Kind#CHANGES} event at {@link WatchCursor#INITIAL_TOPOLOGY_EPOCH}: the changes of one shard-commit. */
    public WatchEvent(int gid, long s, long commitTs, List<ConfigChange> changes) {
        this(gid, s, commitTs, changes, Kind.CHANGES);
    }

    /** A {@link Kind#BASE} event at {@link WatchCursor#INITIAL_TOPOLOGY_EPOCH}. */
    public static WatchEvent base(int gid, long s, long commitTs, List<ConfigChange> puts) {
        return new WatchEvent(gid, s, commitTs, puts, Kind.BASE);
    }

    /** A {@link Kind#BASE} event: {@code puts} is the whole state of the target within shard {@code gid} at
     *  {@code (topologyEpoch, s)}. */
    public static WatchEvent base(int gid, long s, long commitTs, List<ConfigChange> puts, long topologyEpoch) {
        return new WatchEvent(gid, s, commitTs, puts, Kind.BASE, topologyEpoch);
    }

    /** True iff this event replaces the target's state within its shard (see {@link Kind#BASE}). */
    public boolean isBase() {
        return kind == Kind.BASE;
    }

    public long gidUnsigned() {
        return Integer.toUnsignedLong(gid);
    }

    /**
     * Compares this event's position with {@code (topologyEpoch, s)}, epoch first: negative if this event is below
     * it, zero at it, positive above it. An application that persists the position it holds for a shard uses this
     * to drop a redelivered event ({@code <= 0}) and to ignore an older base ({@code < 0}).
     */
    public int comparePosition(long topologyEpoch, long s) {
        int byEpoch = Long.compare(this.topologyEpoch, topologyEpoch);
        return byEpoch != 0 ? byEpoch : Long.compare(this.s, s);
    }

    /**
     * True iff a precedes b: the same gid and a lower position, compared {@code (topologyEpoch, s)}. Different gids
     * are CONCURRENT (never ordered).
     */
    public static boolean ordered(WatchEvent a, WatchEvent b) {
        return a.gid == b.gid && a.comparePosition(b.topologyEpoch, b.s) < 0;
    }

    @Override
    public String toString() {
        return "WatchEvent[gid=" + gidUnsigned() + ", s=" + s + (kind == Kind.BASE ? ", base" : "")
                + (topologyEpoch == WatchCursor.INITIAL_TOPOLOGY_EPOCH ? "" : ", topologyEpoch=" + topologyEpoch)
                + ", changes=" + changes.size() + "]";
    }
}
