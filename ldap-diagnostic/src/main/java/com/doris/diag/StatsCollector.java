package com.doris.diag;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Collects per-step timing data and computes percentile statistics.
 * Uses a fixed-size circular buffer to avoid unbounded memory growth.
 */
public class StatsCollector {

    // Fixed-size circular buffer per step (default 10000 samples)
    private static final int DEFAULT_BUFFER_SIZE = 10000;

    private final int bufferSize;
    private final ConcurrentHashMap<String, CircularBuffer> data = new ConcurrentHashMap<>();
    private final AtomicLong successCount = new AtomicLong(0);
    private final AtomicLong failedCount = new AtomicLong(0);
    private final AtomicLong authFailCount = new AtomicLong(0);

    private volatile long slowThresholdMs = 50;

    // Ordered list of step names for consistent output
    private static final String[] STEP_ORDER = {
        "dns_resolve",
        "tcp_ping",
        "doesUserExist.getUserDn",
        "userInfo.getUserDn",
        "getGroups.getUserDn",
        "getGroups.searchGroups",
        "checkPassword.tcp_connect",
        "checkPassword.ldap_bind",
        "TOTAL"
    };

    public StatsCollector() {
        this(DEFAULT_BUFFER_SIZE);
    }

    public StatsCollector(int bufferSize) {
        this.bufferSize = bufferSize;
    }

    public void setSlowThresholdMs(long slowThresholdMs) {
        this.slowThresholdMs = slowThresholdMs;
    }

    public void record(String step, long elapsedMs) {
        data.computeIfAbsent(step, k -> new CircularBuffer(bufferSize)).add(elapsedMs);
    }

    public void recordSuccess() { successCount.incrementAndGet(); }
    public void recordFailed() { failedCount.incrementAndGet(); }
    public void recordAuthFail() { authFailCount.incrementAndGet(); }

    public long getSuccessCount() { return successCount.get(); }
    public long getFailedCount() { return failedCount.get(); }
    public long getAuthFailCount() { return authFailCount.get(); }

    public Map<String, long[]> computeStats() {
        // Returns ordered map: step -> [avg, p50, p95, p99, max, slowCount, totalCount]
        Map<String, long[]> result = new LinkedHashMap<>();
        long threshold = this.slowThresholdMs;
        for (String step : STEP_ORDER) {
            CircularBuffer buf = data.get(step);
            if (buf == null) {
                continue;
            }
            long[] sorted = buf.getSorted();
            if (sorted.length == 0) continue;

            long avg = Arrays.stream(sorted).sum() / sorted.length;
            long p50 = percentile(sorted, 50);
            long p95 = percentile(sorted, 95);
            long p99 = percentile(sorted, 99);
            long max = sorted[sorted.length - 1];
            long slowCount = Arrays.stream(sorted).filter(v -> v > threshold).count();
            result.put(step, new long[]{avg, p50, p95, p99, max, slowCount, sorted.length});
        }
        return result;
    }

    private static long percentile(long[] sorted, int p) {
        if (sorted.length == 0) return 0;
        int index = (int) Math.ceil(p / 100.0 * sorted.length) - 1;
        return sorted[Math.max(0, Math.min(index, sorted.length - 1))];
    }

    /**
     * Fixed-size circular buffer. Once full, oldest samples are overwritten.
     * Thread-safe via synchronized.
     */
    static class CircularBuffer {
        private final long[] buffer;
        private int head = 0;
        private int count = 0;

        CircularBuffer(int size) {
            this.buffer = new long[size];
        }

        synchronized void add(long value) {
            buffer[head] = value;
            head = (head + 1) % buffer.length;
            if (count < buffer.length) {
                count++;
            }
        }

        synchronized long[] getSorted() {
            long[] copy = new long[count];
            if (count < buffer.length) {
                System.arraycopy(buffer, 0, copy, 0, count);
            } else {
                // Buffer is full, copy from head (oldest) to end, then 0 to head
                int tailLen = buffer.length - head;
                System.arraycopy(buffer, head, copy, 0, tailLen);
                System.arraycopy(buffer, 0, copy, tailLen, head);
            }
            Arrays.sort(copy);
            return copy;
        }
    }
}
