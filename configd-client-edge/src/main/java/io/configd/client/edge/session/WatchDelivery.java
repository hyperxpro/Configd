package io.configd.client.edge.session;

import io.configd.client.edge.WatchEvent;

import java.util.ArrayDeque;
import java.util.Objects;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * The application side of a full_chain_verify watch: a bounded handoff from the watch's event loop to its consumer.
 *
 * <p>The loop only appends ({@link #offer}, {@link #checkpoint}, {@link #end}); it never runs application code and
 * never waits for it. Every subscriber signal, and every completion the application can observe
 * ({@link #runInOrder}), runs on this object's own serial lane, so an {@code onNext} that blocks (or that waits for
 * {@code close()} on another thread) stalls only delivery, never the loop that enforces freshness. The lock guards
 * bookkeeping only and is never held across a subscriber call. The bound is the existing backpressure contract:
 * {@link #backlog} and {@link #backlogBytes} feed {@code wantsMoreFrames}, which parks the reader once a full buffer
 * is waiting, so the server demotes a slow consumer instead of this side buffering without limit.
 *
 * <p><b>Checkpoints.</b> A checkpoint (the position to make durable) is released only once every event offered
 * before it has been handed to the application: {@code onNext} returned, or {@link #poll} took it. Until then it
 * rides on the last undelivered event, and checkpoints that meet there merge, so the buffer never holds more of them
 * than events. Releases happen under the lock, so they reach their consumer in offer order. A checkpoint whose
 * event is dropped (the subscriber cancelled or failed, or the watch ended first) is never released, nor is any later
 * one: a position is durable only once the application has everything up to it (W6-1 at-least-once). Nothing is held
 * for a subscriber that cancelled or failed, since it takes nothing again.
 *
 * <p>An end is ordered after every event offered before it: those are delivered while the subscriber has demand,
 * the rest are dropped, then {@code onError} (none for an application close) and the end's completion run. A
 * blocking consumer ({@link #poll}, no subscriber) can still take what was offered before the end.
 */
final class WatchDelivery {

    /** A position to make durable once the events before it are delivered; two adjacent ones merge. */
    interface Checkpoint {
        Checkpoint merge(Checkpoint later);
    }

    private static final class Entry {
        final WatchEvent event;
        final long bytes;
        Checkpoint after;

        Entry(WatchEvent event, long bytes) {
            this.event = event;
            this.bytes = bytes;
        }
    }

    private final SerialLane lane;
    private final Runnable onDrained;
    private final Consumer<Checkpoint> release;
    private final Object lock = new Object();
    private final ArrayDeque<Entry> buffer = new ArrayDeque<>();

    // All guarded by lock.
    private long bufferedBytes;
    /** The entry whose onNext is running: a checkpoint offered meanwhile waits for it to return. */
    private Entry inFlight;
    private Flow.Subscriber<? super WatchEvent> subscriber;
    private long demand = Long.MAX_VALUE; // unbounded until a reactive subscriber takes control
    private boolean subscribing;
    private boolean done; // the subscriber cancelled, failed, or was told the end
    private boolean lost; // an offered event never reached the application, so no later checkpoint is released
    private Throwable requestError;
    private boolean ended;
    private boolean endSignalled;
    private Throwable endCause;
    private Runnable afterEnd;

    WatchDelivery(SerialLane lane, Runnable onDrained, Consumer<Checkpoint> release) {
        this.lane = lane;
        this.onDrained = onDrained;
        this.release = release;
    }

    /** Loop side: hands one event of about {@code bytes} bytes to the consumer; dropped once the watch has ended. */
    void offer(WatchEvent event, long bytes) {
        boolean reactive;
        synchronized (lock) {
            if (ended) {
                return;
            }
            if (done) {
                // The subscriber takes nothing again: holding its events would fill the bound and park the reader.
                lost = true;
                return;
            }
            buffer.addLast(new Entry(event, bytes));
            bufferedBytes += bytes;
            reactive = subscriber != null;
            if (!reactive) {
                lock.notifyAll(); // a blocked poll
            }
        }
        if (reactive) {
            lane.execute(this::drain);
        }
    }

    /** Loop side: releases {@code c} once every event offered before it has been handed to the application. */
    void checkpoint(Checkpoint c) {
        synchronized (lock) {
            if (ended || lost) {
                return;
            }
            Entry waitingOn = buffer.isEmpty() ? inFlight : buffer.peekLast();
            if (waitingOn != null) {
                waitingOn.after = waitingOn.after == null ? c : waitingOn.after.merge(c);
            } else {
                release.accept(c);
            }
        }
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
            lock.notifyAll();
        }
        lane.execute(this::drain);
    }

    /** Runs {@code task} on the delivery lane, after every signal already scheduled there. */
    void runInOrder(Runnable task) {
        lane.execute(task);
    }

    int backlog() {
        synchronized (lock) {
            return buffer.size();
        }
    }

    long backlogBytes() {
        synchronized (lock) {
            return bufferedBytes;
        }
    }

    /** The blocking facade: the next event within {@code timeoutMs}, or null. Only without a reactive subscriber. */
    WatchEvent poll(long timeoutMs) throws InterruptedException {
        Entry e;
        synchronized (lock) {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, timeoutMs));
            while ((subscriber != null || buffer.isEmpty()) && !(ended && subscriber == null)) {
                long left = deadline - System.nanoTime();
                if (left <= 0) {
                    break;
                }
                TimeUnit.NANOSECONDS.timedWait(lock, left);
            }
            e = subscriber == null ? buffer.pollFirst() : null;
            if (e != null) {
                bufferedBytes -= e.bytes;
                if (e.after != null) {
                    release.accept(e.after);
                }
            }
        }
        onDrained.run();
        return e == null ? null : e.event;
    }

    void subscribe(Flow.Subscriber<? super WatchEvent> sub) {
        Objects.requireNonNull(sub, "subscriber");
        boolean second;
        synchronized (lock) {
            second = subscriber != null;
            if (!second) {
                // Events buffered for the blocking facade stay in order for the reactive subscriber.
                demand = 0;
                subscribing = true;
                subscriber = sub;
                lock.notifyAll();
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
            Entry next = null;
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
                    clear();
                } else if (live && demand > 0 && !buffer.isEmpty()) {
                    next = buffer.pollFirst();
                    bufferedBytes -= next.bytes;
                    inFlight = next;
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
                    if (sub != null) {
                        clear();
                    }
                } else {
                    break;
                }
            }
            if (next != null) {
                boolean handed = false;
                try {
                    sub.onNext(next.event);
                    handed = true;
                } catch (RuntimeException ex) {
                    synchronized (lock) {
                        done = true;
                        lost = true; // the event that threw counts as not handed over
                        clear();
                    }
                } finally {
                    synchronized (lock) {
                        inFlight = null;
                        if (handed && next.after != null) {
                            release.accept(next.after);
                        }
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

    private void clear() {
        if (!buffer.isEmpty()) {
            lost = true;
        }
        buffer.clear();
        bufferedBytes = 0;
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
                clear();
            }
            onDrained.run(); // the reader may be parked behind what was held for this subscriber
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
