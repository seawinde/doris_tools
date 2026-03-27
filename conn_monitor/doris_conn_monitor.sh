#!/usr/bin/env bash
# =============================================================================
# Doris 连接耗时监控脚本
# 持续检测到 Doris FE 的连接耗时，慢连接时自动诊断（网络/SSL/LDAP/连接数）
#
# 用法:
#   chmod +x doris_conn_monitor.sh
#   DORIS_HOST=10.0.0.1 ./doris_conn_monitor.sh
#
# 可选参数（环境变量）:
#   DORIS_HOST          FE地址，默认 127.0.0.1
#   DORIS_PORT          FE端口，默认 9030
#   DORIS_USER          用户，默认 root
#   DORIS_PASS          密码，默认空
#   SLOW_THRESHOLD_MS   慢阈值(ms)，默认 1000
#   CHECK_INTERVAL      检测间隔(s)，默认 2
#   MAX_COUNT           最大检测次数，默认 0（无限）
#   LDAP_HOST           LDAP服务器地址（可选，设置后检测LDAP）
#   LDAP_PORT           LDAP端口，默认 389
# =============================================================================

set -uo pipefail

# ================ 配置区 ================
DORIS_HOST="${DORIS_HOST:-127.0.0.1}"
DORIS_PORT="${DORIS_PORT:-9030}"
DORIS_USER="${DORIS_USER:-root}"
DORIS_PASS="${DORIS_PASS:-}"
SLOW_THRESHOLD_MS="${SLOW_THRESHOLD_MS:-1000}"
CHECK_INTERVAL="${CHECK_INTERVAL:-2}"
MAX_COUNT="${MAX_COUNT:-0}"
LOG_FILE="${LOG_FILE:-/tmp/doris_conn_monitor.log}"
LDAP_HOST="${LDAP_HOST:-}"
LDAP_PORT="${LDAP_PORT:-389}"
# =========================================

RED='\033[0;31m'
GREEN='\033[0;32m'
YELLOW='\033[1;33m'
NC='\033[0m'

total_count=0
slow_count=0

now_ms() {
    python3 -c 'import time; print(int(time.time()*1000))' 2>/dev/null || date +%s%3N
}

log() {
    local msg="[$(date '+%Y-%m-%d %H:%M:%S')] $*"
    echo -e "${msg}" | tee -a "${LOG_FILE}"
}

mysql_opts() {
    local opts="-h ${DORIS_HOST} -P ${DORIS_PORT} -u ${DORIS_USER} --connect-timeout=10 --enable-cleartext-plugin"
    if [[ -n "${DORIS_PASS}" ]]; then
        opts="${opts} -p${DORIS_PASS}"
    fi
    echo "${opts}"
}

# 执行一次连接 + SELECT 1 并返回 cost_ms|ret_code|output
measure_connection() {
    local start_ms end_ms
    start_ms=$(now_ms)
    local result
    result=$(mysql $(mysql_opts) -N -e "SELECT 1" 2>/dev/null)
    local ret=$?
    end_ms=$(now_ms)
    echo "$(( end_ms - start_ms ))|${ret}|${result}"
}

# ==================== 诊断模块 ====================

diag_ping() {
    log "--- [诊断] 网络延迟 (ping) ---"
    local ping_out
    ping_out=$(ping -c 3 -W 2 "${DORIS_HOST}" 2>&1 | tail -1)
    log "  ${ping_out}"
}

diag_tcp() {
    log "--- [诊断] TCP 端口连通性 ---"
    local t0 t1 cost
    t0=$(now_ms)
    if bash -c "echo >/dev/tcp/${DORIS_HOST}/${DORIS_PORT}" 2>/dev/null; then
        t1=$(now_ms); cost=$((t1 - t0))
        log "  TCP 握手成功, 耗时: ${cost}ms"
        if [[ ${cost} -gt 500 ]]; then
            log "  ${RED}⚠ TCP 握手慢 (${cost}ms)，疑似网络丢包/SYN 重传${NC}"
        fi
    else
        log "  ${RED}⚠ TCP 连接失败！${NC}"
    fi
}

diag_dns() {
    if [[ "${DORIS_HOST}" =~ ^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
        return
    fi
    log "--- [诊断] DNS 解析 ---"
    local t0 t1 cost
    t0=$(now_ms)
    nslookup "${DORIS_HOST}" >/dev/null 2>&1
    t1=$(now_ms); cost=$((t1 - t0))
    log "  DNS 解析耗时: ${cost}ms"
    if [[ ${cost} -gt 500 ]]; then
        log "  ${RED}⚠ DNS 慢！建议改用 IP 直连${NC}"
    fi
}

diag_ssl() {
    log "--- [诊断] SSL/TLS 握手 ---"
    if ! command -v openssl &>/dev/null; then
        log "  openssl 未安装, 跳过"
        return
    fi

    # 1) 测带 SSL 的连接耗时
    local t0 t1 ssl_cost nossl_cost
    t0=$(now_ms)
    mysql $(mysql_opts) --ssl-mode=REQUIRED -N -e "SELECT 1" >/dev/null 2>&1
    t1=$(now_ms); ssl_cost=$((t1 - t0))
    log "  带 SSL 连接: ${ssl_cost}ms"

    # 2) 测不带 SSL 的连接耗时
    t0=$(now_ms)
    mysql $(mysql_opts) --ssl-mode=DISABLED -N -e "SELECT 1" >/dev/null 2>&1
    t1=$(now_ms); nossl_cost=$((t1 - t0))
    log "  无 SSL 连接: ${nossl_cost}ms"

    # 3) 对比
    local diff=$((ssl_cost - nossl_cost))
    if [[ ${diff} -gt 500 ]]; then
        log "  ${RED}⚠ SSL 额外开销 ${diff}ms，SSL 握手可能是慢的原因！${NC}"
    elif [[ ${diff} -gt 100 ]]; then
        log "  ${YELLOW}SSL 额外开销 ${diff}ms，略有影响${NC}"
    else
        log "  ${GREEN}SSL 额外开销 ${diff}ms，正常${NC}"
    fi

    # 4) openssl 直接测握手
    log "  openssl 握手测试:"
    local ssl_start ssl_end ssl_hs_cost
    ssl_start=$(now_ms)
    timeout 5 openssl s_client -connect "${DORIS_HOST}:${DORIS_PORT}" </dev/null >/dev/null 2>&1
    ssl_end=$(now_ms); ssl_hs_cost=$((ssl_end - ssl_start))
    log "  openssl s_client 耗时: ${ssl_hs_cost}ms"
}

diag_ldap() {
    if [[ -z "${LDAP_HOST}" ]]; then
        return
    fi
    log "--- [诊断] LDAP Server 连通性 ---"

    # 1) ping LDAP
    local ldap_ping
    ldap_ping=$(ping -c 3 -W 2 "${LDAP_HOST}" 2>&1 | tail -1)
    log "  LDAP Ping: ${ldap_ping}"

    # 2) TCP 连接 LDAP 端口
    local t0 t1 cost
    t0=$(now_ms)
    if bash -c "echo >/dev/tcp/${LDAP_HOST}/${LDAP_PORT}" 2>/dev/null; then
        t1=$(now_ms); cost=$((t1 - t0))
        log "  LDAP TCP(${LDAP_HOST}:${LDAP_PORT}) 握手: ${cost}ms"
        if [[ ${cost} -gt 500 ]]; then
            log "  ${RED}⚠ LDAP TCP 连接慢 (${cost}ms)，LDAP 认证可能是瓶颈！${NC}"
        fi
    else
        log "  ${RED}⚠ LDAP TCP 连接失败！端口 ${LDAP_HOST}:${LDAP_PORT} 不通${NC}"
    fi

    # 3) ldapsearch 测试（如果有的话）
    if command -v ldapsearch &>/dev/null; then
        log "  ldapsearch 探测:"
        local ls_start ls_end ls_cost
        ls_start=$(now_ms)
        timeout 5 ldapsearch -x -H "ldap://${LDAP_HOST}:${LDAP_PORT}" -s base -b "" namingContexts >/dev/null 2>&1
        ls_end=$(now_ms); ls_cost=$((ls_end - ls_start))
        log "  ldapsearch 耗时: ${ls_cost}ms"
        if [[ ${ls_cost} -gt 1000 ]]; then
            log "  ${RED}⚠ LDAP 查询慢 (${ls_cost}ms)，认证阶段可能是瓶颈！${NC}"
        fi
    else
        log "  ldapsearch 未安装, 跳过 LDAP 查询测试"
    fi
}

diag_doris_connections() {
    log "--- [诊断] Doris FE 连接数 ---"
    local conn_count max_conn
    conn_count=$(mysql $(mysql_opts) -N -e "SHOW PROCESSLIST" 2>/dev/null | wc -l)
    max_conn=$(mysql $(mysql_opts) -N -e "SHOW VARIABLES LIKE 'qe_max_connection'" 2>/dev/null | awk '{print $2}')
    if [[ -z "${max_conn}" ]]; then
        max_conn=$(mysql $(mysql_opts) -N -e "SHOW VARIABLES LIKE 'max_connections'" 2>/dev/null | awk '{print $2}')
    fi
    log "  当前连接: ${conn_count}, 最大: ${max_conn:-unknown}"
    if [[ -n "${max_conn}" && -n "${conn_count}" && "${max_conn}" -gt 0 ]]; then
        local pct=$((conn_count * 100 / max_conn))
        if [[ ${pct} -gt 80 ]]; then
            log "  ${RED}⚠ 连接使用率 ${pct}%，接近上限！${NC}"
        else
            log "  ${GREEN}连接使用率 ${pct}%${NC}"
        fi
    fi
}

diag_retry() {
    log "--- [诊断] 立即重试 ---"
    local retry_result retry_cost
    retry_result=$(measure_connection)
    retry_cost=$(echo "${retry_result}" | cut -d'|' -f1)
    log "  重试耗时: ${retry_cost}ms"
    if [[ ${retry_cost} -lt ${SLOW_THRESHOLD_MS} ]]; then
        log "  ${YELLOW}重试正常 → 偶发问题（网络抖动/连接池竞争/SSL 偶发慢）${NC}"
    else
        log "  ${RED}重试仍慢 → 可能是持续性问题${NC}"
    fi
}

# 慢连接时执行全量诊断
diagnose_slow() {
    local cost_ms="$1"
    log "${RED}🐌 慢连接！耗时: ${cost_ms}ms (阈值: ${SLOW_THRESHOLD_MS}ms)${NC}"
    log "========== 开始自动诊断 =========="

    diag_ping
    diag_tcp
    diag_dns
    diag_ssl
    diag_ldap
    diag_doris_connections
    diag_retry

    log "========== 诊断结束 =========="
    log ""
}

# ===================== 主循环 =====================

echo "============================================="
echo " Doris 连接耗时监控"
echo " 目标:     ${DORIS_HOST}:${DORIS_PORT}"
echo " 慢阈值:   ${SLOW_THRESHOLD_MS}ms"
echo " 间隔:     ${CHECK_INTERVAL}s"
echo " 次数:     ${MAX_COUNT} (0=无限)"
echo " LDAP:     ${LDAP_HOST:-未配置}"
echo " 日志:     ${LOG_FILE}"
echo " Ctrl+C 停止"
echo "============================================="
log "监控启动: target=${DORIS_HOST}:${DORIS_PORT}, threshold=${SLOW_THRESHOLD_MS}ms, maxCount=${MAX_COUNT}, ldap=${LDAP_HOST:-none}"

while true; do
    result=$(measure_connection)
    cost_ms=$(echo "${result}" | cut -d'|' -f1)
    ret_code=$(echo "${result}" | cut -d'|' -f2)
    output=$(echo "${result}" | cut -d'|' -f3-)

    total_count=$((total_count + 1))

    if [[ ${ret_code} -ne 0 ]]; then
        log "${RED}❌ 连接失败 [${cost_ms}ms]: ${output}${NC}"
        diagnose_slow "${cost_ms}"
    elif [[ ${cost_ms} -ge ${SLOW_THRESHOLD_MS} ]]; then
        slow_count=$((slow_count + 1))
        diagnose_slow "${cost_ms}"
    else
        if [[ $((total_count % 30)) -eq 0 ]]; then
            log "${GREEN}✅ 最近30次正常, 最新: ${cost_ms}ms | 累计: total=${total_count}, slow=${slow_count}${NC}"
        fi
    fi

    # 达到最大次数则退出
    if [[ ${MAX_COUNT} -gt 0 && ${total_count} -ge ${MAX_COUNT} ]]; then
        log "达到最大检测次数 ${MAX_COUNT}，退出。总计: total=${total_count}, slow=${slow_count}"
        break
    fi

    sleep "${CHECK_INTERVAL}"
done
