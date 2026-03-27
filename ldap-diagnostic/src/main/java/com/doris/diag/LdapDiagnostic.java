package com.doris.diag;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Standalone LDAP diagnostic tool.
 * Replicates the Doris LDAP authentication flow with per-step timing.
 * <p>
 * Usage:
 *   java -jar ldap-diagnostic.jar --host=... --port=389 --admin-dn=... \
 *     --admin-password=... --user-basedn=... --user-filter="(&(uid={login}))" \
 *     --group-basedn=... --username=testuser --password=testpass
 */
public class LdapDiagnostic {

    private static final Logger LOG = LoggerFactory.getLogger(LdapDiagnostic.class);

    // CLI arguments with defaults
    private static String host = "";
    private static int port = 389;
    private static String adminDn = "";
    private static String adminPassword = "";
    private static String userBaseDn = "";
    private static String userFilter = "(&(uid={login}))";
    private static String groupBaseDn = "";
    private static String groupFilter = "";
    private static String username = "";
    private static String password = "";
    private static long intervalMs = 500;
    private static long slowThresholdMs = 50;
    private static int poolMaxActive = 8;
    private static boolean testOnBorrow = true;
    private static boolean testOnReturn = true;
    private static boolean testWhileIdle = true;
    private static long iterations = -1; // -1 = infinite
    private static int concurrency = 1;
    private static long summaryIntervalS = 30; // print summary every N seconds
    private static long readTimeoutMs = 0;  // 0 = no timeout (replicates Doris FE bug)
    private static long connectTimeoutMs = 0;

    public static void main(String[] args) {
        if (args.length == 0 || hasFlag(args, "--help") || hasFlag(args, "-h")) {
            printHelp();
            return;
        }

        parseArgs(args);

        if (host.isEmpty() || adminDn.isEmpty() || username.isEmpty()) {
            System.err.println("ERROR: --host, --admin-dn, and --username are required.");
            printHelp();
            System.exit(1);
        }

        LOG.info("=== LDAP Diagnostic Tool ===");
        LOG.info("Target: ldap://{}:{}", host, port);
        LOG.info("Admin DN: {}", adminDn);
        LOG.info("User BaseDN: {}", userBaseDn);
        LOG.info("User Filter: {}", userFilter);
        LOG.info("Group BaseDN: {}", groupBaseDn);
        LOG.info("Test User: {}", username);
        LOG.info("Iterations: {}", iterations < 0 ? "infinite (Ctrl+C to stop)" : iterations);
        LOG.info("Interval: {}ms, Slow Threshold: {}ms", intervalMs, slowThresholdMs);
        LOG.info("Pool: maxActive={}, testOnBorrow={}, testOnReturn={}, testWhileIdle={}",
                poolMaxActive, testOnBorrow, testOnReturn, testWhileIdle);
        LOG.info("Concurrency: {}", concurrency);
        LOG.info("Summary Interval: {}s", summaryIntervalS);
        LOG.info("LDAP Read Timeout: {}ms, Connect Timeout: {}ms",
                readTimeoutMs == 0 ? "NONE (bug mode)" : readTimeoutMs,
                connectTimeoutMs == 0 ? "NONE (bug mode)" : connectTimeoutMs);
        LOG.info("============================");

        StatsCollector stats = new StatsCollector();
        stats.setSlowThresholdMs(slowThresholdMs);
        AtomicBoolean running = new AtomicBoolean(true);
        AtomicLong totalIterations = new AtomicLong(0);
        long startTime = System.currentTimeMillis();

        // Register shutdown hook for Ctrl+C summary
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            running.set(false);
            long elapsed = System.currentTimeMillis() - startTime;
            printSummary(stats, totalIterations.get(), elapsed, "FINAL SUMMARY");
        }));

        // Periodic summary printer
        Timer summaryTimer = new Timer("summary-printer", true);
        summaryTimer.scheduleAtFixedRate(new TimerTask() {
            @Override
            public void run() {
                long elapsed = System.currentTimeMillis() - startTime;
                printSummary(stats, totalIterations.get(), elapsed, "PERIODIC SUMMARY");
            }
        }, summaryIntervalS * 1000, summaryIntervalS * 1000);

        // Initialize client(s)
        DiagLdapClient[] clients = new DiagLdapClient[concurrency];
        for (int i = 0; i < concurrency; i++) {
            clients[i] = new DiagLdapClient(host, port, adminDn, adminPassword,
                    userBaseDn, userFilter, groupBaseDn, groupFilter,
                    poolMaxActive, testOnBorrow, testOnReturn, testWhileIdle,
                    slowThresholdMs, readTimeoutMs, connectTimeoutMs);
            clients[i].init();
        }

        if (concurrency == 1) {
            // Single-threaded mode
            long iterNum = 0;
            while (running.get()) {
                iterNum++;
                if (iterations > 0 && iterNum > iterations) break;

                LOG.info("=== Iteration {}{} ===", iterNum, iterations > 0 ? "/" + iterations : "");
                try {
                    clients[0].runIteration(iterNum, username, password, stats);
                } catch (Exception e) {
                    LOG.error("Iteration {} failed: {}", iterNum, e.getMessage(), e);
                }
                totalIterations.set(iterNum);

                if (running.get() && (iterations < 0 || iterNum < iterations)) {
                    try {
                        Thread.sleep(intervalMs);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        } else {
            // Multi-threaded mode
            ExecutorService executor = Executors.newFixedThreadPool(concurrency);
            CountDownLatch latch = new CountDownLatch(concurrency);

            for (int t = 0; t < concurrency; t++) {
                final int threadId = t;
                final DiagLdapClient client = clients[t];
                executor.submit(() -> {
                    try {
                        while (running.get()) {
                            long globalIter = totalIterations.incrementAndGet();
                            if (iterations > 0 && globalIter > iterations) break;

                            LOG.info("[T{}] === Iteration {} ===", threadId, globalIter);
                            try {
                                client.runIteration(globalIter, username, password, stats);
                            } catch (Exception e) {
                                LOG.error("[T{}] Iteration failed: {}", threadId, e.getMessage());
                            }

                            if (running.get() && (iterations < 0 || totalIterations.get() < iterations)) {
                                try {
                                    Thread.sleep(intervalMs);
                                } catch (InterruptedException ie) {
                                    Thread.currentThread().interrupt();
                                    break;
                                }
                            }
                        }
                    } finally {
                        latch.countDown();
                    }
                });
            }

            try {
                latch.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            executor.shutdownNow();
        }

        // If we finish naturally (not via Ctrl+C), print summary
        summaryTimer.cancel();
        if (iterations > 0) {
            long elapsed = System.currentTimeMillis() - startTime;
            printSummary(stats, totalIterations.get(), elapsed, "FINAL SUMMARY");
        }
    }

    private static void printSummary(StatsCollector stats, long totalIters, long elapsedMs, String label) {
        long elapsedSec = elapsedMs / 1000;
        long minutes = elapsedSec / 60;
        long seconds = elapsedSec % 60;

        System.out.println();
        System.out.printf("========== %s (%d iterations, %dm %ds) ==========%n", label,
                totalIters, minutes, seconds);
        System.out.printf("  success: %d, failed: %d, auth_fail: %d%n",
                stats.getSuccessCount(), stats.getFailedCount(), stats.getAuthFailCount());
        System.out.printf("%-28s %6s %6s %6s %6s %6s %6s%n",
                "", "avg", "p50", "p95", "p99", "max", "slow%");
        System.out.println("-----------------------------------------------------------------------");

        Map<String, long[]> allStats = stats.computeStats();
        for (Map.Entry<String, long[]> entry : allStats.entrySet()) {
            String step = entry.getKey();
            long[] s = entry.getValue();
            // s = [avg, p50, p95, p99, max, slowCount, totalCount]
            double slowPct = s[6] > 0 ? (s[5] * 100.0 / s[6]) : 0;
            String warn = slowPct > 3.0 ? "  ⚠️" : "";
            System.out.printf("%-28s %4dms %4dms %4dms %4dms %4dms %5.1f%%%s%n",
                    step, s[0], s[1], s[2], s[3], s[4], slowPct, warn);
        }
        System.out.println("=======================================================================");
        System.out.println();
    }

    private static void printHelp() {
        System.out.println("LDAP Diagnostic Tool - Replicates Doris LDAP Auth Flow");
        System.out.println();
        System.out.println("Usage: java -jar ldap-diagnostic.jar [options]");
        System.out.println();
        System.out.println("Required:");
        System.out.println("  --host=<host>             LDAP server hostname or IP");
        System.out.println("  --admin-dn=<dn>           Admin bind DN");
        System.out.println("  --admin-password=<pwd>    Admin bind password");
        System.out.println("  --username=<user>          Test user login name");
        System.out.println("  --password=<pwd>           Test user password");
        System.out.println("  --user-basedn=<dn>         User search base DN");
        System.out.println();
        System.out.println("Optional:");
        System.out.println("  --port=<port>              LDAP port (default: 389)");
        System.out.println("  --user-filter=<filter>     User filter (default: (&(uid={login})))");
        System.out.println("  --group-basedn=<dn>        Group search base DN (default: empty)");
        System.out.println("  --group-filter=<filter>     Group filter, e.g. (memberUid={login}) (default: member=userDn)");
        System.out.println("  --iterations=<N>           Total iterations across all threads, -1 for infinite (default: -1)");
        System.out.println("  --interval-ms=<ms>         Interval between iterations (default: 500)");
        System.out.println("  --slow-threshold-ms=<ms>   Slow threshold per step (default: 50)");
        System.out.println("  --pool-max-active=<N>      Connection pool max active (default: 8)");
        System.out.println("  --test-on-borrow=<bool>    Pool test on borrow (default: true)");
        System.out.println("  --test-on-return=<bool>    Pool test on return (default: true)");
        System.out.println("  --test-while-idle=<bool>   Pool test while idle (default: true)");
        System.out.println("  --concurrency=<N>          Number of concurrent threads (default: 1)");
        System.out.println("  --summary-interval-s=<N>   Print summary every N seconds (default: 30)");
        System.out.println("  --read-timeout-ms=<ms>     LDAP read timeout, 0=none/bug-mode (default: 0)");
        System.out.println("  --connect-timeout-ms=<ms>  LDAP connect timeout, 0=none/bug-mode (default: 0)");
        System.out.println("  --help, -h                 Show this help");
    }

    private static void parseArgs(String[] args) {
        for (String arg : args) {
            if (!arg.startsWith("--")) continue;
            String[] kv = arg.substring(2).split("=", 2);
            if (kv.length < 2) continue;
            String key = kv[0];
            String val = kv[1];
            switch (key) {
                case "host": host = val; break;
                case "port": port = Integer.parseInt(val); break;
                case "admin-dn": adminDn = val; break;
                case "admin-password": adminPassword = val; break;
                case "user-basedn": userBaseDn = val; break;
                case "user-filter": userFilter = val; break;
                case "group-basedn": groupBaseDn = val; break;
                case "group-filter": groupFilter = val; break;
                case "username": username = val; break;
                case "password": password = val; break;
                case "iterations": iterations = Long.parseLong(val); break;
                case "interval-ms": intervalMs = Long.parseLong(val); break;
                case "slow-threshold-ms": slowThresholdMs = Long.parseLong(val); break;
                case "pool-max-active": poolMaxActive = Integer.parseInt(val); break;
                case "test-on-borrow": testOnBorrow = Boolean.parseBoolean(val); break;
                case "test-on-return": testOnReturn = Boolean.parseBoolean(val); break;
                case "test-while-idle": testWhileIdle = Boolean.parseBoolean(val); break;
                case "concurrency": concurrency = Integer.parseInt(val); break;
                case "summary-interval-s": summaryIntervalS = Long.parseLong(val); break;
                case "read-timeout-ms": readTimeoutMs = Long.parseLong(val); break;
                case "connect-timeout-ms": connectTimeoutMs = Long.parseLong(val); break;
                default:
                    System.err.println("Unknown option: --" + key);
                    break;
            }
        }
    }

    private static boolean hasFlag(String[] args, String flag) {
        for (String arg : args) {
            if (arg.equals(flag)) return true;
        }
        return false;
    }
}
