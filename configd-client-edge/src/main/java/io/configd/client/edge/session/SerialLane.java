package io.configd.client.edge.session;

import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * A serial executor over a backing {@link Executor}: tasks run one at a time, in submission order, and each task
 * happens-before the next. At most one drain is ever scheduled on the backing executor, so a lane never occupies
 * more than one of its threads.
 */
final class SerialLane implements Executor {

    private static final Logger LOG = Logger.getLogger(SerialLane.class.getName());
    private static final ThreadFactory VIRTUAL = Thread.ofVirtual().name("configd-watch-lane-", 0).factory();

    /** Production backing: a fresh virtual thread per drain, so a blocked lane never starves another. */
    static final Executor VIRTUAL_THREADS = task -> VIRTUAL.newThread(task).start();

    private final String name;
    private final Executor backing;
    private final ConcurrentLinkedQueue<Runnable> tasks = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean scheduled = new AtomicBoolean();
    private volatile Thread runner;

    SerialLane(String name, Executor backing) {
        this.name = name;
        this.backing = backing;
    }

    @Override
    public void execute(Runnable task) {
        tasks.add(task);
        schedule();
    }

    /** True iff the calling thread is running this lane's current task. */
    boolean inLane() {
        return runner == Thread.currentThread();
    }

    private void schedule() {
        if (!tasks.isEmpty() && scheduled.compareAndSet(false, true)) {
            try {
                backing.execute(this::drain);
            } catch (RejectedExecutionException shuttingDown) {
                scheduled.set(false);
                LOG.log(Level.FINE, "lane {0}: backing executor rejected a drain", name);
            }
        }
    }

    private void drain() {
        runner = Thread.currentThread();
        try {
            Runnable task;
            while ((task = tasks.poll()) != null) {
                try {
                    task.run();
                } catch (RuntimeException e) {
                    LOG.log(Level.WARNING, "lane " + name + ": task failed", e);
                }
            }
        } finally {
            runner = null;
            scheduled.set(false);
        }
        schedule(); // a task added between the last poll and the reset above
    }
}
