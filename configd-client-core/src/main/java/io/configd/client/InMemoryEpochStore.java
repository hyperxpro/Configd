package io.configd.client;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Default EpochStore: process-local, does not survive restart. Thread-safe and monotonic: save() never lowers.
 */
public final class InMemoryEpochStore implements EpochStore {

    private final ConcurrentHashMap<Integer, AtomicLong> highWater = new ConcurrentHashMap<>();

    @Override
    public long load() {
        return load(0);
    }

    @Override
    public void save(long epoch) {
        save(0, epoch);
    }

    @Override
    public long load(int gid) {
        AtomicLong v = highWater.get(gid);
        return v == null ? 0L : v.get();
    }

    @Override
    public void save(int gid, long epoch) {
        highWater.computeIfAbsent(gid, g -> new AtomicLong()).accumulateAndGet(epoch, Math::max);
    }

    private final ConcurrentHashMap<String, AtomicLong> watchHighWater = new ConcurrentHashMap<>();

    @Override
    public long load(String watchKey, int gid) {
        AtomicLong v = watchHighWater.get(watchKey + '\u0000' + gid);
        return v == null ? 0L : v.get();
    }

    @Override
    public void save(String watchKey, int gid, long epoch) {
        watchHighWater.computeIfAbsent(watchKey + '\u0000' + gid, k -> new AtomicLong())
                .accumulateAndGet(epoch, Math::max);
    }
}
