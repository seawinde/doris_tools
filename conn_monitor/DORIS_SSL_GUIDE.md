# Doris SSL 连接配置指南

## 1. 概述

Doris FE 支持通过 MySQL 协议的 SSL/TLS 加密连接。开启后，客户端与 FE 之间的通信会被加密，防止数据在传输过程中被窃听。

> ⚠️ Doris 的 SSL 功能目前处于**实验性阶段**，开启后会增加连接建立的开销（SSL 握手额外 1-2 个 RTT）。

## 2. 证书准备

需要准备两个 JKS 格式的证书文件：

| 文件 | 用途 |
|------|------|
| **server.keystore** | 服务端证书 + 私钥（KeyStore） |
| **ca.truststore** | CA 根证书（TrustStore） |

### 2.1 生成证书（自签名）

```bash
# ① CA 密钥和证书
openssl genrsa -out ca-key.pem 2048
openssl req -new -x509 -key ca-key.pem -out ca-cert.pem -days 3650 -subj "/CN=DorisCA"

# ② 服务端密钥和证书
openssl genrsa -out server-key.pem 2048
openssl req -new -key server-key.pem -out server.csr -subj "/CN=DorisFE"
openssl x509 -req -in server.csr -CA ca-cert.pem -CAkey ca-key.pem \
  -CAcreateserial -out server-cert.pem -days 3650

# ③ 转 PKCS12 → JKS（Doris 需要 keystore 格式）
openssl pkcs12 -export -in server-cert.pem -inkey server-key.pem \
  -out server.p12 -password pass:changeit

keytool -importkeystore \
  -srckeystore server.p12 -srcstoretype PKCS12 -srcstorepass changeit \
  -destkeystore server.keystore -deststoretype JKS -deststorepass changeit

# ④ CA 导入 truststore
keytool -import -file ca-cert.pem -keystore ca.truststore \
  -storepass changeit -noprompt
```

### 2.2 部署证书

将 `server.keystore` 和 `ca.truststore` 拷贝到**每台 FE** 的固定目录：

```bash
mkdir -p ${DORIS_HOME}/fe/conf/ssl
cp server.keystore ca.truststore ${DORIS_HOME}/fe/conf/ssl/
```

## 3. FE 配置

在 `fe.conf` 中添加：

```properties
# 开启 SSL
enable_ssl = true

# 服务端证书（keystore）
mysql_ssl_default_server_certificate = ${DORIS_HOME}/fe/conf/ssl/server.keystore
mysql_ssl_default_server_certificate_password = changeit

# CA 证书（truststore）
mysql_ssl_default_ca_certificate = ${DORIS_HOME}/fe/conf/ssl/ca.truststore
mysql_ssl_default_ca_certificate_password = changeit

# 证书库类型（默认 JKS，也支持 PKCS12）
# ssl_trust_store_type = JKS

# 是否强制客户端证书认证（mTLS），默认 false
# ssl_force_client_auth = false
```

**重启 FE** 使配置生效。

## 4. 客户端连接

### 4.1 MySQL CLI

```bash
mysql -h <FE_IP> -P 9030 -uroot --ssl-mode=REQUIRED -e "SELECT 1"
```

验证 SSL 是否生效：

```sql
\s
-- 看 SSL 行，应显示 Cipher in use is XXX
```

### 4.2 JDBC

```
jdbc:mysql://<FE_IP>:9030/mydb?useSSL=true&sslMode=REQUIRED
```

如果需要验证服务端证书（推荐生产环境）：

```
jdbc:mysql://<FE_IP>:9030/mydb?useSSL=true&sslMode=VERIFY_CA&trustCertificateKeyStoreUrl=file:///path/to/ca.truststore&trustCertificateKeyStorePassword=changeit
```

### 4.3 Python

```python
import mysql.connector

conn = mysql.connector.connect(
    host='<FE_IP>',
    port=9030,
    user='root',
    ssl_ca='/path/to/ca-cert.pem',
    ssl_disabled=False
)
```

## 5. 验证

```sql
-- 查看当前连接是否使用 SSL
SHOW STATUS LIKE 'Ssl_cipher';
-- 非空则说明 SSL 生效
```

## 6. 性能影响

SSL 会增加连接建立时的开销：

| 场景 | 额外耗时 |
|------|---------|
| TLS 1.2 | ~2 RTT（约 20-40ms，同机房） |
| TLS 1.3 | ~1 RTT |

**对已建立的连接影响很小**（加解密开销 < 5%）。主要影响是**频繁创建新连接**的场景。

建议：
- 使用**连接池**复用连接，避免每次查询都做 SSL 握手
- 如果不是安全强制要求，内网环境可以考虑不开 SSL
