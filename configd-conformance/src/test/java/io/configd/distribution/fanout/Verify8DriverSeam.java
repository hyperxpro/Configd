package io.configd.distribution.fanout;

import java.lang.reflect.Field;
import java.util.Map;

/**
 * Verification round 8: the session-thread seam of {@link FanOutConnectionDriver} ({@code drainInboundCommands} and
 * {@code sweep}, package-private), opened to the end-to-end model in {@code io.configd.client.edge}, which drives a
 * real client over a real driver on one thread.
 */
public final class Verify8DriverSeam {

    private Verify8DriverSeam() {
    }

    public static boolean drain(FanOutConnectionDriver driver) {
        return driver.drainInboundCommands();
    }

    public static void sweep(FanOutConnectionDriver driver, long nowMillis) {
        driver.sweep(nowMillis);
    }

    /** True once a shard core reached CLOSED: the session loop then returns and tears the connection down. */
    @SuppressWarnings("unchecked")
    public static boolean anyCoreClosed(FanOutConnectionDriver driver) {
        try {
            Field f = FanOutConnectionDriver.class.getDeclaredField("cores");
            f.setAccessible(true);
            for (FanOutSessionCore c : ((Map<Integer, FanOutSessionCore>) f.get(driver)).values()) {
                if (c.state() == FanOutSessionCore.SessionState.CLOSED) {
                    return true;
                }
            }
            return false;
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    /** Debugging aid: each shard core's state and cursor, and how many bases its sink still owes. */
    @SuppressWarnings("unchecked")
    public static String describe(FanOutConnectionDriver driver) {
        try {
            Field cf = FanOutConnectionDriver.class.getDeclaredField("cores");
            cf.setAccessible(true);
            Field sf = FanOutConnectionDriver.class.getDeclaredField("sinks");
            sf.setAccessible(true);
            Field of = WatchMultiplexSink.class.getDeclaredField("owedBases");
            of.setAccessible(true);
            StringBuilder b = new StringBuilder();
            Map<Integer, FanOutSessionCore> cores = (Map<Integer, FanOutSessionCore>) cf.get(driver);
            Map<Integer, WatchMultiplexSink> sinks = (Map<Integer, WatchMultiplexSink>) sf.get(driver);
            for (Map.Entry<Integer, FanOutSessionCore> e : cores.entrySet()) {
                b.append(" g").append(e.getKey()).append('=').append(e.getValue().state()).append('@')
                        .append(e.getValue().cursor()).append(" owed=")
                        .append(((java.util.Collection<?>) of.get(sinks.get(e.getKey()))).size());
                for (Object ob : (java.util.Collection<?>) of.get(sinks.get(e.getKey()))) {
                    b.append(" [");
                    for (String n : new String[]{"entry", "seq", "beginSent", "nextChunk", "chunks"}) {
                        Field x = ob.getClass().getDeclaredField(n);
                        x.setAccessible(true);
                        Object v = x.get(ob);
                        if (v instanceof WatchRegistry.WatchEntry we) {
                            v = "watch " + we.watchId() + (driverRegistryHas(driver, we) ? "" : " (gone)");
                        } else if (v instanceof java.util.List<?> l) {
                            v = l.size() + " chunks";
                        }
                        b.append(n).append('=').append(v).append(' ');
                    }
                    b.append(']');
                }
            }
            return b.toString();
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static boolean driverRegistryHas(FanOutConnectionDriver driver, WatchRegistry.WatchEntry we)
            throws ReflectiveOperationException {
        Field rf = FanOutConnectionDriver.class.getDeclaredField("watchRegistry");
        rf.setAccessible(true);
        return ((WatchRegistry) rf.get(driver)).get(we.watchId()) == we;
    }

    /** The number of demotions the driver's cores went through (coverage accounting only). */
    @SuppressWarnings("unchecked")
    public static int demotions(FanOutConnectionDriver driver) {
        try {
            Field f = FanOutConnectionDriver.class.getDeclaredField("cores");
            f.setAccessible(true);
            int n = 0;
            for (FanOutSessionCore c : ((Map<Integer, FanOutSessionCore>) f.get(driver)).values()) {
                n += c.demotionCount();
            }
            return n;
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }
}
