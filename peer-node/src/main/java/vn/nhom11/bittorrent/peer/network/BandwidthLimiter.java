package vn.nhom11.bittorrent.peer.network;

import java.util.concurrent.TimeUnit;

/**
 * Simple shared upload bandwidth limiter for a single server or peer node.
 * Simulates a realistic per-node upload capacity (bytes/second) on localhost
 * so Client-Server bottleneck vs. P2P scalability can be measured accurately.
 */
public final class BandwidthLimiter {
    private final long bytesPerSecond;
    private long nextFreeNanos;

    public BandwidthLimiter(long bytesPerSecond) {
        if (bytesPerSecond <= 0) throw new IllegalArgumentException("bytesPerSecond must be > 0");
        this.bytesPerSecond = bytesPerSecond;
        this.nextFreeNanos = System.nanoTime();
    }

    public static BandwidthLimiter unlimited() {
        return null;
    }

    public void acquire(int bytes) throws InterruptedException {
        if (bytes <= 0) return;
        long waitNanos;
        synchronized (this) {
            long now = System.nanoTime();
            long start = Math.max(now, nextFreeNanos);
            long durationNanos = (bytes * 1_000_000_000L) / bytesPerSecond;
            nextFreeNanos = start + durationNanos;
            waitNanos = start - now + durationNanos;
        }
        if (waitNanos > 0) {
            TimeUnit.NANOSECONDS.sleep(waitNanos);
        }
    }
}
