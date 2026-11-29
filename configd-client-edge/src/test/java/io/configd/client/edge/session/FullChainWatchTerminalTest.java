package io.configd.client.edge.session;

import io.configd.client.ChainVerificationException;
import io.configd.client.HostileServerLimits;
import io.configd.client.InMemoryCursorStore;
import io.configd.client.InMemoryEpochStore;
import io.configd.client.StaleStreamException;
import io.configd.client.edge.WatchEvent;
import io.configd.client.edge.WatchTarget;
import io.configd.client.edge.session.FcvHarness.FakeLink;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.WatchCursor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** How a full_chain_verify watch ends: which terminal wins, and that the application can never hold it back. */
@Timeout(60)
class FullChainWatchTerminalTest {

    /**
     * Round 3 (e): the NOTIFY handler persisted its progress in a {@code finally}; when that write failed, the
     * retryable persistence error replaced the {@link ChainVerificationException} of a later delta in the same
     * batch, so a relay's rejected frame became a reconnect. The write is now asynchronous and its result is an
     * event, which a terminal state drops: the security terminal wins.
     */
    @Test
    void aFailedWriteCannotReplaceTheVerificationFailureOfTheSameNotify() throws Exception {
        KeyPair key = FcvHarness.ed25519();
        java.util.concurrent.atomic.AtomicInteger saves = new java.util.concurrent.atomic.AtomicInteger();
        io.configd.client.CursorStore failing = new io.configd.client.CursorStore() {
            @Override
            public void save(String k, WatchCursor cursor) {
                if (saves.incrementAndGet() > 1) { // the coverage's checkpoint lands; the NOTIFY's write fails
                    throw new IllegalStateException("disk full");
                }
            }

            @Override
            public Optional<WatchCursor> load(String k) {
                return Optional.empty();
            }
        };
        FcvHarness h = new FcvHarness(key, "w", failing, new InMemoryEpochStore());
        FakeLink link = new FakeLink("L1");
        h.post(new FullChainWatch.ReaderStarting(link));
        h.post(new FullChainWatch.ConnectionUp(link));
        h.open(link, EdgeFrame.Mode.TAIL, 0);

        // A verified anchoring delta, then one that does not link to it, in one NOTIFY.
        h.post(new FullChainWatch.Frame(link, FcvHarness.notifyOf(h.delta(0, 0, 1, 1, "v1"),
                h.delta(0, 2, 3, 3, "v3"))));

        assertEquals(FullChainWatch.Phase.T2_FAILED, h.phase());
        ExecutionException ee = assertThrows(ExecutionException.class, () -> h.watch.watchTerminal().get());
        assertInstanceOf(ChainVerificationException.class, ee.getCause(), "the verification failure is the end");
        assertInstanceOf(ChainVerificationException.class, link.failure, "and stops the session as one");
        assertEquals(List.of("v1"), values(h.events), "the delta before the rejected one was emitted");
        assertEquals(1, h.errors.size());
    }

    /**
     * Round 3 deadlock: {@code close()} took the lock {@code drain()} held across {@code onNext}, so an
     * {@code onNext} waiting for another thread's {@code close()} hung both. Here {@code onNext} blocks until a
     * second thread's {@code close()} has returned.
     */
    @Test
    void closeFromAnotherThreadReturnsWhileOnNextWaitsForIt() throws Exception {
        KeyPair key = FcvHarness.ed25519();
        AtomicLong now = new AtomicLong(FcvHarness.T0);
        FullChainWatch watch = realThreads(key);
        CountDownLatch inOnNext = new CountDownLatch(1);
        CountDownLatch closed = new CountDownLatch(1);
        watch.subscribe(subscriber(() -> {
            inOnNext.countDown();
            await(closed);
        }));
        watch.post(new FullChainWatch.Arm(FcvHarness.MAX_STALE_MS, now::get));
        FakeLink link = streaming(watch, key);
        FcvHarness signer = new FcvHarness(key);
        watch.post(new FullChainWatch.Frame(link, FcvHarness.notifyOf(signer.delta(0, 0, 1, 1, "v1"))));
        assertTrue(inOnNext.await(10, TimeUnit.SECONDS), "the subscriber is inside onNext");

        Thread closer = Thread.ofVirtual().start(() -> {
            watch.close();
            closed.countDown();
        });
        closer.join(TimeUnit.SECONDS.toMillis(10));
        assertEquals(0, closed.getCount(), "close() returned while onNext was still running");
        assertNull(watch.watchTerminal().get(10, TimeUnit.SECONDS), "and the watch ended normally");
        assertTrue(link.sent.stream().anyMatch(f -> f instanceof EdgeFrame.WatchCancel), "the cancel went out");
    }

    /**
     * {@code Watch.close()} from inside {@code onNext}: the watch's close and then the session's close, which waits
     * for the watch to quiesce. Every application callback runs on the delivery lane, so a wait for that lane from
     * {@code onNext} can only time out: both return at once, the watch ends normally and the cancel goes out.
     */
    @Test
    void closeAndSessionCloseFromOnNextReturnAtOnce() throws Exception {
        KeyPair key = FcvHarness.ed25519();
        AtomicLong now = new AtomicLong(FcvHarness.T0);
        HostileServerLimits slow = new HostileServerLimits(HostileServerLimits.defaults().maxFrameBytes(), 2_000,
                10_000, 2_000, 512L * 1024 * 1024, 65_536);
        FullChainWatch watch = new FullChainWatch(WatchTarget.key(FcvHarness.KEY)
                .with(WatchTarget.Flag.FULL_CHAIN_VERIFY), SignedChainVerifier.verifying(key.getPublic(),
                new InMemoryEpochStore()), slow, new InMemoryCursorStore(), null, Optional.empty(),
                SerialLane.VIRTUAL_THREADS);
        AtomicLong closeMs = new AtomicLong(-1);
        CountDownLatch returned = new CountDownLatch(1);
        watch.subscribe(subscriber(() -> {
            long t = System.nanoTime();
            watch.close();
            watch.awaitQuiescent();
            closeMs.compareAndSet(-1, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t));
            returned.countDown();
        }));
        watch.post(new FullChainWatch.Arm(FcvHarness.MAX_STALE_MS, now::get));
        FakeLink link = streaming(watch, key);
        FcvHarness signer = new FcvHarness(key);
        watch.post(new FullChainWatch.Frame(link, FcvHarness.notifyOf(signer.delta(0, 0, 1, 1, "v1"))));
        assertTrue(returned.await(30, TimeUnit.SECONDS), "onNext returned");
        assertTrue(closeMs.get() < 5_000, "close() and the session's close from onNext took " + closeMs.get()
                + " ms: they waited for the lane they were called on (handshake timeout 10 000 ms)");
        assertNull(watch.watchTerminal().get(10, TimeUnit.SECONDS), "the watch ended normally");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (link.sent.stream().noneMatch(f -> f instanceof EdgeFrame.WatchCancel) && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertTrue(link.sent.stream().anyMatch(f -> f instanceof EdgeFrame.WatchCancel), "the cancel went out");
    }

    /**
     * Staleness cannot be held back by the application: with {@code onNext} blocked for good, the loop still
     * decides the W8-4c terminal, fails the connection, and the futures complete after the handoff grace.
     */
    @Test
    void aSubscriberBlockedInOnNextCannotHoldOffTheStalenessTerminal() throws Exception {
        KeyPair key = FcvHarness.ed25519();
        AtomicLong now = new AtomicLong(FcvHarness.T0);
        FullChainWatch watch = realThreads(key);
        CountDownLatch inOnNext = new CountDownLatch(1);
        CountDownLatch never = new CountDownLatch(1);
        watch.subscribe(subscriber(() -> {
            inOnNext.countDown();
            await(never);
        }));
        watch.post(new FullChainWatch.Arm(FcvHarness.MAX_STALE_MS, now::get));
        FakeLink link = streaming(watch, key);
        FcvHarness signer = new FcvHarness(key);
        watch.post(new FullChainWatch.Frame(link, FcvHarness.notifyOf(signer.delta(0, 0, 1, 1, "v1"))));
        assertTrue(inOnNext.await(10, TimeUnit.SECONDS));

        now.addAndGet(FcvHarness.MAX_STALE_MS + 1);
        watch.post(new FullChainWatch.Tick());
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (link.failure == null && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertInstanceOf(StaleStreamException.class, link.failure, "the loop decided the terminal regardless");

        now.addAndGet(FullChainWatch.TERMINAL_HANDOFF_GRACE_MS);
        watch.post(new FullChainWatch.Tick());
        ExecutionException ee = assertThrows(ExecutionException.class,
                () -> watch.watchTerminal().get(10, TimeUnit.SECONDS));
        assertInstanceOf(StaleStreamException.class, ee.getCause(), "the application is told, onNext or not");
        never.countDown();
    }

    private static FullChainWatch realThreads(KeyPair key) {
        return new FullChainWatch(WatchTarget.key(FcvHarness.KEY).with(WatchTarget.Flag.FULL_CHAIN_VERIFY),
                SignedChainVerifier.verifying(key.getPublic(), new InMemoryEpochStore()), HostileServerLimits.defaults(),
                new InMemoryCursorStore(), null, Optional.empty(), SerialLane.VIRTUAL_THREADS);
    }

    private static FakeLink streaming(FullChainWatch watch, KeyPair key) throws Exception {
        FakeLink link = new FakeLink("L1");
        watch.post(new FullChainWatch.ReaderStarting(link));
        watch.post(new FullChainWatch.ConnectionUp(link));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (link.lastCreate() == null && System.nanoTime() < deadline) {
            Thread.sleep(2);
        }
        watch.post(new FullChainWatch.Frame(link, FcvHarness.created(link.watchId(), EdgeFrame.Mode.TAIL, 0)));
        watch.post(new FullChainWatch.Frame(link, FcvHarness.coverageSignedBy(key, link.watchId(), 0)));
        watch.created().get(10, TimeUnit.SECONDS);
        return link;
    }

    private static Flow.Subscriber<WatchEvent> subscriber(Runnable onNext) {
        return new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription s) {
                s.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(WatchEvent item) {
                onNext.run();
            }

            @Override
            public void onError(Throwable t) {
            }

            @Override
            public void onComplete() {
            }
        };
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static List<String> values(List<WatchEvent> events) {
        return events.stream().flatMap(e -> e.changes().stream())
                .map(c -> new String(c.value(), StandardCharsets.UTF_8)).toList();
    }
}
