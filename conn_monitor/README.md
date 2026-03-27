# Doris 连接耗时监控工具

## 功能

持续检测客户端到 Doris FE 的连接耗时，当发现慢连接时自动触发诊断，覆盖以下排查方向：

| 诊断项 | 说明 |
|--------|------|
| **网络延迟** | Ping RTT |
| **TCP 握手** | 裸 TCP 连接耗时，检测 SYN 重传/丢包 |
| **DNS 解析** | 域名解析耗时（仅域名时） |
| **SSL/TLS** | 对比有无 SSL 的连接耗时差 + openssl 握手测试 |
| **LDAP** | Ping + TCP 端口 + ldapsearch 查询耗时 |
| **FE 连接数** | SHOW PROCESSLIST vs qe_max_connection |
| **即时重试** | 立刻再连一次，区分偶发 vs 持续 |

## 前置要求

- **必须**：`mysql` 命令行客户端（`yum install mysql` 或 `apt install mysql-client`）
- **可选**：`openssl`（SSL 诊断）、`ldapsearch`（LDAP 查询测试）、`python3`（毫秒精度时间戳）

## 用法

```bash
chmod +x doris_conn_monitor.sh
```

### 基础用法

```bash
# 连接本地 Doris，默认阈值 1000ms，无限运行
DORIS_HOST=127.0.0.1 ./doris_conn_monitor.sh

# 跑 100 次后停止
DORIS_HOST=10.0.0.1 MAX_COUNT=100 ./doris_conn_monitor.sh
```

### 完整参数

```bash
DORIS_HOST=10.0.0.1 \
DORIS_PORT=9030 \
DORIS_USER=admin \
DORIS_PASS=password123 \
SLOW_THRESHOLD_MS=500 \
CHECK_INTERVAL=2 \
MAX_COUNT=200 \
LDAP_HOST=ldap.company.com \
LDAP_PORT=389 \
LOG_FILE=/tmp/doris_conn.log \
  ./doris_conn_monitor.sh
```

### 参数说明

| 参数 | 默认值 | 说明 |
|------|--------|------|
| `DORIS_HOST` | 127.0.0.1 | Doris FE 地址 |
| `DORIS_PORT` | 9030 | Doris FE MySQL 协议端口 |
| `DORIS_USER` | root | 连接用户名 |
| `DORIS_PASS` | 空 | 连接密码 |
| `SLOW_THRESHOLD_MS` | 1000 | 慢连接阈值（毫秒） |
| `CHECK_INTERVAL` | 2 | 检测间隔（秒） |
| `MAX_COUNT` | 0 | 最大检测次数，0 = 无限 |
| `LDAP_HOST` | 空 | LDAP 服务器地址，不设则跳过 LDAP 诊断 |
| `LDAP_PORT` | 389 | LDAP 端口 |
| `LOG_FILE` | /tmp/doris_conn_monitor.log | 日志文件路径 |

## 查看结果

```bash
# 实时查看
tail -f /tmp/doris_conn_monitor.log

# 只看慢连接诊断
grep -A 20 "🐌" /tmp/doris_conn_monitor.log

# 统计慢连接次数
grep -c "🐌" /tmp/doris_conn_monitor.log
```

## 输出示例

正常时：
```
[2026-03-13 14:00:00] ✅ 最近30次正常, 最新: 12ms | 累计: total=30, slow=0
```

慢连接时自动诊断：
```
[2026-03-13 14:05:32] 🐌 慢连接！耗时: 4425ms (阈值: 1000ms)
[2026-03-13 14:05:32] ========== 开始自动诊断 ==========
[2026-03-13 14:05:32] --- [诊断] 网络延迟 (ping) ---
[2026-03-13 14:05:32]   round-trip min/avg/max = 0.5/1.2/2.1 ms
[2026-03-13 14:05:32] --- [诊断] TCP 端口连通性 ---
[2026-03-13 14:05:32]   TCP 握手成功, 耗时: 3ms
[2026-03-13 14:05:33] --- [诊断] SSL/TLS 握手 ---
[2026-03-13 14:05:33]   带 SSL 连接: 4500ms
[2026-03-13 14:05:33]   无 SSL 连接: 15ms
[2026-03-13 14:05:33]   ⚠ SSL 额外开销 4485ms，SSL 握手可能是慢的原因！
[2026-03-13 14:05:33] --- [诊断] Doris FE 连接数 ---
[2026-03-13 14:05:33]   当前连接: 42, 最大: 1024
[2026-03-13 14:05:33]   连接使用率 4%
[2026-03-13 14:05:33] --- [诊断] 立即重试 ---
[2026-03-13 14:05:33]   重试耗时: 14ms
[2026-03-13 14:05:33]   重试正常 → 偶发问题（网络抖动/连接池竞争/SSL 偶发慢）
[2026-03-13 14:05:33] ========== 诊断结束 ==========
```

## 常见问题诊断结论

| 诊断结果 | 可能原因 | 建议 |
|---------|---------|------|
| TCP 握手慢 (>500ms) | 网络丢包/SYN 重传 | 检查防火墙/NAT/安全组 |
| SSL 额外开销大 (>500ms) | TLS 握手包丢包 | 考虑关闭 SSL 或排查网络 |
| LDAP TCP 慢 | LDAP Server 网络不稳 | 改用本地认证或优化 LDAP |
| 连接使用率 >80% | FE 连接数接近上限 | 调大 qe_max_connection |
| 重试正常 | 偶发网络抖动 | 建议使用连接池复用连接 |
| 重试仍慢 | 持续性问题 | 重点排查网络链路 |
