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
