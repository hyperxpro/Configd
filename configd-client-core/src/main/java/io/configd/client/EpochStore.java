package io.configd.client;

/**
 * Persistence for replay-protection high-water: highest epoch accepted in verified delta. Any delta with
 * 0 < epoch <= highestSeen is rejected as replay. Persisting durably across process restart is what stops
 * replay of captured older leader-signed deltas.
 *
 * <p>Signing epochs are counted per shard (each Raft group's state machine has its own counter), so the high-water
 * is kept per {@code gid}. {@link #load()}/{@link #save(long)} are shard 0's high-water - the single value this
 * interface always persisted - and the per-gid overloads default to them for gid 0.
 */
public interface EpochStore {

    /**
     * Persisted high-water, or 0 if none was ever saved. A durable implementation MUST NOT read a record that exists
     * but is damaged as 0 (that silently reopens the replay window); it throws instead.
     */
    long load();

    /**
     * Persist epoch as new high-water. Durable implementations must write crash-atomically and must never lower
     * the stored value.
     */
    void save(long epoch);

    /**
     * Shard {@code gid}'s persisted high-water. An implementation that only overrides {@link #load()} cannot hold
     * a second shard's value; it refuses rather than conflating two independent epoch counters.
     */
    default long load(int gid) {
        if (gid == 0) {
            return load();
        }
        throw new UnsupportedOperationException(getClass().getName()
                + " persists only shard 0's epoch high-water; override load(int)/save(int,long) to serve shard "
                + Integer.toUnsignedString(gid));
    }

    /** Persists shard {@code gid}'s high-water; same contract as {@link #save(long)}. */
    default void save(int gid, long epoch) {
        if (gid == 0) {
            save(epoch);
            return;
        }
        throw new UnsupportedOperationException(getClass().getName()
                + " persists only shard 0's epoch high-water; override load(int)/save(int,long) to serve shard "
                + Integer.toUnsignedString(gid));
    }

    /**
     * The high-water of one persisted watch ({@code watchKey} = its cursor persistence key) for shard {@code gid}.
     * Cursors are per watch, so the replay check of a watch that lags another must not be held to the other's
     * high-water: after a restart it would reject its own genuine redelivery. Kept separately from the client-wide
     * per-gid value, which only bounds where a from-now watch may start.
     */
    default long load(String watchKey, int gid) {
        throw new UnsupportedOperationException(getClass().getName()
                + " cannot persist a per-watch epoch high-water; override load(String,int)/save(String,int,long)");
    }

    /** Persists one watch's high-water for shard {@code gid}; never lowers it. */
    default void save(String watchKey, int gid, long epoch) {
        throw new UnsupportedOperationException(getClass().getName()
                + " cannot persist a per-watch epoch high-water; override load(String,int)/save(String,int,long)");
    }
}
