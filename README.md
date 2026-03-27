# Doris Tools

该仓库包含了一系列用于 Apache Doris 的监控与诊断排查工具，旨在帮助定位各种外部依赖或网络因素所导致的连接缓慢问题。

## 工具列表

### 1. [conn_monitor](./conn_monitor/)
持续探测 Doris FE 的存活状况与 MySQL 协议连接耗时的轻量级 Bash 监控脚本。

**使用场景**：
- 线上环境出现偶发性的“MySQL 客户端连接变慢”或“Select 1 耗时高”问题，但常规手段难以稳定捕获。
- 适合在后台长期运行（如 tmux），当连接耗时超过预设阈值（如 > 1000ms）时，自动触发深度的诊断快照。诊断内容包含：网络 Ping、TCP 握手连通性、DNS 解析、SSL/TLS 开销测试、FE 内部连接池满载率探测，以及 LDAP TCP 与查询响应测试。

**边界与局限性**：
- `conn_monitor` 定位于发现故障节点（即指出慢在哪个环节，如网络层、DNS 还是 SSL/LDAP 阶段），但无法深度排查节点更底层的内部问题。
- 工具主要依赖宿主机本身的命令行工具集成，需环境内可用 `mysql-client`、`ping` 等。开启进阶诊断则需额外安装 `openssl` (针对 SSL/TLS) 和 `ldapsearch` (针对 LDAP)。

---

### 2. [ldap-diagnostic](./ldap-diagnostic/)
高精度 Java 独立诊断程序，完美复刻并剥离了 Doris FE Java 端的 LDAP 身份验证调用链与底层 Spring 连接池机制。

**使用场景**：
- 专门应对“仅在使用 LDAP 认证下”产生的偶发登录慢问题。
- 可用于压力测试当前配置的 LDAP Server 支撑并发请求的最大能力。
- 可灵活调配参数（如连接池大小、`testOnBorrow`、各类 filter 和 DN 配置），通过压测出 P99/P95 尾部延迟报告（覆盖 DNS 解析、连接池借出查询、独立的密码验证 Bind 耗时），来最终调优 Doris 配置。

**边界与局限性**：
- 工具是独立于 Doris FE 进程的，它的作用对象主要是 LDAP 服务端本身及连接机制的验证。它无法将 Doris 自身 FE 在 JVM GC 垃圾回收暂停或者其特定的内部 Lock 竞争带来的延迟复现出来。
- 需具备 Java 和 Maven 运行环境以编译或执行 Jar 包。

