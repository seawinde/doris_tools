# Doris LDAP 认证偶发慢排查指南

## 1. 问题背景

Doris 使用 LDAP 认证时，偶发出现 `select 1` 慢的现象。LDAP 相关的 cache 都未开启（`ldap_user_cache_timeout_s` 过期或手动刷新），每次认证都会直接访问 LDAP server。

---

## 2. Doris LDAP 认证完整流程

一次 LDAP 认证涉及以下源码文件：

- `LdapAuthenticator.java` — 认证入口
- `LdapManager.java` — 用户信息管理 + 缓存
- `LdapClient.java` — 底层 LDAP 操作

### 2.1 调用链全景

```
用户发送 select 1
    ↓
MysqlProto.negotiate()
    ↓
LdapAuthenticator.canDeal(qualifiedUser)                    ← 判断是否走 LDAP
  └→ LdapManager.doesUserExist(fullName)
       └→ LdapManager.getUserInfo(fullName)
            └→ LdapManager.getUserInfoAndUpdateCache(fullName)
                 ├→ LdapClient.doesUserExist(userName)       ← ① getUserDn (pooled search)
                 └→ LdapManager.getLdapGroupsRoles(userName)
                      ├→ LdapClient.getGroups(userName)
                      │    ├→ LdapClient.getUserDn(userName)  ← ② getUserDn (pooled search, 冗余)
                      │    └→ LdapClient.getDn(groupQuery)    ← ③ searchGroups (pooled search)
                      └→ (构建角色)
    ↓
LdapAuthenticator.internalAuthenticate(password, user, ip)  ← 实际认证
  └→ LdapManager.checkUserPasswd(fullName, password)
       └→ LdapManager.getUserInfo(fullName)                 ← 再次触发上面的流程（如缓存未命中）
       └→ LdapClient.checkPassword(userName, password)      ← ④ authenticate (NO pool, 新建连接!)
```

### 2.2 核心操作及源码位置

| 步骤 | 操作 | 连接方式 | 源码位置 |
|------|------|---------|---------|
| ① doesUserExist → getUserDn | LDAP search 查用户 DN | **连接池** | `LdapClient.java:132-141` → `getUserDn:195-209` → `getDn:212-229` |
| ② getGroups → getUserDn | LDAP search 再查一次用户 DN（冗余） | **连接池** | `LdapClient.java:162` |
| ③ getGroups → searchGroups | LDAP search 查组成员 | **连接池** | `LdapClient.java:170-178` |
| ④ checkPassword → authenticate | LDAP bind 验证密码 | **无连接池** | `LdapClient.java:143-154` |

> **关键发现**：一次认证至少 **4 次 LDAP 网络请求**，其中 `getUserDn` 被调用了 2-3 次。`checkPassword` 不走连接池，每次新建 TCP 连接。

---

## 3. 连接池配置详解

Doris 使用 Spring LDAP 的 `PoolingContextSource`（底层 commons-pool 1.5.1）管理 LDAP 连接。

### 3.1 两种 LdapTemplate

| | `ldapTemplatePool` | `ldapTemplateNoPool` |
|--|--|--|
| 连接方式 | `PoolingContextSource` 连接池 | 普通 `LdapContextSource` |
| 绑定身份 | admin 账号（固定） | 待验证的用户（每次不同） |
| 用于 | search（查 DN、查组） | authenticate（验证密码） |
| 连接复用 | ✅ 复用 | ❌ 每次新建 |

源码位置：`LdapClient.java` 第 66-106 行。

### 3.2 连接池参数（默认值）

```properties
ldap_pool_max_active     = 8      # 最大活跃连接数
ldap_pool_max_total      = -1     # 总连接数（-1 = 无限）
ldap_pool_max_idle       = 8      # 最大空闲连接数
ldap_pool_min_idle       = 0      # 最小空闲连接数
ldap_pool_max_wait       = -1     # 等待连接的最大时间（-1 = 无限等待！）
ldap_pool_when_exhausted = 1      # 耗尽时等待
ldap_pool_test_on_borrow = true   # 借出时验证
ldap_pool_test_on_return = true   # 归还时验证
ldap_pool_test_while_idle = true  # 空闲时验证（实际无效，见下文）
```

### 3.3 连接验证参数说明

| 参数 | 含义 | 影响 |
|------|------|------|
| `test_on_borrow=true` | 从池中取连接时，先发一次 LDAP 请求验证连接是否存活 | 每次操作多 1 次网络往返 |
| `test_on_return=true` | 归还连接时，也验证一次 | 每次操作再多 1 次网络往返 |
| `test_while_idle=true` | 后台线程定期检查空闲连接 | **实际无效**，因为 Doris 未设置 `timeBetweenEvictionRunsMillis`，Evictor 线程不会启动 |

> **结论**：三个全开时，一次 pooled 操作 = 实际请求 + borrow 验证 + return 验证 = **3 次网络往返**。建议关闭 `test_on_return`。

---

## 4. 偶发慢的可能原因

| 可能性 | 原因 | 特征 |
|--------|------|------|
| **checkPassword 新建连接慢** | 不走连接池，每次 TCP 三次握手 + LDAP bind | 仅 checkPassword 步骤慢 |
| **连接池耗尽** | `max_active=8` + `max_wait=-1` 无限等待 | 并发高峰时所有步骤变慢 |
| **LDAP server 处理慢** | server 端 GC、慢查询、锁等 | bind 或 search 操作本身耗时高 |
| **DNS 解析偶发慢** | `ldap_host` 配置为域名 | 第一步 DNS 解析耗时高 |
| **网络抖动** | 网络层丢包、延迟波动 | 所有步骤同步变慢 |
| **连接池验证开销** | `test_on_borrow` + `test_on_return` 额外请求 | 稳定的额外延迟（放大器而非根因） |

---

## 5. 诊断工具使用

### 5.1 构建

```bash
cd tools/ldap-diagnostic
mvn clean package
```

生成 fat JAR：`target/ldap-diagnostic-1.0-SNAPSHOT.jar`

### 5.2 运行

```bash
java -jar ldap-diagnostic-1.0-SNAPSHOT.jar \
  --host=ldap.example.com \
  --port=389 \
  --admin-dn="cn=admin,dc=example,dc=com" \
  --admin-password="xxx" \
  --user-basedn="ou=people,dc=example,dc=com" \
  --user-filter="(&(uid={login}))" \
  --group-basedn="ou=group,dc=example,dc=com" \
  --username=testuser \
  --password=testpass \
  --interval-ms=500 \
  --slow-threshold-ms=50
```

默认**无限循环**，Ctrl+C 停止后输出汇总报告。

### 5.3 诊断日志点（8 个）

```
[15:10:01.100] #42 | dns_resolve                :    0ms |           ← DNS 解析
[15:10:01.101] #42 | tcp_ping                   :    1ms | baseline  ← TCP 连接基线
[15:10:01.103] #42 | doesUserExist.getUserDn     :    2ms | pool     ← ① pooled search
[15:10:01.104] #42 | userInfo.getUserDn          :    1ms | pool     ← ② pooled search (冗余)
[15:10:01.105] #42 | getGroups.getUserDn         :    1ms | pool     ← ③ pooled search (第3次)
[15:10:01.109] #42 | getGroups.searchGroups      :    4ms | pool     ← ④ pooled search 查组
[15:10:01.154] #42 | checkPassword.tcp_connect   :   45ms | no-pool  ← 新建 TCP 连接
[15:10:01.194] #42 | checkPassword.ldap_bind     :   40ms | no-pool  ← LDAP bind 验证密码
[15:10:01.194] #42 | TOTAL                       :   94ms | ⚠️
```

### 5.4 汇总报告

Ctrl+C 退出时自动输出：

```
========== SUMMARY (2847 iterations, 23m 45s) ==========
                       avg     p50     p95     p99     max   slow%
dns_resolve            0ms     0ms     0ms     0ms     1ms    0.0%
tcp_ping               1ms     1ms     2ms     3ms     5ms    0.0%
doesUserExist          2ms     1ms     3ms    15ms   120ms    0.2%
getUserDn(info)        1ms     1ms     2ms     8ms    95ms    0.1%
getUserDn(grp)         1ms     1ms     2ms     9ms    88ms    0.1%
searchGroups           3ms     2ms     5ms    18ms   105ms    0.3%
checkPwd.tcp_conn     10ms     3ms    30ms   150ms   280ms    3.2%  ⚠️
checkPwd.ldap_bind     5ms     3ms    12ms    60ms   120ms    1.5%
TOTAL                 23ms    12ms    54ms   263ms   814ms    5.1%
```

---

## 6. 排查决策树

根据汇总报告中的 p99/max/slow% 对照：

| 异常指标 | 根因判断 | 进一步排查 |
|---------|---------|-----------|
| `dns_resolve` p99 高 | **DNS 服务器不稳定** | 改用 IP 配置 `--host`，或检查 `/etc/resolv.conf` |
| `tcp_ping` p99 高 | **网络层不稳定** | `ping`、`mtr`、检查防火墙/安全组 |
| `tcp_ping` 正常，`checkPwd.tcp_conn` p99 高 | **LDAP server accept 队列拥塞** | 检查 server 端 `ss -ltn` backlog |
| `checkPwd.ldap_bind` p99 高 | **LDAP server 认证处理慢** | 检查认证后端（AD/数据库）、server 端日志 |
| pooled search（①②③④）p99 高 | **LDAP server 查询处理慢** | 检查 LDAP 索引、baseDN/filter 命中情况 |
| pooled search 偶发慢且 `tcp_ping` 同时慢 | **网络层问题** | 非 server 问题，排查网络链路 |
| 并发模式下 pooled search 全部慢 | **连接池耗尽** | 调大 `--pool-max-active` 重测 |

### 典型场景

**场景 A：LDAP server 认证慢**
```
tcp_ping:          p99=2ms     ✅ 网络正常
checkPwd.tcp_conn: p99=3ms     ✅ 连接建立正常
checkPwd.ldap_bind: p99=180ms  ❌ → LDAP server 认证后端慢
```

**场景 B：网络抖动**
```
tcp_ping:          p99=150ms   ❌ 网络本身慢
checkPwd.tcp_conn: p99=160ms   ❌ 与 tcp_ping 同步慢
checkPwd.ldap_bind: p99=5ms    ✅
```

**场景 C：DNS 问题**
```
dns_resolve:       p99=200ms   ❌ DNS 偶发慢
tcp_ping:          p99=2ms     ✅ 解析完后网络正常
```

**场景 D：连接池耗尽（并发场景）**
```
tcp_ping:          p99=2ms     ✅
pooled search:     p99=500ms   ❌ 仅并发模式出现 → max_active 不够
```

---

## 7. 优化建议

| 优化项 | 说明 |
|--------|------|
| 开启 user cache | `ldap_user_cache_timeout_s=300`，减少对 LDAP server 的请求次数 |
| 关闭 `test_on_return` | `ldap_pool_test_on_return=false`，每次操作减少 1 次网络往返 |
| 调大连接池 | `ldap_pool_max_active=32`，避免高并发时排队 |
| 设置 `max_wait` | `ldap_pool_max_wait=5000`，避免连接池耗尽时无限等待 |
| 用 IP 配置 host | 避免 DNS 解析抖动 |
