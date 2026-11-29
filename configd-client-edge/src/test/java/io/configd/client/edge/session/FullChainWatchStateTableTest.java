package io.configd.client.edge.session;

import io.configd.client.ChainVerificationException;
import io.configd.client.ConfigdException;
import io.configd.client.ForbiddenException;
import io.configd.client.GapUnrecoverableException;
import io.configd.client.StaleStreamException;
import io.configd.client.StaleTopologyException;
import io.configd.client.UnavailableException;
import io.configd.client.edge.session.FcvHarness.FakeLink;
import io.configd.client.edge.session.FullChainWatch.Phase;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.ErrorCode;
import io.configd.distribution.wire.WatchCursor;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

import java.security.KeyPair;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * The (state x event) rule matrix of {@link FullChainWatch}, executable: each cell drives a fresh watch into the
 * row's state deterministically (manual executor and clock), applies the column's event, and asserts the defined
 * outcome - the next state, and for a <i>retry</i> the error the connection was failed with, or for a
 * <i>terminal</i> the error the application is told. A cell reads {@code PHASE} or {@code PHASE:Cause}.
 *
 * <p>Columns: {@code RS} reader starting (a new connection), {@code UP} connection authenticated (the pending one
 * in S0b, else one whose reader this watch never saw start), {@code RUP} a whole reconnect (a new reader, then its
 * authentication), {@code CRT} WATCH_CREATED, {@code EVT} an unsigned WATCH_EVENT, {@code NTF} the next
 * signed delta, {@code PRG} a verifying signed progress, {@code WPR} an unsigned WATCH_PROGRESS, {@code STL} a
 * WATCH_EVENT from a connection the watch is not on, {@code GAP} / {@code FRB} a per-watch WATCH_CANCELED
 * (gap / forbidden), {@code ACK} an unsolicited WATCH_CANCELED(SERVER_SHUTDOWN), {@code DWN} the connection's
 * terminal, {@code BST} / {@code BEX} backoff started / expired, {@code GVU} the session gave up, {@code TKF} /
 * {@code TKS} a timer tick while fresh / past maxStaleness, {@code CLS} the application's close, {@code PSF} a
 * failed cursor write, {@code UNT} an untagged WATCH_EVENT, {@code BAS} a verifying base at or above every floor,
 * {@code BLF} a verifying base below the pending floor, {@code COV} the watch's verifying coverage statement for the
 * shard WATCH_CREATED listed, {@code CVM} a verifying coverage statement for a different set (a relay stripped a
 * shard from WATCH_CREATED), {@code CVF} a coverage statement signed by another key, {@code STH} a per-watch
 * STALE_TOPOLOGY naming topology epoch 2, {@code BEQ} a verifying base at exactly the live position of shard 0,
 * {@code PZ0} a verifying signed progress at latestSeq 0 for shard 0 (in S2 its floor is 5, so it proves nothing
 * and the base stays owed; with floor 0 it is the shard's empty base, {@code FullChainWatchReshardTest}). Frames are sent on the row's current connection (the
 * pending one in S0b, the live one in S1-S3, the dying one in S4, the one left behind in S5, an unknown one in S0).
 */
class FullChainWatchStateTableTest {

    enum Ev {
        RS, UP, RUP, CRT, EVT, NTF, PRG, WPR, STL, GAP, FRB, ACK, DWN, BST, BEX, GVU, TKF, TKS, CLS, PSF, UNT, BAS, BLF,
        COV, CVM, CVF, STH, BEQ, PZ0
    }

    private static final String TABLE = """
            #    RS   UP   RUP  CRT     EVT     NTF     PRG     WPR  STL  GAP     FRB      ACK      DWN  BST  BEX  GVU      TKF  TKS       CLS  PSF      UNT     BAS     BLF      COV     CVM     CVF     STH      BEQ      PZ0
            S0   S0b  S0   S1   S0      S0      S0      S0      S0   S0   S0      S0       S0       S0   S5   S0   T2:Unav  S0   T1:Stale  C    S0       T2:CVE  S0      S0       S0      S0      S0      S0       S0       S0
            S0b  S0b  S1   S1   T2:CVE  T2:CVE  T2:CVE  T2:CVE  S0b  S0b  S0b     S0b      S0b      S5   S5   S0b  T2:Unav  S0b  T1:Stale  C    S0b      T2:CVE  T2:CVE  T2:CVE   T2:CVE  T2:CVE  T2:CVE  S0b      T2:CVE   T2:CVE
            S1   S0b  S1   S1   S1b     T2:CVE  T2:CVE  T2:CVE  S1   S1   S4:Gap  S5:Forb  S5:Unav  S5   S1   S1   T2:Unav  S1   T1:Stale  C    S5:Unav  T2:CVE  T2:CVE  T2:CVE   T2:CVE  T2:CVE  T2:CVE  S4:Topo  T2:CVE   T2:CVE
            S1b  S0b  S1b  S1   T2:CVE  T2:CVE  T2:CVE  T2:CVE  S1b  S1b  S4:Gap  S5:Forb  S5:Unav  S5   S1b  S1b  T2:Unav  S1b  T1:Stale  C    S5:Unav  T2:CVE  T2:CVE  T2:CVE   S3      T2:CVE  T2:CVE  S4:Topo  T2:CVE   T2:CVE
            S2   S0b  S2   S1   T2:CVE  T2:CVE  T2:CVE  S2      S2   S2   S4:Gap  S5:Forb  S5:Unav  S5   S2   S2   T2:Unav  S2   T1:Stale  C    S5:Unav  T2:CVE  S3      S4:Unav  T2:CVE  T2:CVE  T2:CVE  S4:Topo  S4:Unav  S2
            S3   S0b  S3   S1   T2:CVE  T2:CVE  S3      S3      S3   S3   S4:Gap  S5:Forb  S5:Unav  S5   S3   S3   T2:Unav  S3   T1:Stale  C    S5:Unav  T2:CVE  S3      S3       T2:CVE  T2:CVE  T2:CVE  S4:Topo  S3       S3
            S4   S0b  S4   S1   S4      S4      S4      S4      S4   S4   S4      S4       S4       S5   S4   S4   T2:Unav  S4   T1:Stale  C    S4       T2:CVE  S4      S4       S4      S4      S4      S4       S4       S4
            S5   S0b  S5   S1   S5      S5      S5      S5      S5   S5   S5      S5       S5       S5   S5   S0   T2:Unav  S5   T1:Stale  C    S5       T2:CVE  S5      S5       S5      S5      S5      S5       S5       S5
            T1   T1   T1   T1   T1      T1      T1      T1      T1   T1   T1      T1       T1       T1   T1   T1   T1       T1   T1        T1   T1       T1      T1      T1       T1      T1      T1      T1       T1       T1
            T2   T2   T2   T2   T2      T2      T2      T2      T2   T2   T2      T2       T2       T2   T2   T2   T2       T2   T2        T2   T2       T2      T2      T2       T2      T2      T2      T2       T2       T2
            C    C    C    C    C       C       C       C       C    C    C       C        C        C    C    C    C        C    C         C    C        C       C       C        C       C       C       C        C        C
            """;

    private static final Map<String, Class<? extends ConfigdException>> CAUSES = Map.of(
            "Gap", GapUnrecoverableException.class, "Forb", ForbiddenException.class,
            "Unav", UnavailableException.class, "CVE", ChainVerificationException.class,
            "Stale", StaleStreamException.class, "Topo", StaleTopologyException.class);

    private static KeyPair key;

    @BeforeAll
    static void keys() throws Exception {
        key = FcvHarness.ed25519();
    }

    @TestFactory
    List<DynamicTest> everyStateTimesEveryEventHasItsDefinedOutcome() {
        Map<Phase, String[]> rows = parse();
        assertEquals(Phase.values().length, rows.size(), "a row per state");
        List<DynamicTest> cells = new ArrayList<>();
        for (Phase state : Phase.values()) {
            String[] row = rows.get(state);
            for (Ev ev : Ev.values()) {
                String expected = row[ev.ordinal()];
                cells.add(DynamicTest.dynamicTest(state + " x " + ev + " -> " + expected,
                        () -> runCell(state, ev, expected)));
            }
        }
        return cells;
    }

    private static void runCell(Phase state, Ev ev, String expected) throws Exception {
        Cell cell = new Cell(state);
        int eventsBefore = cell.h.events.size();
        int errorsBefore = cell.h.errors.size();
        boolean terminalBefore = state.terminal();
        cell.apply(ev);

        String[] parts = expected.split(":");
        Phase outcome = phaseOf(parts[0]);
        assertEquals(outcome, cell.h.phase(), "next state");
        Class<? extends ConfigdException> cause = parts.length > 1 ? CAUSES.get(parts[1]) : null;
        if (terminalBefore) {
            assertEquals(eventsBefore, cell.h.events.size(), "nothing is emitted after the terminal");
            assertEquals(errorsBefore, cell.h.errors.size(), "exactly one terminal");
            if (ev == Ev.UP || ev == Ev.RS || ev == Ev.RUP) {
                assertNull(cell.fresh.lastCreate(), "a terminal watch is never re-created");
            }
            return;
        }
        switch (outcome) {
            case T1_STALE, T2_FAILED -> {
                ExecutionException ee = null;
                try {
                    cell.h.watch.watchTerminal().get();
                    fail("the terminal completes the watch exceptionally");
                } catch (ExecutionException e) {
                    ee = e;
                }
                assertInstanceOf(cause, ee.getCause(), "the application is told why");
                assertEquals(1, cell.h.errors.size(), "the subscriber is told exactly once");
                assertTrue(cell.h.watch.isEnded());
                if (cell.current != null && !cell.current.closed.isCompletedExceptionally()) {
                    fail("the current connection is stopped by the terminal");
                }
            }
            case C_CLOSED -> {
                assertNull(cell.h.watch.watchTerminal().get(), "a close is a normal end");
                assertTrue(cell.h.errors.isEmpty());
                boolean live = state == Phase.S1_AWAIT_CREATED || state == Phase.S1B_AWAIT_COVERAGE
                        || state == Phase.S2_AWAIT_BASE || state == Phase.S3_STREAMING;
                assertEquals(live, cell.current != null && cell.current.sent.stream()
                        .anyMatch(f -> f instanceof EdgeFrame.WatchCancel), "WATCH_CANCEL only on a live watch");
            }
            default -> {
                assertFalse(cell.h.watch.watchTerminal().isDone(), "not terminal");
                assertTrue(cell.h.errors.isEmpty());
                if (cause != null) {
                    assertNotNull(cell.current.failure, "a retry hands the connection's end to the session");
                    assertInstanceOf(cause, cell.current.failure);
                }
            }
        }
        if (ev == Ev.STH && outcome == Phase.S4_REBOOTSTRAP_PENDING && state != Phase.S4_REBOOTSTRAP_PENDING) {
            // The refusal named epoch 2: the next create names it, without a position of epoch 1, and the watch
            // keeps epoch 1 until a coverage statement signed at 2 verifies.
            cell.h.post(new FullChainWatch.ConnectionDown(cell.current, topo()));
            cell.h.post(new FullChainWatch.BackoffExpired());
            cell.h.post(new FullChainWatch.ReaderStarting(cell.fresh));
            cell.h.post(new FullChainWatch.ConnectionUp(cell.fresh));
            EdgeFrame.WatchCreate create = cell.fresh.lastCreate();
            assertEquals(2L, create.cursor().topologyEpoch());
            assertTrue(create.cursor().isFromNow() && create.withInitialSnapshot());
            assertEquals(WatchCursor.INITIAL_TOPOLOGY_EPOCH, cell.h.watch.topologyEpoch());
        }
        if (ev == Ev.PZ0 && state == Phase.S2_AWAIT_BASE) {
            assertEquals(eventsBefore, cell.h.events.size(), "a progress at 0 never empties a shard held at 5");
            assertTrue(cell.h.watch.floorPending(), "its base is still owed");
        }
        if (ev == Ev.BEQ && outcome == Phase.S3_STREAMING) {
            assertEquals(eventsBefore, cell.h.events.size(), "a base at the live position is discarded");
        }
        if (ev == Ev.UP && state != Phase.S0B_READER_LIVE) {
            assertNull(cell.fresh.lastCreate(), "nothing is created on a connection whose reader this watch never saw");
        }
        if ((ev == Ev.UP || ev == Ev.RUP) && outcome == Phase.S1_AWAIT_CREATED) {
            FakeLink on = ev == Ev.UP ? cell.current : cell.fresh;
            EdgeFrame.WatchCreate create = on.lastCreate();
            assertNotNull(create, "WATCH_CREATE on the authenticated connection");
            assertTrue(create.signedBase() && create.shardBound() && create.signedProgress());
            // S3 and S5 hold shard 0 at position 0 (created from-now, never anchored): on the wire a 0 would be
            // from-now again, so it is resumed by asking for its base (W3-4a).
            boolean basePending = state == Phase.S2_AWAIT_BASE || state == Phase.S4_REBOOTSTRAP_PENDING
                    || state == Phase.S3_STREAMING || state == Phase.S5_BACKOFF;
            assertEquals(basePending, create.withInitialSnapshot(),
                    "a reconnect asks for the base iff a re-bootstrap or a floor is pending, or a shard is at 0");
            assertEquals(WatchCursor.INITIAL_TOPOLOGY_EPOCH, create.cursor().topologyEpoch());
        }
    }

    /** One fresh watch driven into {@code state}; {@link #current} is that state's connection. */
    private static final class Cell {
        final FcvHarness h = new FcvHarness(key);
        final FakeLink first = new FakeLink("L1");
        final FakeLink unknown = new FakeLink("unknown");
        final FakeLink fresh = new FakeLink("L-new");
        FakeLink current;
        FakeLink framesOn;

        Cell(Phase state) throws Exception {
            switch (state) {
                case S0_CONNECTING -> framesOn = unknown;
                case S0B_READER_LIVE -> readerLive();
                case S1_AWAIT_CREATED -> awaitCreated();
                case S1B_AWAIT_COVERAGE -> awaitCoverage();
                case S2_AWAIT_BASE -> awaitBase();
                case S3_STREAMING -> streaming();
                case S4_REBOOTSTRAP_PENDING -> {
                    streaming();
                    h.post(new FullChainWatch.PerWatchEnded(first, gap()));
                    framesOn = first;
                }
                case S5_BACKOFF -> {
                    streaming();
                    h.post(new FullChainWatch.ConnectionDown(first, new UnavailableException("dropped")));
                    framesOn = first;
                    current = null;
                }
                case T1_STALE -> {
                    streaming();
                    h.now.addAndGet(FcvHarness.MAX_STALE_MS + 1);
                    h.post(new FullChainWatch.Tick());
                }
                case T2_FAILED -> {
                    streaming();
                    h.post(new FullChainWatch.Frame(first, FcvHarness.unsignedEvent(first.watchId())));
                }
                case C_CLOSED -> {
                    streaming();
                    h.close();
                }
            }
            assertEquals(state, h.phase(), "driven into " + state);
        }

        private void readerLive() {
            h.post(new FullChainWatch.ReaderStarting(first));
            current = first;
            framesOn = first;
        }

        private void awaitCreated() {
            readerLive();
            h.post(new FullChainWatch.ConnectionUp(first));
        }

        private void awaitCoverage() {
            awaitCreated();
            h.post(new FullChainWatch.Frame(first, FcvHarness.created(first.watchId(), EdgeFrame.Mode.TAIL, 0)));
        }

        private void streaming() throws Exception {
            awaitCoverage();
            h.post(new FullChainWatch.Frame(first, h.coverage(first.watchId(), 0)));
        }

        /** Anchored at 5, a forged GAP, and a reconnect: shard 0 now waits for a base at or above 5. */
        private void awaitBase() throws Exception {
            streaming();
            h.post(new FullChainWatch.Frame(first, FcvHarness.notifyOf(h.delta(0, 4, 5, 5, "v5"))));
            assertEquals(5L, h.cursorOf(0));
            h.post(new FullChainWatch.PerWatchEnded(first, gap()));
            h.post(new FullChainWatch.ConnectionDown(first, gap()));
            h.post(new FullChainWatch.BackoffExpired());
            FakeLink second = new FakeLink("L2");
            h.post(new FullChainWatch.ReaderStarting(second));
            h.post(new FullChainWatch.ConnectionUp(second));
            assertTrue(second.lastCreate().withInitialSnapshot());
            h.open(second, EdgeFrame.Mode.SNAPSHOT_FIRST, 0);
            current = second;
            framesOn = second;
        }

        void apply(Ev ev) throws Exception {
            long wid = framesOn == null ? -1L : framesOn.watchId();
            switch (ev) {
                case RS -> h.post(new FullChainWatch.ReaderStarting(fresh));
                case UP -> h.post(new FullChainWatch.ConnectionUp(
                        h.phase() == Phase.S0B_READER_LIVE ? current : fresh));
                case RUP -> {
                    h.post(new FullChainWatch.ReaderStarting(fresh));
                    h.post(new FullChainWatch.ConnectionUp(fresh));
                }
                case CRT -> frame(FcvHarness.created(wid, EdgeFrame.Mode.TAIL, 0));
                case EVT -> frame(FcvHarness.unsignedEvent(wid));
                case NTF -> {
                    long c = Math.max(0L, h.cursorOf(0));
                    frame(FcvHarness.notifyOf(h.delta(0, c, c + 1, c + 1, "next")));
                }
                case PRG -> frame(h.progress(wid, 0, 7, 7, h.now.get()));
                case WPR -> frame(new EdgeFrame.WatchProgress(wid,
                        io.configd.distribution.wire.WatchCursor.of(0, 99L), h.now.get()));
                case STL -> h.post(new FullChainWatch.Frame(unknown, FcvHarness.unsignedEvent(wid)));
                case GAP -> h.post(new FullChainWatch.PerWatchEnded(framesOn, gap()));
                case FRB -> h.post(new FullChainWatch.PerWatchEnded(framesOn,
                        new ForbiddenException("forbidden", ErrorCode.NOT_AUTHORIZED, "")));
                case ACK -> h.post(new FullChainWatch.CancelAck(framesOn));
                case DWN -> h.post(new FullChainWatch.ConnectionDown(framesOn, new UnavailableException("drop")));
                case BST -> h.post(new FullChainWatch.BackoffStarted());
                case BEX -> h.post(new FullChainWatch.BackoffExpired());
                case GVU -> h.post(new FullChainWatch.GaveUp(new UnavailableException("gave up")));
                case TKF -> h.post(new FullChainWatch.Tick());
                case TKS -> {
                    h.now.addAndGet(FcvHarness.MAX_STALE_MS + 1);
                    h.post(new FullChainWatch.Tick());
                }
                case CLS -> h.post(new FullChainWatch.Close(new CompletableFuture<>()));
                case PSF -> h.post(new FullChainWatch.Persisted(new UnavailableException("disk full")));
                case UNT -> h.post(new FullChainWatch.Frame(null, FcvHarness.unsignedEvent(wid)));
                case BAS -> frames(h.base(wid, 0, 6, 6, "base-6", true));
                case BLF -> frames(h.base(wid, 0, 3, 3, "base-3", true));
                case COV -> frame(h.coverage(wid, 0));
                case CVM -> frame(h.coverage(wid, 0, 1));
                case CVF -> frame(h.forgedCoverage(wid, 0));
                case STH -> h.post(new FullChainWatch.PerWatchEnded(framesOn, topo()));
                case PZ0 -> frame(h.progress(wid, 0, 0, 0, h.now.get()));
                case BEQ -> {
                    long c = Math.max(0L, h.cursorOf(0));
                    frames(h.base(wid, 0, c, c, "base-live", true));
                }
            }
        }

        private void frame(EdgeFrame f) {
            h.post(new FullChainWatch.Frame(framesOn, f));
        }

        private void frames(List<EdgeFrame> fs) {
            for (EdgeFrame f : fs) {
                frame(f);
            }
        }
    }

    /** A STALE_TOPOLOGY whose oldest vector names topology epoch 2 (RFC 02 W5-9). */
    private static StaleTopologyException topo() {
        return new StaleTopologyException("stale topology", ErrorCode.STALE_TOPOLOGY, "", 2L);
    }

    private static GapUnrecoverableException gap() {
        return new GapUnrecoverableException("forged gap", ErrorCode.GAP_UNRECOVERABLE, "");
    }

    private static Phase phaseOf(String token) {
        return switch (token) {
            case "S0" -> Phase.S0_CONNECTING;
            case "S0b" -> Phase.S0B_READER_LIVE;
            case "S1" -> Phase.S1_AWAIT_CREATED;
            case "S1b" -> Phase.S1B_AWAIT_COVERAGE;
            case "S2" -> Phase.S2_AWAIT_BASE;
            case "S3" -> Phase.S3_STREAMING;
            case "S4" -> Phase.S4_REBOOTSTRAP_PENDING;
            case "S5" -> Phase.S5_BACKOFF;
            case "T1" -> Phase.T1_STALE;
            case "T2" -> Phase.T2_FAILED;
            case "C" -> Phase.C_CLOSED;
            default -> throw new IllegalArgumentException("unknown state " + token);
        };
    }

    private static Map<Phase, String[]> parse() {
        Map<Phase, String[]> rows = new EnumMap<>(Phase.class);
        for (String line : TABLE.strip().split("\n")) {
            String[] cols = line.strip().split("\\s+");
            if (cols[0].equals("#")) {
                for (int i = 1; i < cols.length; i++) {
                    assertEquals(Ev.values()[i - 1].name(), cols[i], "column order");
                }
                continue;
            }
            assertEquals(Ev.values().length + 1, cols.length, "a cell per event in row " + cols[0]);
            String[] cells = new String[Ev.values().length];
            System.arraycopy(cols, 1, cells, 0, cells.length);
            rows.put(phaseOf(cols[0]), cells);
        }
        return rows;
    }
}
