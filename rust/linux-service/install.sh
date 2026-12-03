#!/bin/sh
# ============================================================================
#  freeapi —— 一键把 Rust 出口代理安装为 Linux systemd 常驻服务（开机自启）
# ============================================================================
set -eu

START=1
for a in "$@"; do
  case "$a" in
    --no-start) START=0 ;;
    -h|--help)
      echo "用法: sudo $0 [--no-start]"
      exit 0
      ;;
  esac
done

if [ "$(id -u)" -ne 0 ]; then
  echo "✗ 需要 root 权限，请用: sudo $0" >&2
  exit 1
fi

SD_VER="$(systemctl --version 2>/dev/null | head -1 || echo '未检测到 systemd')"
echo "✓ systemd: ${SD_VER}"

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"

SRC_BIN="${SCRIPT_DIR}/freeapi-proxy"
if [ ! -f "${SRC_BIN}" ]; then
  SRC_BIN="${SCRIPT_DIR}/../target/release/freeapi-proxy"
fi
if [ ! -f "${SRC_BIN}" ]; then
  SRC_BIN="${SCRIPT_DIR}/../freeapi-proxy"
fi
if [ ! -f "${SRC_BIN}" ]; then
  echo "✗ 找不到 freeapi-proxy 二进制" >&2
  echo "  请先 cargo build --release" >&2
  exit 1
fi
echo "✓ 二进制: ${SRC_BIN}"

if ! id freeapi >/dev/null 2>&1; then
  NOLOGIN=/usr/sbin/nologin
  [ -x "${NOLOGIN}" ] || NOLOGIN=/sbin/nologin
  useradd --system --no-create-home --shell "${NOLOGIN}" freeapi
  echo "✓ 已创建系统账户 freeapi"
else
  echo "✓ 系统账户 freeapi 已存在"
fi

INSTALL_DIR=/opt/freeapi
mkdir -p "${INSTALL_DIR}"
install -m 0755 "${SRC_BIN}" "${INSTALL_DIR}/freeapi-proxy"
chown -R freeapi:freeapi "${INSTALL_DIR}"
echo "✓ 二进制已部署到 ${INSTALL_DIR}"

ENV_DIR=/etc/freeapi
ENV_FILE="${ENV_DIR}/freeapi.env"
mkdir -p "${ENV_DIR}"
if [ -f "${ENV_FILE}" ]; then
  echo "✓ 已存在 ${ENV_FILE}，保留不动"
else
  TOKEN="$(LC_ALL=C tr -dc 'A-Za-z0-9' </dev/urandom | head -c 32)"
  if [ -f "${SCRIPT_DIR}/freeapi.env.example" ]; then
    sed "s/^PROXY_TOKEN=.*/PROXY_TOKEN=${TOKEN}/" \
        "${SCRIPT_DIR}/freeapi.env.example" > "${ENV_FILE}"
  else
    printf 'PROXY_TOKEN=%s\n# PROXY_MODE=auto\n# PORT=8788\n' "${TOKEN}" > "${ENV_FILE}"
  fi
  echo "✓ 已生成 ${ENV_FILE}（随机 token 已写入）"
fi
chmod 0600 "${ENV_FILE}"
chown root:root "${ENV_FILE}"

UNIT=/etc/systemd/system/freeapi.service
SRC_UNIT="${SCRIPT_DIR}/freeapi.service"
if [ ! -f "${SRC_UNIT}" ]; then
  echo "✗ 缺少 ${SRC_UNIT}" >&2
  exit 1
fi

cp "${SRC_UNIT}" "${UNIT}"
chmod 0644 "${UNIT}"
echo "✓ 已生成单元 ${UNIT}"

systemctl daemon-reload

if [ "${START}" = "1" ]; then
  systemctl enable --now freeapi.service
  echo "✓ 已 enable 开机自启并启动 freeapi"
  sleep 1
  systemctl --no-pager status freeapi.service || true
  echo
  echo "查看实时日志: journalctl -u freeapi -f"
else
  echo "(--no-start) 未启动"
  echo "  systemctl daemon-reload"
  echo "  systemctl enable freeapi.service"
  echo "  systemctl start  freeapi.service"
fi
echo "完成。"
