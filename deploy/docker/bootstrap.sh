#!/usr/bin/env bash
# 考研书斋 · 一条命令部署（干净 Linux 机器：只要有 Docker Engine + compose v2 + 本仓库）
#
#   bash deploy/docker/bootstrap.sh                 # 首次：生成 .env（随机密钥）→ 构建镜像 → 拉起整套栈 → 等健康
#   bash deploy/docker/bootstrap.sh --port 80       # 指定对外端口
#   bash deploy/docker/bootstrap.sh --no-build      # 复用已构建镜像，只重启
#   bash deploy/docker/bootstrap.sh --down          # 停栈（保留数据卷）
#   sudo bash deploy/docker/bootstrap.sh --install-docker   # 本机还没装 Docker 时走官方脚本安装
#
# 幂等：重复执行等于「重新构建 + 重启」，库与 /data 卷都不动；已有 .env 绝不覆盖（密钥不会被换掉）。
set -Eeuo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
COMPOSE_FILE="$ROOT/deploy/docker/docker-compose.yml"
ENV_FILE="$ROOT/deploy/docker/.env"
ENV_EXAMPLE="$ROOT/deploy/docker/.env.example"
INIT_SQL="$ROOT/backend/src/main/resources/db/init/01-schema.sql"

PORT=8080
PORT_SET=0
TAG=""
BUILD=1
INSTALL_DOCKER=0
WAIT_SECS=900
ACTION=up
# TLS：auto = 看 deploy/docker/certs/fullchain.pem 是否已就位
TLS=auto
TLS_PORT=443

usage() {
  cat <<'MSG'
用法：bash deploy/docker/bootstrap.sh [选项]

  --port <端口>        宿主机对外的 HTTP 端口（默认 8080，已有 .env 时以 .env 为准）
  --tag <标签>         镜像标签（默认取 git 短 SHA，便于回滚到上一个已发布版本）
  --no-build           不构建镜像，直接用现有镜像重启
  --down               停止整套栈（保留数据卷，不删库）
  --wait <秒>          等待后端 /api/health 的最长秒数（默认 900）
  --install-docker     检测不到 Docker 时用官方脚本安装（需 root / sudo）
  --tls                强制按 HTTPS 校验（默认：certs/fullchain.pem 存在即自动切换）
  --no-tls             强制按 HTTP 校验
  --tls-port <端口>    HTTPS 校验端口（默认 443）
  -h, --help           显示本帮助
MSG
}

die() { echo "[bootstrap] 失败：$*" >&2; exit 1; }
log() { echo "[bootstrap] $*"; }

while [[ $# -gt 0 ]]; do
  case "$1" in
    --port)            PORT="${2:?--port 需要一个端口}"; PORT_SET=1; shift 2 ;;
    --tag)             TAG="${2:?--tag 需要一个标签}"; shift 2 ;;
    --no-build)        BUILD=0; shift ;;
    --down)            ACTION=down; shift ;;
    --wait)            WAIT_SECS="${2:?--wait 需要秒数}"; shift 2 ;;
    --install-docker)  INSTALL_DOCKER=1; shift ;;
    --tls)             TLS=1; shift ;;
    --no-tls)          TLS=0; shift ;;
    --tls-port)        TLS_PORT="${2:?--tls-port 需要一个端口}"; shift 2 ;;
    -h|--help)         usage; exit 0 ;;
    *)                 echo "未知参数：$1" >&2; usage; exit 2 ;;
  esac
done

[[ -f "$COMPOSE_FILE" ]] || die "找不到 compose 文件：$COMPOSE_FILE（请在仓库内执行本脚本）"
[[ -f "$INIT_SQL" ]]     || die "找不到数据库初始化脚本：$INIT_SQL（首启导入 V89 基线需要它）"

have_docker() {
  command -v docker >/dev/null 2>&1 && docker compose version >/dev/null 2>&1
}

if ! have_docker; then
  if [[ "$INSTALL_DOCKER" == 1 ]]; then
    log "未检测到 Docker / compose v2，按官方脚本安装（需要 root 权限）"
    tmp=$(mktemp /tmp/get-docker.XXXXXX.sh)
    curl -fsSL https://get.docker.com -o "$tmp" || die "下载 Docker 安装脚本失败（网络受限？可改用发行版包管理器手动安装）"
    if [[ "$(id -u)" == 0 ]]; then
      sh "$tmp"
    else
      sudo sh "$tmp"
    fi
    rm -f "$tmp"
    have_docker || die "安装后仍检测不到 docker compose，请重新登录（docker 组权限）后重跑"
  else
    cat >&2 <<'MSG'
[bootstrap] 失败：本机没有可用的 Docker（需要 Docker Engine 24+ 与 compose v2）

  方式一（推荐，一条命令）：sudo bash deploy/docker/bootstrap.sh --install-docker
  方式二（发行版包）：apt install -y docker.io docker-compose-v2      # Debian/Ubuntu
                       dnf install -y docker docker-compose-plugin    # RHEL 系
  方式三（不想装 Docker）：走裸机部署，见 deploy/docker/README.md §6（jar + systemd + 系统 Nginx）
MSG
    exit 1
  fi
fi

docker info >/dev/null 2>&1 || die "连不上 docker daemon：当前用户不在 docker 组？用 sudo 重跑，或 sudo usermod -aG docker \$USER 后重新登录"

env_get() { grep -E "^$1=" "$ENV_FILE" 2>/dev/null | head -n1 | cut -d= -f2- || true; }
rand_hex() { openssl rand -hex "$1" | tr -d '\n'; }
# 前端注册策略要求密码同时含字母与数字，这里固定前缀带字母、结尾带数字，保证每次生成都合规
rand_owner_pw() { echo "Ks$(rand_hex 8)7"; }

if [[ ! -f "$ENV_FILE" ]]; then
  [[ -f "$ENV_EXAMPLE" ]] || die "找不到变量模板：$ENV_EXAMPLE"
  log "首次部署：生成 $ENV_FILE（随机密钥，权限 600）"
  default_tag="$TAG"
  if [[ -z "$default_tag" ]]; then
    default_tag=$(git -C "$ROOT" rev-parse --short HEAD 2>/dev/null || echo local)
  fi
  umask 077
  sed -e "s|^DB_PASSWORD=.*|DB_PASSWORD=$(rand_hex 16)|" \
      -e "s|^DB_ROOT_PASSWORD=.*|DB_ROOT_PASSWORD=$(rand_hex 16)|" \
      -e "s|^OWNER_PASSWORD=.*|OWNER_PASSWORD=$(rand_owner_pw)|" \
      -e "s|^AI_SECRET=.*|AI_SECRET=$(rand_hex 32)|" \
      -e "s|^WEB_PORT=.*|WEB_PORT=$PORT|" \
      -e "s|^TAG=.*|TAG=$default_tag|" \
      "$ENV_EXAMPLE" > "$ENV_FILE"
  chmod 600 "$ENV_FILE"
else
  log "复用已有 $ENV_FILE（不覆盖密钥）"
  [[ "$PORT_SET" == 1 ]] || PORT=$(env_get WEB_PORT) || true
  if [[ "$PORT_SET" == 1 && "$(env_get WEB_PORT)" != "$PORT" ]]; then
    log "把 .env 的 WEB_PORT 改为 $PORT"
    sed -i -E "s|^WEB_PORT=.*|WEB_PORT=$PORT|" "$ENV_FILE"
  fi
  if [[ -n "$TAG" && "$(env_get TAG)" != "$TAG" ]]; then
    log "把 .env 的 TAG 改为 $TAG"
    sed -i -E "s|^TAG=.*|TAG=$TAG|" "$ENV_FILE"
  fi
fi

[[ -n "${PORT:-}" ]] || PORT=$(env_get WEB_PORT)
PORT="${PORT:-8080}"

# HTTPS 就绪时改成校验 https：证书存在即自动切换（可用 --tls / --no-tls 覆盖）
if [[ "$TLS" == auto ]]; then
  if [[ -f "$ROOT/deploy/docker/certs/fullchain.pem" ]]; then TLS=1; else TLS=0; fi
fi
if [[ "$TLS" == 1 ]]; then
  SCHEME=https; CHECK_PORT="$TLS_PORT"; CURL_ARGS=(-kfsS)
else
  SCHEME=http;  CHECK_PORT="$PORT";      CURL_ARGS=(-fsS)
fi

if [[ "$ACTION" == down ]]; then
  log "停止整套栈（数据卷保留）"
  docker compose -f "$COMPOSE_FILE" --env-file "$ENV_FILE" down --remove-orphans
  log "已停止。数据仍在 dbdata/appdata 卷里，下次直接重跑本脚本即可恢复服务。"
  exit 0
fi

cd "$ROOT"
if [[ "$BUILD" == 1 ]]; then
  log "构建镜像并拉起整套栈（首次大概 3–6 分钟，取决于网络与 CPU）"
  docker compose -f "$COMPOSE_FILE" --env-file "$ENV_FILE" up -d --build
else
  log "用现有镜像拉起整套栈（不构建）"
  docker compose -f "$COMPOSE_FILE" --env-file "$ENV_FILE" up -d
fi

log "等待后端健康（${SCHEME}://127.0.0.1:${CHECK_PORT}/api/health，最长 ${WAIT_SECS}s）…"
deadline=$((SECONDS + WAIT_SECS))
until curl "${CURL_ARGS[@]}" -o /dev/null "${SCHEME}://127.0.0.1:${CHECK_PORT}/api/health" 2>/dev/null; do
  if (( SECONDS >= deadline )); then
    echo >&2
    docker compose -f "$COMPOSE_FILE" --env-file "$ENV_FILE" ps >&2 || true
    die "等待超时。用下面命令看原因：docker compose -f $COMPOSE_FILE --env-file $ENV_FILE logs --tail 200"
  fi
  sleep 5
done

body=$(curl "${CURL_ARGS[@]}" "${SCHEME}://127.0.0.1:${CHECK_PORT}/api/health" || true)
host_ip=$(hostname -I 2>/dev/null | awk '{print $1}' || true)
owner_pw=$(env_get OWNER_PASSWORD)
tls_note=""
if [[ "$TLS" == 1 ]]; then
  tls_note=$'\n'"  证书        deploy/docker/certs（自签证书浏览器会告警，正式对外请换正式证书）"
fi
cat <<MSG

[bootstrap] 部署完成 ✅
  站点        ${SCHEME}://${host_ip:-<服务器公网IP>}:${CHECK_PORT}/
  健康检查    ${SCHEME}://${host_ip:-<服务器公网IP>}:${CHECK_PORT}/api/health  →  ${body}
  初始管理员  owner / ${owner_pw}        （首次登录后请立即改密）
  配置文件    $ENV_FILE（权限 600，含全部密钥，务必备份）${tls_note}
  镜像标签    $(env_get TAG)

后续常用：
  查看状态    docker compose -f $COMPOSE_FILE --env-file $ENV_FILE ps
  查看日志    docker compose -f $COMPOSE_FILE --env-file $ENV_FILE logs -f --tail 200
  停机保留数据 docker compose -f $COMPOSE_FILE --env-file $ENV_FILE down      （或本脚本 --down）
  升级        git pull && bash deploy/docker/bootstrap.sh --tag \$(git rev-parse --short HEAD)
  备份/回滚   见 deploy/docker/README.md §3

对外开站还需要：域名解析到本机、正式证书（deploy/docker/nginx.tls.conf + README §8）、防火墙只放行 80/443。
MSG
