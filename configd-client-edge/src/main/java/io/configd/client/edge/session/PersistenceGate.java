package io.configd.client.edge.session;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The close barrier of one stream's persistence: writes run through {@link #run} until {@link #seal} is called, after
 * which none starts. Sealing waits, up to a bound, for a write already in flight, so once it returns no thread of the
 * stream touches its stores again. Each store write is itself atomic (a complete new record or none), so a write
 * that sealing cut off never happened at all. A store blocked past the bound cannot be interrupted: its one write in
 * flight completes or fails after {@code seal} returns, and nothing follows it.
 */
public final class PersistenceGate {

    private final ReentrantLock lock = new ReentrantLock();
    private volatile boolean sealed;

    /** Runs {@code write} unless the gate is sealed; returns whether it ran. */
    public boolean run(Runnable write) {
        lock.lock();
        try {
            if (sealed) {
                return false;
            }
            write.run();
            return true;
        } finally {
            lock.unlock();
        }
    }

    /** Stops every later write and waits up to {@code boundMs} for the one in flight, if any. */
    public void seal(long boundMs) {
        boolean locked = false;
        try {
            locked = lock.tryLock(boundMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } finally {
            sealed = true;
            if (locked) {
                lock.unlock();
            }
        }
    }

    public boolean isSealed() {
        return sealed;
    }
}
