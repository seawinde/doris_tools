package com.doris.diag;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ldap.core.DirContextOperations;
import org.springframework.ldap.core.LdapTemplate;
import org.springframework.ldap.core.support.AbstractContextMapper;
import org.springframework.ldap.core.support.LdapContextSource;
import org.springframework.ldap.pool.factory.PoolingContextSource;
import org.springframework.ldap.pool.validation.DefaultDirContextValidator;
import org.springframework.ldap.query.LdapQueryBuilder;
import org.springframework.ldap.transaction.compensating.manager.TransactionAwareContextSourceProxy;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.Security;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Replicates the Doris LdapClient authentication flow with per-step timing.
 * Each public method records timing data into StatsCollector.
 */
public class DiagLdapClient {

    private static final Logger LOG = LoggerFactory.getLogger(DiagLdapClient.class);

    private final String host;
    private final int port;
    private final String adminDn;
    private final String adminPassword;
    private final String userBaseDn;
    private final String userFilter;
    private final String groupBaseDn;
    private final String groupFilter;
    private final int poolMaxActive;
    private final boolean testOnBorrow;
    private final boolean testOnReturn;
    private final boolean testWhileIdle;
    private final long slowThresholdMs;
    private final long readTimeoutMs;
    private final long connectTimeoutMs;

    private LdapTemplate ldapTemplatePool;
    private LdapTemplate ldapTemplateNoPool;

    public DiagLdapClient(String host, int port, String adminDn, String adminPassword,
                          String userBaseDn, String userFilter, String groupBaseDn,
                          String groupFilter,
                          int poolMaxActive, boolean testOnBorrow, boolean testOnReturn,
                          boolean testWhileIdle, long slowThresholdMs,
                          long readTimeoutMs, long connectTimeoutMs) {
        this.host = host;
        this.port = port;
        this.adminDn = adminDn;
        this.adminPassword = adminPassword;
        this.userBaseDn = userBaseDn;
        this.userFilter = userFilter;
        this.groupBaseDn = groupBaseDn;
        this.groupFilter = groupFilter;
        this.poolMaxActive = poolMaxActive;
        this.testOnBorrow = testOnBorrow;
        this.testOnReturn = testOnReturn;
        this.testWhileIdle = testWhileIdle;
        this.slowThresholdMs = slowThresholdMs;
        this.readTimeoutMs = readTimeoutMs;
        this.connectTimeoutMs = connectTimeoutMs;
    }

    /**
     * Initialize LdapTemplates. Mirrors Doris LdapClient.ClientInfo constructor.
     */
    public void init() {
        // Bypass JVM DNS cache so we measure real DNS resolution each time
        Security.setProperty("networkaddress.cache.ttl", "0");
        Security.setProperty("networkaddress.cache.negative.ttl", "0");

        String url = "ldap://" + host + ":" + port;

        // No-pool template (for checkPassword)
        LdapContextSource noPoolCtx = new LdapContextSource();
        noPoolCtx.setUrl(url);
        noPoolCtx.setUserDn(adminDn);
        noPoolCtx.setPassword(adminPassword);
        if (readTimeoutMs > 0 || connectTimeoutMs > 0) {
            Map<String, Object> env = new HashMap<>();
            if (readTimeoutMs > 0) {
                env.put("com.sun.jndi.ldap.read.timeout", String.valueOf(readTimeoutMs));
            }
            if (connectTimeoutMs > 0) {
                env.put("com.sun.jndi.ldap.connect.timeout", String.valueOf(connectTimeoutMs));
            }
            noPoolCtx.setBaseEnvironmentProperties(env);
        }
        noPoolCtx.afterPropertiesSet();
        ldapTemplateNoPool = new LdapTemplate(noPoolCtx);
        ldapTemplateNoPool.setIgnorePartialResultException(true);

        // Pooled template (for search operations)
        LdapContextSource poolCtx = new LdapContextSource();
        poolCtx.setUrl(url);
        poolCtx.setUserDn(adminDn);
        poolCtx.setPassword(adminPassword);
        poolCtx.setPooled(true);
        if (readTimeoutMs > 0 || connectTimeoutMs > 0) {
            Map<String, Object> env = new HashMap<>();
            if (readTimeoutMs > 0) {
                env.put("com.sun.jndi.ldap.read.timeout", String.valueOf(readTimeoutMs));
            }
            if (connectTimeoutMs > 0) {
                env.put("com.sun.jndi.ldap.connect.timeout", String.valueOf(connectTimeoutMs));
            }
            poolCtx.setBaseEnvironmentProperties(env);
        }
        poolCtx.afterPropertiesSet();

        PoolingContextSource poolingCtx = new PoolingContextSource();
        poolingCtx.setDirContextValidator(new DefaultDirContextValidator());
        poolingCtx.setContextSource(poolCtx);
        poolingCtx.setMaxActive(poolMaxActive);
        poolingCtx.setMaxTotal(-1);
        poolingCtx.setMaxIdle(poolMaxActive);
        poolingCtx.setMaxWait(-1);
        poolingCtx.setMinIdle(0);
        poolingCtx.setWhenExhaustedAction((byte) 1);
        poolingCtx.setTestOnBorrow(testOnBorrow);
        poolingCtx.setTestOnReturn(testOnReturn);
        poolingCtx.setTestWhileIdle(testWhileIdle);

        TransactionAwareContextSourceProxy proxy = new TransactionAwareContextSourceProxy(poolingCtx);
        ldapTemplatePool = new LdapTemplate(proxy);
        ldapTemplatePool.setIgnorePartialResultException(true);

        LOG.info("LdapTemplates initialized: url={}, adminDn={}, poolMaxActive={}, testOnBorrow={}, testOnReturn={}, testWhileIdle={}, readTimeoutMs={}, connectTimeoutMs={}",
                url, adminDn, poolMaxActive, testOnBorrow, testOnReturn, testWhileIdle, readTimeoutMs, connectTimeoutMs);
        if (readTimeoutMs == 0 && connectTimeoutMs == 0) {
            LOG.warn("⚠️  No LDAP read/connect timeout set! This replicates the Doris FE bug — dead connections will hang forever.");
            LOG.warn("   Use --read-timeout-ms=5000 --connect-timeout-ms=3000 to test the fix.");
        }
    }

    /**
     * Run one full diagnostic iteration, matching the Doris LDAP auth flow.
     */
    public void runIteration(long iterNum, String username, String password, StatsCollector stats) {
        long totalStart = System.currentTimeMillis();
        String tag = String.format("#%-6d", iterNum);
        boolean hasFailed = false;
        boolean hasAuthFail = false;

        // --- LOG① dns_resolve ---
        long t0 = System.currentTimeMillis();
        try {
            InetAddress.getByName(host);
        } catch (Exception e) {
            LOG.error("{} | dns_resolve FAILED: {}", tag, e.getMessage());
            hasFailed = true;
        }
        long dnsTime = System.currentTimeMillis() - t0;
        stats.record("dns_resolve", dnsTime);
        logStep(tag, "dns_resolve", dnsTime, "");

        // --- LOG② tcp_ping ---
        t0 = System.currentTimeMillis();
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), 5000);
        } catch (IOException e) {
            LOG.error("{} | tcp_ping FAILED: {}", tag, e.getMessage());
            hasFailed = true;
        }
        long tcpPingTime = System.currentTimeMillis() - t0;
        stats.record("tcp_ping", tcpPingTime);
        logStep(tag, "tcp_ping", tcpPingTime, "baseline");

        // --- LOG③ doesUserExist.getUserDn (pooled search) ---
        t0 = System.currentTimeMillis();
        String userDn1 = null;
        try {
            List<String> dns = pooledSearch(username);
            if (dns != null && !dns.isEmpty()) {
                userDn1 = dns.get(0);
            }
        } catch (Exception e) {
            LOG.error("{} | doesUserExist.getUserDn FAILED: {}", tag, e.getMessage());
            hasFailed = true;
        }
        long step3Time = System.currentTimeMillis() - t0;
        stats.record("doesUserExist.getUserDn", step3Time);
        logStep(tag, "doesUserExist.getUserDn", step3Time, "pool");

        // --- LOG④ userInfo.getUserDn (pooled search — redundant call in Doris) ---
        t0 = System.currentTimeMillis();
        String userDn2 = null;
        try {
            List<String> dns = pooledSearch(username);
            if (dns != null && !dns.isEmpty()) {
                userDn2 = dns.get(0);
            }
        } catch (Exception e) {
            LOG.error("{} | userInfo.getUserDn FAILED: {}", tag, e.getMessage());
            hasFailed = true;
        }
        long step4Time = System.currentTimeMillis() - t0;
        stats.record("userInfo.getUserDn", step4Time);
        logStep(tag, "userInfo.getUserDn", step4Time, "pool");

        // --- LOG⑤ getGroups.getUserDn (pooled search — 3rd call in Doris) ---
        t0 = System.currentTimeMillis();
        String userDn3 = null;
        try {
            List<String> dns = pooledSearch(username);
            if (dns != null && !dns.isEmpty()) {
                userDn3 = dns.get(0);
            }
        } catch (Exception e) {
            LOG.error("{} | getGroups.getUserDn FAILED: {}", tag, e.getMessage());
            hasFailed = true;
        }
        long step5Time = System.currentTimeMillis() - t0;
        stats.record("getGroups.getUserDn", step5Time);
        logStep(tag, "getGroups.getUserDn", step5Time, "pool");

        // --- LOG⑥ getGroups.searchGroups (pooled search for group membership) ---
        t0 = System.currentTimeMillis();
        try {
            if (groupBaseDn != null && !groupBaseDn.isEmpty() && userDn3 != null) {
                if (groupFilter != null && !groupFilter.isEmpty()) {
                    // Custom filter branch (matches Doris ldap_group_filter path)
                    String filter = groupFilter.replace("{login}", username);
                    ldapTemplatePool.search(
                        LdapQueryBuilder.query()
                            .attributes("dn")
                            .base(groupBaseDn)
                            .filter(filter),
                        new AbstractContextMapper<String>() {
                            @Override
                            protected String doMapFromContext(DirContextOperations ctx) {
                                return ctx.getNameInNamespace();
                            }
                        }
                    );
                } else {
                    // Standard LDAP using member attribute
                    ldapTemplatePool.search(
                        LdapQueryBuilder.query()
                            .base(groupBaseDn)
                            .where("member").is(userDn3),
                        new AbstractContextMapper<String>() {
                            @Override
                            protected String doMapFromContext(DirContextOperations ctx) {
                                return ctx.getNameInNamespace();
                            }
                        }
                    );
                }
            }
        } catch (Exception e) {
            LOG.error("{} | getGroups.searchGroups FAILED: {}", tag, e.getMessage());
            hasFailed = true;
        }
        long step6Time = System.currentTimeMillis() - t0;
        stats.record("getGroups.searchGroups", step6Time);
        logStep(tag, "getGroups.searchGroups", step6Time, "pool");

        // --- LOG⑦ checkPassword.tcp_connect (new TCP connection, no pool) ---
        t0 = System.currentTimeMillis();
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), 5000);
        } catch (IOException e) {
            LOG.error("{} | checkPassword.tcp_connect FAILED: {}", tag, e.getMessage());
            hasFailed = true;
        }
        long tcpConnTime = System.currentTimeMillis() - t0;
        stats.record("checkPassword.tcp_connect", tcpConnTime);
        logStep(tag, "checkPassword.tcp_connect", tcpConnTime, "no-pool");

        // --- LOG⑧ checkPassword.ldap_bind (authenticate with user credentials) ---
        t0 = System.currentTimeMillis();
        boolean authSuccess = false;
        try {
            ldapTemplateNoPool.authenticate(
                LdapQueryBuilder.query()
                    .base(userBaseDn)
                    .filter(resolveFilter(userFilter, username)),
                password
            );
            authSuccess = true;
        } catch (Exception e) {
            LOG.warn("{} | checkPassword.ldap_bind FAILED: {}", tag, e.getMessage());
            hasAuthFail = true;
        }
        long bindTime = System.currentTimeMillis() - t0;
        stats.record("checkPassword.ldap_bind", bindTime);
        logStep(tag, "checkPassword.ldap_bind", bindTime, "no-pool" + (authSuccess ? "" : " AUTH_FAIL"));

        // --- TOTAL ---
        long totalTime = System.currentTimeMillis() - totalStart;
        stats.record("TOTAL", totalTime);
        logStep(tag, "TOTAL", totalTime, "");

        // Record success/failure
        if (hasFailed) {
            stats.recordFailed();
        } else if (hasAuthFail) {
            stats.recordAuthFail();
        } else {
            stats.recordSuccess();
        }
    }

    private List<String> pooledSearch(String username) {
        return ldapTemplatePool.search(
            LdapQueryBuilder.query()
                .base(userBaseDn)
                .filter(resolveFilter(userFilter, username)),
            new AbstractContextMapper<String>() {
                @Override
                protected String doMapFromContext(DirContextOperations ctx) {
                    return ctx.getNameInNamespace();
                }
            }
        );
    }

    private String resolveFilter(String filter, String username) {
        return filter.replaceAll("\\{login}", username);
    }

    private void logStep(String tag, String step, long elapsedMs, String extra) {
        String slowMark = "";
        if (elapsedMs > slowThresholdMs * 4) {
            slowMark = " \uD83D\uDD34 VERY SLOW";
        } else if (elapsedMs > slowThresholdMs) {
            slowMark = " ⚠️ SLOW";
        }
        LOG.info("{} | {}{} : {}ms | {}{}",
                tag,
                padRight(step, 28),
                "",
                padLeft(String.valueOf(elapsedMs), 6),
                extra,
                slowMark);
    }

    private static String padRight(String s, int n) {
        return String.format("%-" + n + "s", s);
    }

    private static String padLeft(String s, int n) {
        return String.format("%" + n + "s", s);
    }
}
