package io.configd.client.edge.session;

import io.configd.client.edge.WatchEvent;

import java.util.ArrayDeque;
import java.util.Objects;
import java.util.concurrent.Flow;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * The application side of a full_chain_verify watch: a bounded handoff from the watch's event loop to its consumer.
 *
 * <p>The loop only appends ({@link #offer}, {@link #end}); it never runs application code and never waits for it.
 * Every subscriber signal, and every completion the application can observe ({@link #runInOrder}), runs on this
 * object's own serial lane, so an {@code onNext} that blocks (or that waits for {@code close()} on another thread)
 * stalls only delivery, never the loop that enforces freshness. The lock guards bookkeeping only and is never held
 * across a subscriber call. The bound is the existing backpressure contract: {@link #backlog} feeds
 * {@code wantsMoreFrames}, which parks the reader once a full buffer is waiting, so the server demotes a slow
 * consumer instead of this side buffering without limit.
 *
 * <p>An end is ordered after every event offered before it: those are delivered while the subscriber has demand,
 * the rest are dropped, then {@code onError} (none for an application close) and the end's completion run.
 */
final class WatchDelivery {

    private final SerialLane lane;
    private final Runnable onDrained;
    private final Object lock = new Object();
    private final ArrayDeque<WatchEvent> buffer = new ArrayDeque<>();
    private final LinkedBlockingQueue<WatchEvent> blockingQueue = new LinkedBlockingQueue<>();

    // All guarded by lock.
    private Flow.Subscriber<? super WatchEvent> subscriber;
    private long demand = Long.MAX_VALUE; // unbounded until a reactive subscriber takes control
    private boolean subscribing;
    private boolean done; // the subscriber cancelled, failed, or was told the end
    private Throwable requestError;
    private boolean ended;
    private boolean endSignalled;
    private Throwable endCause;
    private Runnable afterEnd;

    WatchDelivery(SerialLane lane, Runnable onDrained) {
        this.lane = lane;
        this.onDrained = onDrained;
    }

    /** Loop side: hands one event to the consumer; dropped once the watch has ended. */
    void offer(WatchEvent event) {
        synchronized (lock) {
            if (ended) {
                return;
            }
            if (subscriber == null) {
                blockingQueue.offer(event); // blocking-facade mode; bounded via backlog()
                return;
            }
            buffer.addLast(event);
        }
        lane.execute(this::drain);
    }

    /** Loop side: the single end of the stream; {@code cause} null is an application close (no onError). */
    void end(Throwable cause, Runnable completion) {
        synchronized (lock) {
            if (ended) {
                return;
            }
            ended = true;
            endCause = cause;
            afterEnd = completion;
        }
        lane.execute(this::drain);
    }

    /** Runs {@code task} on the delivery lane, after every signal already scheduled there. */
    void runInOrder(Runnable task) {
        lane.execute(task);
    }

    int backlog() {
        synchronized (lock) {
            return buffer.size() + blockingQueue.size();
        }
    }

    WatchEvent poll(long timeoutMs) throws InterruptedException {
        WatchEvent e = blockingQueue.poll(timeoutMs, TimeUnit.MILLISECONDS);
        onDrained.run();
        return e;
    }

    void subscribe(Flow.Subscriber<? super WatchEvent> sub) {
        Objects.requireNonNull(sub, "subscriber");
        boolean second;
        synchronized (lock) {
            second = subscriber != null;
            if (!second) {
                // Events buffered for the blocking facade move to the reactive buffer, in order.
                WatchEvent e;
                while ((e = blockingQueue.poll()) != null) {
                    buffer.addLast(e);
                }
                demand = 0;
                subscribing = true;
                subscriber = sub;
            }
        }
        if (second) {
            sub.onSubscribe(new NoopSubscription());
            sub.onError(new IllegalStateException("a watch supports a single reactive subscriber"));
            return;
        }
        try {
            sub.onSubscribe(new Subscription());
        } finally {
            synchronized (lock) {
                subscribing = false; // the lane signals nothing until onSubscribe has returned (RS 1.3)
            }
            lane.execute(this::drain);
        }
    }

    private void drain() {
        while (true) {
            Flow.Subscriber<? super WatchEvent> sub;
            WatchEvent next = null;
            Throwable error = null;
            Runnable completion = null;
            synchronized (lock) {
                sub = subscriber;
                boolean live = sub != null && !done;
                if (subscribing) {
                    return;
                } else if (live && requestError != null) {
                    error = requestError;
                    done = true;
                    buffer.clear();
                } else if (live && demand > 0 && !buffer.isEmpty()) {
                    next = buffer.pollFirst();
                    if (demand != Long.MAX_VALUE) {
                        demand--;
                    }
                } else if (ended && (!endSignalled || live)) {
                    // The end, or a subscriber that arrived after it: drop what it could not take, then tell it.
                    if (!endSignalled) {
                        endSignalled = true;
                        completion = afterEnd;
                    }
                    if (live) {
                        error = endCause;
                        done = true;
                    }
                    buffer.clear();
                } else {
                    break;
                }
            }
            if (next != null) {
                try {
                    sub.onNext(next);
                } catch (RuntimeException ex) {
                    synchronized (lock) {
                        done = true;
                        buffer.clear();
                    }
                }
                continue;
            }
            if (error != null) {
                try {
                    sub.onError(error);
                } catch (RuntimeException ignored) {
                    // a subscriber that throws from onError has nothing left to be told
                }
            }
            if (completion != null) {
                completion.run();
            }
        }
        onDrained.run();
    }

    private final class Subscription implements Flow.Subscription {
        @Override
        public void request(long n) {
            synchronized (lock) {
                if (n <= 0) {
                    requestError = new IllegalArgumentException("request(n) requires n > 0");
                } else {
                    demand = demand + n < 0 ? Long.MAX_VALUE : demand + n;
                }
            }
            lane.execute(WatchDelivery.this::drain);
        }

        @Override
        public void cancel() {
            synchronized (lock) {
                done = true;
                buffer.clear();
            }
        }
    }

    private static final class NoopSubscription implements Flow.Subscription {
        @Override
        public void request(long n) {
        }

        @Override
        public void cancel() {
        }
    }
}
