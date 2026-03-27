# LDAP 诊断工具使用手册

## 简介

独立 JAR 工具，用于测试 LDAP server 性能是否存在偶发慢的问题。完全复制 Doris 的 LDAP 认证流程，对每一步操作计时，无限循环运行，定时输出统计报告。

## 环境要求

- JDK 8+
- 网络能访问 LDAP server

## 运行命令

```bash
java -jar ldap-diagnostic-1.0-SNAPSHOT.jar \
  --host=192.168.1.28 \                       # LDAP server 地址
  --port=389 \                                 # LDAP 端口
  --admin-dn="cn=admin,dc=example,dc=com" \    # LDAP 管理员 DN（用于 search 操作）
  --admin-password="0109QWe" \                 # LDAP 管理员密码
  --user-basedn="ou=People,dc=example,dc=com" \ # 用户搜索的 base DN
  --user-filter="(&(uid={login}))" \           # 用户搜索过滤器，{login} 会被替换为用户名
  --group-basedn="ou=Groups,dc=example,dc=com" \ # 组搜索的 base DN
  --username=dorisuser6 \                      # 测试用户名（LDAP 中的真实用户）
  --password="0109qwe" \                       # 测试用户的密码
  --interval-ms=500 \                          # 每轮测试间隔（毫秒）
  --slow-threshold-ms=50 \                     # 单步慢阈值（毫秒），超过标记 ⚠️
  --summary-interval-s=10                      # 每隔多少秒打印一次汇总报告
```

> 默认无限循环运行，按 **Ctrl+C** 停止，停止后输出最终汇总报告。

## 全部参数说明

| 参数 | 必填 | 默认值 | 说明 |
|------|------|--------|------|
| `--host` | ✅ | | LDAP server 地址（IP 或域名） |
| `--port` | | 389 | LDAP 端口 |
| `--admin-dn` | ✅ | | LDAP 管理员 DN |
| `--admin-password` | ✅ | | LDAP 管理员密码 |
| `--user-basedn` | ✅ | | 用户搜索 base DN |
| `--user-filter` | | `(&(uid={login}))` | 用户搜索过滤器 |
| `--group-basedn` | | 空 | 组搜索 base DN，为空则跳过组查询 |
| `--username` | ✅ | | 测试用户名 |
| `--password` | ✅ | | 测试用户密码 |
| `--interval-ms` | | 500 | 每轮间隔（ms） |
| `--slow-threshold-ms` | | 50 | 单步慢阈值（ms） |
| `--summary-interval-s` | | 30 | 汇总报告打印间隔（秒） |
| `--pool-max-active` | | 8 | 连接池最大活跃连接数 |
| `--test-on-borrow` | | true | 从连接池取连接时是否验证 |
| `--test-on-return` | | true | 归还连接时是否验证 |
| `--concurrency` | | 1 | 并发线程数（模拟并发登录） |
| `--iterations` | | -1 | 迭代次数，-1 = 无限 |

## 输出说明

### 每轮日志

```
[15:10:01.100] #42 | dns_resolve                :    0ms |           ← DNS 解析耗时
[15:10:01.101] #42 | tcp_ping                   :    1ms | baseline  ← TCP 连接基线（纯网络延迟）
[15:10:01.103] #42 | doesUserExist.getUserDn     :    2ms | pool     ← 查用户 DN（连接池）
[15:10:01.104] #42 | userInfo.getUserDn          :    1ms | pool     ← 再查一次用户 DN（连接池）
[15:10:01.105] #42 | getGroups.getUserDn         :    1ms | pool     ← 获取组前再查用户 DN（连接池）
[15:10:01.109] #42 | getGroups.searchGroups      :    4ms | pool     ← 查用户所属组（连接池）
[15:10:01.113] #42 | checkPassword.tcp_connect   :    4ms | no-pool  ← 新建 TCP 连接（不走连接池）
[15:10:01.131] #42 | checkPassword.ldap_bind     :   18ms | no-pool  ← LDAP bind 验证密码
[15:10:01.131] #42 | TOTAL                       :   31ms |
```

- `pool` = 使用连接池中的连接（复用，速度快）
- `no-pool` = 每次新建连接（模拟密码验证）
- `⚠️ SLOW` = 单步超过 `--slow-threshold-ms`
- `AUTH_FAIL` = 密码验证失败（不影响耗时诊断）

### 汇总报告

```
========== FINAL SUMMARY (92 iterations, 0m 53s) ==========
  success: 92, failed: 0, auth_fail: 0          ← 成功/失败/认证失败计数
                                avg    p50    p95    p99    max  slow%
-----------------------------------------------------------------------
dns_resolve                     0ms    0ms    0ms    1ms    1ms   0.0%
tcp_ping                        4ms    4ms    8ms   17ms   17ms   0.0%
doesUserExist.getUserDn        16ms   11ms   54ms   55ms   55ms  13.0%
...
```

- **p50**：50% 的请求在此时间内完成（中位数）
- **p95**：95% 的请求在此时间内完成
- **p99**：99% 的请求在此时间内完成
- **slow%**：超过慢阈值的请求占比

## 结果判读

| 异常指标 | 可能原因 | 排查方向 |
|---------|---------|---------|
| `dns_resolve` p99 高 | DNS 不稳定 | 改用 IP 地址 |
| `tcp_ping` p99 高 | 网络层抖动 | 检查网络链路、防火墙 |
| `tcp_ping` 正常，`checkPwd.tcp_conn` p99 高 | LDAP server 连接队列拥塞 | 检查 server 端连接数限制 |
| `checkPwd.ldap_bind` p99 高 | LDAP server 认证处理慢 | 检查 LDAP server 日志、认证后端 |
| pooled search p99 高 | LDAP server 查询慢 | 检查 LDAP 索引配置 |
| 并发模式下全部变慢 | 连接池耗尽 | 调大 `--pool-max-active` |
