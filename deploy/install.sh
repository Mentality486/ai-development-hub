#!/usr/bin/env bash
# =============================================================================
# AI 研发中枢 —— 新环境一键部署
#
# 目标：在一台**没有装过这个项目**的机器上，从零跑到「打开浏览器能用」。
#
# 支持两种形态，脚本自己判断，不需要你选：
#   A. Windows + WSL2（作者本机形态）：数据存储走 Docker Desktop 里的容器
#   B. 纯 Linux 服务器 / 云主机：优先 Docker，没有 Docker 就用系统自带的 MySQL/Redis
#
# 用法：
#   bash deploy/install.sh                 # 完整部署（可反复执行，幂等）
#   bash deploy/install.sh --check         # 只体检，不改任何东西
#   bash deploy/install.sh --skip-agents   # 跳过 claude/codex/opencode 安装
#   bash deploy/install.sh --skip-frontend # 只跑后端 API
#   bash deploy/install.sh --native-db     # 强制用系统 MySQL/Redis，不起容器
#
# 前置：已 git clone 到本地，且当前目录是仓库根。
#
# 为什么要有这个脚本：
#   原来的 deploy/README.md 是六步手工操作，其中三步会**静默出错**：
#     - 少装一个 npm 全局包 → 三个 Agent 全变 NOT_INSTALLED，页面上看不出原因
#     - .env 少填一个 RELAY_* → 后端起了但 Agent 一个都连不上
#     - 在纯 Linux 上照着 WSL 文档配 magpie → 连的是不存在的 Windows 网关
#   每一处都要人盯着日志猜半小时。脚本把这些判据变成断言。
# =============================================================================
set -uo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT" || exit 1

MODE="install"
SKIP_AGENTS=0
SKIP_FRONTEND=0
FORCE_NATIVE_DB=0
ASSUME_YES=0

for arg in "$@"; do
  case "$arg" in
    --check) MODE="check" ;;
    --skip-agents) SKIP_AGENTS=1 ;;
    --skip-frontend) SKIP_FRONTEND=1 ;;
    --native-db) FORCE_NATIVE_DB=1 ;;
    -y|--yes) ASSUME_YES=1 ;;
    -h|--help) sed -n '2,30p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "未知参数：$arg（用 --help 看用法）" >&2; exit 1 ;;
  esac
done

# ---------- 输出 ----------
if [ -t 1 ]; then
  C_OK=$'\033[32m'; C_BAD=$'\033[31m'; C_WARN=$'\033[33m'
  C_INFO=$'\033[36m'; C_DIM=$'\033[2m'; C_OFF=$'\033[0m'
else
  C_OK=""; C_BAD=""; C_WARN=""; C_INFO=""; C_DIM=""; C_OFF=""
fi
ok()   { printf "  %s✓%s %s\n" "$C_OK" "$C_OFF" "$1"; }
bad()  { printf "  %s✗%s %s\n" "$C_BAD" "$C_OFF" "$1"; }
warn() { printf "  %s!%s %s\n" "$C_WARN" "$C_OFF" "$1"; }
info() { printf "  %s·%s %s\n" "$C_INFO" "$C_OFF" "$1"; }
dim()  { printf "    %s%s%s\n" "$C_DIM" "$1" "$C_OFF"; }
step() { printf "\n%s── %s %s\n" "$C_INFO" "$1" "$C_OFF"; }

# 收集问题，最后一次性报。边跑边停会让人来回跑好几趟。
PROBLEMS=()
BLOCKERS=()
problem() { PROBLEMS+=("$1"); bad "$1"; }
blocker() { BLOCKERS+=("$1"); bad "$1"; }

# ---------- 环境识别 ----------
IS_WSL=0
if grep -qi microsoft /proc/version 2>/dev/null; then IS_WSL=1; fi

OS_ID=""; OS_VER=""
if [ -r /etc/os-release ]; then
  # shellcheck disable=SC1091
  . /etc/os-release
  OS_ID="${ID:-unknown}"; OS_VER="${VERSION_ID:-}"
fi

SYS_HOME="$(cd ~ && pwd)"
AI_HUB_HOME_DIR="${AI_HUB_HOME:-$SYS_HOME/ai-hub}"

step "0/7 环境识别"
info "仓库      $ROOT"
info "系统      $OS_ID $OS_VER$( [ "$IS_WSL" = "1" ] && echo ' (WSL)' || echo '' )"
info "用户      $USER（$SYS_HOME）"
info "数据目录  $AI_HUB_HOME_DIR"

if [ "$OS_ID" != "ubuntu" ] && [ "$OS_ID" != "debian" ]; then
  warn "非 Ubuntu/Debian：自动装依赖那一步会跳过，需要你自己装 java21 / maven / node20+"
fi

# =============================================================================
# 1. 依赖
# =============================================================================
step "1/7 依赖检查"

# 版本比较：$1 是否 >= $2（都按点分数字）
ver_ge() {
  local a="$1" b="$2" i x y
  local IFS=.
  local -a A=($a) B=($b)
  for i in 0 1 2; do
    x="${A[$i]:-0}"; y="${B[$i]:-0}"
    [ "$x" -gt "$y" ] && return 0
    [ "$x" -lt "$y" ] && return 1
  done
  return 0
}

HAVE_JAVA=0; HAVE_MAVEN=0; HAVE_NODE=0; HAVE_NPM=0

if command -v java >/dev/null 2>&1; then
  JV="$(java -version 2>&1 | head -1 | grep -o '[0-9][0-9.]*' | head -1)"
  if ver_ge "$JV" 21; then HAVE_JAVA=1; ok "java $JV"
  else bad "java $JV 太旧（要 21+）"; fi
else
  bad "没有 java"
fi

if command -v mvn >/dev/null 2>&1; then
  MV="$(mvn -v 2>&1 | head -1 | grep -o '[0-9][0-9.]*' | head -1)"
  HAVE_MAVEN=1; ok "maven $MV"
else
  bad "没有 maven"
fi

if command -v node >/dev/null 2>&1; then
  NV="$(node -v | tr -d v)"
  if ver_ge "$NV" 20; then HAVE_NODE=1; ok "node $NV"
  else bad "node $NV 太旧（要 20+，推荐 22）"; fi
else
  bad "没有 node"
fi

if command -v npm >/dev/null 2>&1; then HAVE_NPM=1; ok "npm $(npm -v)"; else bad "没有 npm"; fi

# 缺什么就装什么
if [ $((HAVE_JAVA + HAVE_MAVEN + HAVE_NODE + HAVE_NPM)) -lt 4 ]; then
  if [ "$OS_ID" = "ubuntu" ] || [ "$OS_ID" = "debian" ]; then
    if [ "$MODE" = "install" ]; then
      info "开始安装缺失的依赖（需要 sudo）..."
      sudo apt-get update -qq
      [ "$HAVE_JAVA" = "1" ] || sudo apt-get install -y -qq openjdk-21-jdk
      [ "$HAVE_MAVEN" = "1" ] || sudo apt-get install -y -qq maven
      if [ "$HAVE_NODE" = "0" ] || [ "$HAVE_NPM" = "0" ]; then
        # Ubuntu 24.04 自带的 nodejs 是 18，跑不了 Vite 6，必须换 NodeSource 源。
        # 踩过的坑：直接 apt install nodejs npm 会在 npm install 阶段报
        # "Unsupported engine"，而报错出现在几百行依赖日志中间。
        info "安装 Node.js 22（NodeSource）..."
        curl -fsSL https://deb.nodesource.com/setup_22.x | sudo -E bash - >/dev/null
        sudo apt-get install -y -qq nodejs
      fi
      [ "$HAVE_JAVA" = "1" ] || { [ "$(java -version 2>&1 | head -1 | grep -o '[0-9][0-9.]*' | head -1 | cut -d. -f1)" -ge 21 ] 2>/dev/null && ok "java 已装"; }
    else
      warn "缺依赖，--check 模式不安装。装法：sudo apt install -y openjdk-21-jdk maven nodejs npm"
    fi
  fi
fi

# 复查
for bin in java mvn node npm; do
  command -v "$bin" >/dev/null 2>&1 || blocker "仍然找不到 $bin —— 后面的步骤都会失败"
done

# =============================================================================
# 2. npm 全局目录 + 编码 Agent
# =============================================================================
step "2/7 编码 Agent（claude / codex / opencode）"

NPM_PREFIX=""
if command -v npm >/dev/null 2>&1; then
  NPM_PREFIX="$(npm config get prefix 2>/dev/null || true)"
  # 默认 prefix 是 /usr，装全局包要 sudo，而且装出来的 bin 在 /usr/bin，
  # 与 HubPaths.npmGlobalBin()（$HOME/.npm-global/bin）对不上 —— 于是后端
  # 永远找不到已经装好的 Agent。所以统一挪到用户目录。
  WANT_PREFIX="$SYS_HOME/.npm-global"
  if [ "$NPM_PREFIX" != "$WANT_PREFIX" ]; then
    if [ "$MODE" = "install" ]; then
      npm config set prefix "$WANT_PREFIX" >/dev/null 2>&1
      NPM_PREFIX="$WANT_PREFIX"
      ok "npm prefix → $NPM_PREFIX"
    else
      warn "npm prefix 是 $NPM_PREFIX，建议改成 $WANT_PREFIX"
    fi
  else
    ok "npm prefix = $NPM_PREFIX"
  fi
  case ":$PATH:" in
    *":$NPM_PREFIX/bin:"*) ;;
    *) export PATH="$NPM_PREFIX/bin:$PATH"
       warn "PATH 里没有 $NPM_PREFIX/bin，本次已临时加入"
       dim "永久生效：echo 'export PATH=\"$NPM_PREFIX/bin:\$PATH\"' >> ~/.bashrc" ;;
  esac
fi

AGENT_BINS=(claude codex opencode)
AGENT_PKGS=(@anthropic-ai/claude-code @openai/codex opencode-ai)
AGENT_ACP=(claude-agent-acp codex-acp)       # ACP 适配器，Agent 跑任务必需
AGENT_ACP_PKGS=(@agentclientprotocol/claude-agent-acp @zed-industries/codex-acp)

missing_agents=()
for i in "${!AGENT_BINS[@]}"; do
  [ -x "$NPM_PREFIX/bin/${AGENT_BINS[$i]}" ] || missing_agents+=("${AGENT_PKGS[$i]}")
done
missing_acp=()
for i in "${!AGENT_ACP[@]}"; do
  [ -x "$NPM_PREFIX/bin/${AGENT_ACP[$i]}" ] || missing_acp+=("${AGENT_ACP_PKGS[$i]}")
done

if [ "$SKIP_AGENTS" = "1" ]; then
  info "已按参数跳过 Agent 安装"
elif [ ${#missing_agents[@]} -eq 0 ] && [ ${#missing_acp[@]} -eq 0 ]; then
  ok "三个 Agent 与 ACP 适配器都在"
  # 文件存在且可执行，不代表能跑起来。WSL 里 .npm-global/bin/claude 可能
  # 是指向 claude.exe（Windows 二进制）的符号链接 —— 权限位是 x，一执行就
  # 报 Exec format error，界面上表现为「Agent 装了但一直 ERROR」。
  for i in "${!AGENT_BINS[@]}"; do
    v="$(timeout 20 "$NPM_PREFIX/bin/${AGENT_BINS[$i]}" --version 2>&1 | head -1)"
    case "$v" in
      ""|*"Exec format"*|*"cannot execute"*|*"No such file"*|*"Permission denied"*)
        problem "${AGENT_BINS[$i]} 能执行但跑不起来（${v:-无输出}）—— 大概率是指向 Windows .exe 的链接"
        dim "重装成 Linux 版：npm i -g --force ${AGENT_PKGS[$i]}" ;;
      *) ok "${AGENT_BINS[$i]} $v" ;;
    esac
  done
else
  if [ "$MODE" = "install" ]; then
    for p in "${missing_agents[@]}" "${missing_acp[@]}"; do
      info "npm i -g $p ..."
      if npm i -g "$p" >/dev/null 2>&1; then ok "$p"; else
        problem "装不上 $p（网络或源的问题，可稍后手工 npm i -g $p）"
      fi
    done
  else
    warn "缺：${missing_agents[*]:-} ${missing_acp[*]:-}"
  fi
fi

# =============================================================================
# 3. deploy/.env
# =============================================================================
step "3/7 配置文件 deploy/.env"

ENV_FILE="$ROOT/deploy/.env"
randpw() { openssl rand -base64 24 2>/dev/null | tr -d '/+=' | head -c 24 || head -c 24 /dev/urandom | base64 | tr -d '/+=' | head -c 24; }

if [ -f "$ENV_FILE" ]; then
  ok "已存在，保留不动（不会覆盖你填过的密钥）"
else
  if [ "$MODE" = "check" ]; then
    blocker "缺少 deploy/.env"
  else
    info "从 .env.example 生成..."
    cp "$ROOT/deploy/.env.example" "$ENV_FILE"
    chmod 600 "$ENV_FILE"
    # 填随机密码。用 | 做分隔符，避开 base64 里的 / 与 +
    sed -i "s|^MYSQL_ROOT_PASSWORD=.*|MYSQL_ROOT_PASSWORD=$(randpw)|" "$ENV_FILE"
    sed -i "s|^MYSQL_PASSWORD=.*|MYSQL_PASSWORD=$(randpw)|" "$ENV_FILE"
    sed -i "s|^REDIS_PASSWORD=.*|REDIS_PASSWORD=$(randpw)|" "$ENV_FILE"
    sed -i "s|^HUB_GATEWAY_TOKEN=.*|HUB_GATEWAY_TOKEN=$(openssl rand -hex 16 2>/dev/null || head -c 16 /dev/urandom | od -An -tx1 | tr -d ' \n')|" "$ENV_FILE"
    sed -i "s|^JWT_SECRET=.*|JWT_SECRET=$(openssl rand -base64 48 2>/dev/null | tr -d '\n')|" "$ENV_FILE"
    ok "已生成 deploy/.env（密码已随机化，权限 600）"
  fi
fi

# ---------------------------------------------------------------------------
# 人格文件。
# 库里 hub_identity 的三条 *_path 指向 $HOME/ai-hub/identity/*.md，而这三个文件
# 不在 git 里 —— 如果没人建，小明第一次启动就是「能说话但不守任何规则」，
# 而且因为 appendFile 读不到只 warn，界面上完全看不出来。
# ---------------------------------------------------------------------------
IDENTITY_DIR="$AI_HUB_HOME_DIR/identity"
if [ "$MODE" = "install" ]; then
  mkdir -p "$IDENTITY_DIR"
  for f in profile.md personality.md rules.md; do
    if [ -f "$IDENTITY_DIR/$f" ]; then
      # 已有的绝不覆盖：用户改过的人格比模板重要
      ok "人格 $f 已存在（保留）"
    elif [ -f "$ROOT/deploy/identity/$f" ]; then
      cp "$ROOT/deploy/identity/$f" "$IDENTITY_DIR/$f"
      ok "人格 $f 已从模板创建"
    else
      problem "缺少人格模板 deploy/identity/$f"
    fi
  done
else
  missing_ident=0
  for f in profile.md personality.md rules.md; do
    [ -f "$IDENTITY_DIR/$f" ] || { problem "缺少人格文件 $IDENTITY_DIR/$f（小明会没有这段人格）"; missing_ident=1; }
  done
  [ "$missing_ident" = "0" ] && ok "三份人格文件都在"
fi

# 校验必填项
if [ -f "$ENV_FILE" ]; then
  # shellcheck disable=SC1090
  set -a; . "$ENV_FILE"; set +a

  if [ -z "${DEEPSEEK_API_KEY:-}" ] || [ "${DEEPSEEK_API_KEY:-}" = "sk-your-deepseek-key" ]; then
    blocker "DEEPSEEK_API_KEY 没填 —— 小明不会说话，Agent 也跑不了"
    dim "编辑 $ENV_FILE，把 DEEPSEEK_API_KEY 换成真实 key"
  else
    ok "DEEPSEEK_API_KEY 已填（${DEEPSEEK_API_KEY:0:7}…）"
  fi

  # 纯 Linux 上 RELAY 指向 127.0.0.1:3425 是必错的：那台机器没有 magpie
  if [ "$IS_WSL" = "0" ] && [ -n "${RELAY_ANTHROPIC_BASE_URL:-}" ]; then
    case "$RELAY_ANTHROPIC_BASE_URL" in
      *127.0.0.1:3425*|*localhost:3425*)
        blocker "RELAY_* 指向本机 3425（magpie 网关），但这台机器不是 WSL，没有那个网关"
        dim "把 RELAY_PROVIDER_KEY 改成 deepseek，BASE_URL 改成 https://api.deepseek.com/..."
        dim "直接照 .env.example 里「路线 B」那一段抄" ;;
    esac
  fi
fi

# =============================================================================
# 4. 数据存储（MySQL / Redis）
# =============================================================================
step "4/7 数据存储（MySQL 8 / Redis 7）"

STORAGE="none"
HAVE_DOCKER=0
if command -v docker >/dev/null 2>&1; then
  # Docker Desktop 没启动时 docker info 会**永久挂住**（不是超时），必须套 timeout
  if timeout 8 docker info >/dev/null 2>&1; then HAVE_DOCKER=1; else
    warn "有 docker 命令但守护进程没响应"
    [ "$IS_WSL" = "1" ] && dim "先在 Windows 启动 Docker Desktop，等图标变绿再重跑"
  fi
fi

if [ "$FORCE_NATIVE_DB" = "0" ] && [ "$HAVE_DOCKER" = "1" ]; then
  STORAGE="docker"
  ok "用 Docker（docker compose）"
else
  # 原生 MySQL/Redis：容器起不来时的退路，也适合不允许跑 Docker 的服务器
  if command -v mysqld >/dev/null 2>&1 || command -v mysql >/dev/null 2>&1; then
    STORAGE="native"; ok "用系统自带的 MySQL/Redis"
  elif command -v redis-server >/dev/null 2>&1; then
    STORAGE="native"; ok "用系统自带的 MySQL/Redis"
  else
    blocker "既没有可用的 Docker，也没有装 MySQL/Redis"
    dim "装 Docker：curl -fsSL https://get.docker.com | sudo sh"
    dim "或装原生：sudo apt install -y mysql-server redis-server"
  fi
fi

if [ "$MODE" = "install" ] && [ "$STORAGE" = "docker" ]; then
  if [ ! -f "$ENV_FILE" ]; then
    blocker "没有 .env，无法起容器（compose 里的密码变量是必填的）"
  else
    # DOCKER_CONFIG：Docker Desktop 的 credsStore 是 Windows helper，
    # Linux 侧的 docker CLI 调用它会报 exec format error。指向一个空目录即可。
    export DOCKER_CONFIG="${DOCKER_CONFIG:-$SYS_HOME/ai-hub/config/docker}"
    mkdir -p "$DOCKER_CONFIG"
    info "docker compose up -d ..."
    if ( cd deploy && docker compose --env-file .env up -d 2>&1 | tail -5 ); then
      ok "容器已启动"
    else
      problem "docker compose 失败（看 deploy/docker-compose.yml 的密码变量是否为空）"
    fi
    info "等待容器 healthy（最多 60s）..."
    for _ in $(seq 1 30); do
      n="$(docker ps --filter name=aihub-mysql --filter name=aihub-redis --format '{{.Status}}' 2>/dev/null | grep -c healthy || true)"
      [ "${n:-0}" -ge 2 ] && { ok "两个容器都 healthy"; break; }
      sleep 2
    done
    [ "${n:-0}" -ge 2 ] || problem "容器 60s 内没全 healthy（docker logs aihub-mysql）"
  fi
elif [ "$MODE" = "install" ] && [ "$STORAGE" = "native" ]; then
  info "原生模式：假设 MySQL/Redis 已在本机 3306/6379 运行"
  dim "需要在 .env 里把 DB_URL / REDIS_PORT 指向实际端口，并先建库："
  dim "  CREATE DATABASE ai_hub CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;"
  dim "  CREATE USER 'ai_hub'@'localhost' IDENTIFIED BY '<同 MYSQL_PASSWORD>';"
  dim "  GRANT ALL ON ai_hub.* TO 'ai_hub'@'localhost';"
fi

# 就绪判据必须是"收到真实字节"，不能是"端口能连上"。
# WSL 重启后端口代理 socket 会假活：nc -z 通过、docker ps 说 healthy，
# 但 recv 拿到 0 字节，MySQL 驱动报 "The driver has not received any packets"。
if [ "$MODE" = "install" ] && [ -f "$ENV_FILE" ] && [ "$STORAGE" != "none" ]; then
  DB_PORT_CHECK="${DB_PORT:-13306}"
  [ "$STORAGE" = "native" ] && DB_PORT_CHECK="${DB_PORT:-3306}"
  info "验证数据库真的能应答（端口 $DB_PORT_CHECK）..."
  ready=0
  for _ in $(seq 1 20); do
    hex="$(timeout 5 bash -c "exec 3<>/dev/tcp/127.0.0.1/$DB_PORT_CHECK && head -c 1 <&3" 2>/dev/null | od -An -tx1 | tr -d ' \n')"
    if [ -n "$hex" ]; then ready=1; break; fi
    sleep 2
  done
  if [ "$ready" = "1" ]; then ok "MySQL 有应答"; else
    problem "MySQL $DB_PORT_CHECK 端口连得上但不说话（WSL 端口代理假活，docker restart aihub-mysql 通常能修好）"
  fi
fi

# =============================================================================
# 5. 构建
# =============================================================================
step "5/7 构建"

JAR="hub-server/target/hub-server-0.1.0-SNAPSHOT.jar"

if [ "$MODE" = "install" ]; then
  BUILD_LOG="$(mktemp)"
  info "mvn -DskipTests package（首次约 2–5 分钟，要下载依赖）..."
  if mvn -q -DskipTests package >"$BUILD_LOG" 2>&1; then
    ok "后端已构建（$(du -h "$JAR" 2>/dev/null | cut -f1)）"
  else
    blocker "后端构建失败"
    dim "错误摘要："
    grep -E '\[ERROR\]|BUILD FAILURE' "$BUILD_LOG" | head -8 | while IFS= read -r line; do dim "$line"; done
  fi
  rm -f "$BUILD_LOG"
else
  [ -f "$JAR" ] && ok "jar 已存在" || warn "jar 不存在，需要 mvn -DskipTests package"
fi

if [ "$SKIP_FRONTEND" = "0" ]; then
  if [ "$MODE" = "install" ]; then
    info "前端依赖安装（npm ci，首次约 1–2 分钟）..."
    if [ ! -d frontend/node_modules ]; then
      if ( cd frontend && npm ci --no-audit --no-fund >/dev/null 2>&1 ); then ok "依赖已装"
      else problem "npm ci 失败 —— 试 cd frontend && npm install"
      fi
    else
      ok "依赖已存在"
    fi
    info "前端构建（npm run build）..."
    if ( cd frontend && npm run build >/dev/null 2>&1 ); then
      ok "前端已构建 → frontend/dist"
    else
      problem "前端构建失败（cd frontend && npm run build 看具体报错）"
    fi
  fi
else
  info "已按参数跳过前端构建（后端 API 仍可用）"
fi

# =============================================================================
# 6. 启动
# =============================================================================
step "6/7 启动服务"

if [ "$MODE" = "install" ] && [ ${#BLOCKERS[@]} -eq 0 ]; then
  if command -v systemctl >/dev/null 2>&1 && [ "$(ps -p 1 -o comm= 2>/dev/null)" = "systemd" ]; then
    info "注册 systemd 用户服务（开机自启）..."
    if bash "$ROOT/deploy/install-service.sh" >/dev/null 2>&1; then
      ok "服务已注册"
      export XDG_RUNTIME_DIR="/run/user/$(id -u)"
      systemctl --user start aihub-hub >/dev/null 2>&1
      [ "$SKIP_FRONTEND" = "0" ] && systemctl --user start aihub-frontend >/dev/null 2>&1
      ok "已启动"
    else
      problem "install-service.sh 失败（可能是 PID 1 不是 systemd）"
      dim "WSL 需要在 /etc/wsl.conf 写 [boot] systemd=true 然后 wsl --shutdown"
    fi
  else
    warn "没有 systemd，改为直接后台启动（重启后需要重新执行本脚本）"
    bash "$ROOT/deploy/start.sh" all || problem "start.sh 失败（看 ~/ai-hub/runtime/hub.log）"
  fi
fi

# =============================================================================
# 7. 验收
# =============================================================================
step "7/7 验收"

PORT_CHECK="${HUB_PORT:-18080}"

# 体检模式下也要看实际运行状态，否则「体检通过」等于什么都没验证。
if [ "$MODE" = "check" ]; then
  if curl -s -m 3 -o /dev/null "http://127.0.0.1:${PORT_CHECK}/api/health" 2>/dev/null; then
    HEALTH="$(curl -s -m 5 "http://127.0.0.1:${PORT_CHECK}/api/health" 2>/dev/null)"
    printf '%s' "$HEALTH" | grep -q '"database":"UP"' \
      && ok "后端在跑，数据库连通" \
      || problem "后端在跑但数据库不通：$HEALTH"
  else
    warn "后端没在跑（这是体检，不负责启动）"
    dim "启动：bash deploy/start.sh all"
  fi
  if curl -s -m 3 -o /dev/null "http://127.0.0.1:15173/" 2>/dev/null; then
    ok "前端 dev server 在跑"
  else
    warn "前端没在跑（只用 API 的话不影响）"
  fi
fi

if [ "$MODE" = "install" ] && [ ${#BLOCKERS[@]} -eq 0 ]; then
  info "等待后端就绪（最多 120s，首次启动要跑 25 个 Flyway 迁移）..."
  up=0
  for _ in $(seq 1 60); do
    if curl -s -m 2 -o /dev/null "http://127.0.0.1:${PORT_CHECK}/api/health" 2>/dev/null; then up=1; break; fi
    sleep 2
  done
  if [ "$up" = "1" ]; then
    HEALTH="$(curl -s -m 5 "http://127.0.0.1:${PORT_CHECK}/api/health" 2>/dev/null)"
    printf '%s' "$HEALTH" | grep -q '"database":"UP"' \
      && ok "后端存活且数据库连通" \
      || problem "后端起来了但数据库不通：$HEALTH"
  else
    blocker "后端 120s 内没起来"
    dim "看日志：tail -50 $SYS_HOME/ai-hub/runtime/hub.log"
    dim "或：journalctl --user -u aihub-hub -n 50"
  fi

  if command -v systemctl >/dev/null 2>&1 && [ "$(ps -p 1 -o comm= 2>/dev/null)" = "systemd" ]; then
    export XDG_RUNTIME_DIR="/run/user/$(id -u)"
    for svc in aihub-hub aihub-frontend; do
      if systemctl --user is-active --quiet "$svc" 2>/dev/null; then ok "$svc 运行中"; else
        [ "$svc" = "aihub-frontend" ] && [ "$SKIP_FRONTEND" = "1" ] && continue
        warn "$svc 不是 active"
      fi
    done
  fi
fi

# =============================================================================
# 汇总
# =============================================================================
echo
if [ "$MODE" = "check" ]; then COMPLETE_TITLE="体检通过（什么都没改）"; else COMPLETE_TITLE="部署完成"; fi
if [ ${#BLOCKERS[@]} -gt 0 ]; then
  printf "%s━━━ 部署未完成 ━━━%s\n" "$C_BAD" "$C_OFF"
  for b in "${BLOCKERS[@]}"; do printf "  %s✗%s %s\n" "$C_BAD" "$C_OFF" "$b"; done
  [ ${#PROBLEMS[@]} -gt 0 ] && { echo "  另有提醒："; for p in "${PROBLEMS[@]}"; do printf "    · %s\n" "$p"; done; }
  echo
  echo "  修好后重跑：bash deploy/install.sh"
  exit 1
fi

printf "%s━━━ %s ━━━%s\n" "$C_OK" "$COMPLETE_TITLE" "$C_OFF"
cat <<EOF

  管理后台   http://127.0.0.1:15173
  后端 API   http://127.0.0.1:${PORT_CHECK}
  初始账号   admin / admin123   ← 首次登录后请立刻改密码

  体检       bash deploy/status.sh             （或网页里「系统自检」页）
  停止       bash deploy/stop.sh
  日志       journalctl --user -u aihub-hub -f

EOF

if [ ${#PROBLEMS[@]} -gt 0 ]; then
  printf "%s可以跑，但有几处要你确认：%s\n" "$C_WARN" "$C_OFF"
  for p in "${PROBLEMS[@]}"; do printf "  %s!%s %s\n" "$C_WARN" "$C_OFF" "$p"; done
  echo
fi

cat <<EOF
${C_DIM}下一步（都要在网页里点，脚本不替你决定）：${C_OFF}
  1. 「项目中心」把要 AI 干活的项目登记进去（本地路径必须是这台机器上真实存在的 git 仓库）
  2. 「模型与密钥」确认小明用的模型在可用列表里
  3. 「Agent 管理」点「重新发现」，三个 Agent 都应为 ONLINE
     若显示 NOT_INSTALLED：先看 backend 启动日志里有没有「路径自愈」那行
  4. 「微信连接」扫码登录（只用网页的话跳过）

${C_DIM}换机器时唯一需要重做的：第 1 步的项目路径（库里的项目路径是绝对路径，不会自动搬）。${C_OFF}
EOF
