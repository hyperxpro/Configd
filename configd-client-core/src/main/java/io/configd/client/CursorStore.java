package io.configd.client;

import io.configd.distribution.wire.WatchCursor;

import java.util.Objects;
import java.util.Optional;

/**
 * Persistence for the resume cursor — the per-shard {@link WatchCursor} vector. Must persist and re-send on
 * reconnect. Cursor is vector-native even at N=1; scalar-cursor assumption is forbidden. Store is inert until
 * subscribe/watch gates persist through it.
 */
public interface CursorStore {

    void save(String key, WatchCursor cursor);

    /**
     * The saved cursor, or empty when there is none. A store that can hold a damaged record also reads it as
     * empty here; a caller that must not confuse "never saved" with "saved but lost" uses {@link #loadChecked}.
     */
    Optional<WatchCursor> load(String key);

    /**
     * Like {@link #load} but distinguishes a record that exists and cannot be decoded ({@link Status#UNREADABLE})
     * from one that was never written ({@link Status#ABSENT}). Resuming from-now over an unreadable cursor would
     * silently skip every change since the last durable save (W6-1), so a watch treats UNREADABLE as a forced
     * re-bootstrap. The default suits stores that cannot hold a damaged record.
     */
    default Loaded loadChecked(String key) {
        return load(key).map(Loaded::present).orElseGet(Loaded::absent);
    }

    enum Status {
        ABSENT,
        PRESENT,
        UNREADABLE
    }

    /** A {@link #loadChecked} result: {@code cursor} is non-null iff {@code status == PRESENT}. */
    record Loaded(Status status, WatchCursor cursor, String detail) {

        public Loaded {
            Objects.requireNonNull(status, "status");
            if ((status == Status.PRESENT) != (cursor != null)) {
                throw new IllegalArgumentException("cursor must be present iff status is PRESENT");
            }
            detail = detail == null ? "" : detail;
        }

        public static Loaded absent() {
            return new Loaded(Status.ABSENT, null, "");
        }

        public static Loaded present(WatchCursor cursor) {
            return new Loaded(Status.PRESENT, Objects.requireNonNull(cursor, "cursor"), "");
        }

        public static Loaded unreadable(String detail) {
            return new Loaded(Status.UNREADABLE, null, detail);
        }
    }
}
