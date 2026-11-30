#!/usr/bin/env bash
# ============================================================
# 智美相机 · 一键上传 GitHub（P0 续传脚本）
# ------------------------------------------------------------
# 用法：
#   bash tools/push-github.sh <你的Token>
#   bash tools/push-github.sh <你的Token> 仓库名 可见性
#
# 参数：
#   $1  GitHub Token（必填，需 repo 权限，形如 ghp_xxxxxx）
#   $2  仓库名（选填，默认 zhimei-camera）
#   $3  可见性（选填，private / public，默认 private）
#
# 示例：
#   bash tools/push-github.sh ghp_abc123
#   bash tools/push-github.sh ghp_abc123 zhimei-camera public
#
# 前置条件（本机均已验证通过）：
#   1. 瓦特 Toolkit 已开启（否则 github.com 被校园网 SNI 封锁）
#   2. git 已配置证书豁免：
#        git config --global http.sslBackend schannel
#        git config --global http.schannelCheckRevoke false
#   本脚本会自动检查并补齐这两条配置。
# ============================================================

set -uo pipefail

# ---------- 0. 基础路径修复 ----------
# 本机 bash 的 PATH 不完整，需手动补齐 coreutils
export PATH="/usr/bin:/bin:/usr/local/bin:$PATH"

GH="/c/Users/<用户名>/AppData/Local/Programs/GitHubCLI/gh.exe"
PROJECT_DIR="/c/Users/<用户名>/Desktop/智美相机"

TOKEN="${1:-}"
REPO_NAME="${2:-zhimei-camera}"
VISIBILITY="${3:-private}"

log_info()  { echo "[信息] $*"; }
log_step()  { echo ""; echo "===== $* ====="; }
log_ok()    { echo "[成功] $*"; }
log_warn()  { echo "[警告] $*"; }
log_error() { echo "[错误] $*" >&2; }

# ---------- 1. 入口校验 ----------
log_step "步骤 1/6：校验输入与环境"

if [ -z "$TOKEN" ]; then
  log_error "未提供 Token。用法：bash tools/push-github.sh <你的Token> [仓库名] [可见性]"
  exit 1
fi

case "$TOKEN" in
  ghp_*|github_pat_*) : ;;
  *)
    log_warn "Token 通常以 ghp_ 或 github_pat_ 开头，当前值前缀异常，仍会尝试。"
    ;;
esac

if [ ! -x "$GH" ]; then
  log_error "找不到 gh 命令：$GH"
  exit 1
fi
log_info "gh 版本：$("$GH" --version 2>/dev/null | head -1)"

if [ ! -d "$PROJECT_DIR/.git" ]; then
  log_error "目标目录不是 git 仓库：$PROJECT_DIR"
  exit 1
fi
cd "$PROJECT_DIR" || exit 1
log_info "工作目录：$PROJECT_DIR"

if [ "$VISIBILITY" != "private" ] && [ "$VISIBILITY" != "public" ]; then
  log_error "可见性只支持 private 或 public，当前为：$VISIBILITY"
  exit 1
fi

# ---------- 2. 清除 WorkBuddy 注入的代理 ----------
# 该代理会拦死 github.com（CONNECT 返回 502），必须清掉
log_step "步骤 2/6：清理代理环境变量"
unset http_proxy https_proxy HTTP_PROXY HTTPS_PROXY ALL_PROXY all_proxy 2>/dev/null || true
log_ok "已清除 http_proxy / https_proxy（避免被宿主代理拦截 github.com）"

# ---------- 3. 补齐 git 证书配置 ----------
log_step "步骤 3/6：检查 git 证书配置"
git config --global http.sslBackend schannel
git config --global http.schannelCheckRevoke false
log_ok "http.sslBackend          = $(git config --global --get http.sslBackend)"
log_ok "http.schannelCheckRevoke = $(git config --global --get http.schannelCheckRevoke)"

# ---------- 4. 网络连通性预检 ----------
log_step "步骤 4/6：预检 GitHub 连通性"
if GIT_TERMINAL_PROMPT=0 timeout 30 git ls-remote https://github.com/git/git.git HEAD >/dev/null 2>&1; then
  log_ok "HTTPS 通道可达 github.com"
else
  log_error "无法连接 github.com。请确认【瓦特 Toolkit 已开启】后重试。"
  exit 1
fi

# ---------- 5. 登录并创建仓库 ----------
log_step "步骤 5/6：登录 GitHub 并创建仓库"

if ! printf '%s' "$TOKEN" | "$GH" auth login --hostname github.com --git-protocol https --with-token 2>/dev/null; then
  log_error "Token 登录失败：Token 可能已失效、被撤销，或权限不足（需 repo 权限）。"
  exit 1
fi
log_ok "Token 登录成功"

USERNAME="$("$GH" api user --jq .login 2>/dev/null)"
if [ -z "$USERNAME" ]; then
  log_error "无法获取 GitHub 用户名，Token 可能无效。"
  exit 1
fi
log_info "GitHub 账号：$USERNAME"

FULL_REPO="$USERNAME/$REPO_NAME"
log_info "目标仓库：$FULL_REPO（$VISIBILITY）"

if "$GH" repo view "$FULL_REPO" >/dev/null 2>&1; then
  log_warn "仓库 $FULL_REPO 已存在，跳过创建，改为直接推送。"
  git remote remove origin 2>/dev/null || true
  git remote add origin "https://github.com/$FULL_REPO.git"
  log_ok "已设置 remote origin"
else
  log_info "仓库不存在，开始创建..."
  if "$GH" repo create "$FULL_REPO" --"$VISIBILITY" \
        --description "智美相机 · Android 摄影辅助 App（Kotlin + CameraX + TensorFlow Lite）" \
        --source=. --remote=origin 2>&1 | tail -3; then
    log_ok "仓库创建成功，remote origin 已设置"
  else
    log_error "仓库创建失败。"
    exit 1
  fi
fi

# 让 git 复用 gh 的凭据，避免把 Token 明文写进 .git/config
"$GH" auth setup-git >/dev/null 2>&1 && log_ok "已配置 git 凭据助手（Token 不落盘到仓库配置）"

# ---------- 6. 推送并校验 ----------
log_step "步骤 6/6：推送提交"

BRANCH="$(git rev-parse --abbrev-ref HEAD)"
LOCAL_HEAD="$(git rev-parse HEAD)"
log_info "当前分支：$BRANCH"
log_info "本地 HEAD：$LOCAL_HEAD"
log_info "待推送提交："
git log --oneline -10 | sed 's/^/    /'

if ! git push -u origin "$BRANCH" 2>&1 | tail -5; then
  log_error "推送失败。若提示认证问题，请检查 Token 是否具备 repo 权限。"
  exit 1
fi
log_ok "推送完成"

REMOTE_HEAD="$(git ls-remote origin "refs/heads/$BRANCH" 2>/dev/null | cut -f1)"
log_info "远端 HEAD：$REMOTE_HEAD"

echo ""
if [ "$LOCAL_HEAD" = "$REMOTE_HEAD" ]; then
  log_ok "校验通过：远端与本地完全一致 ✅"
  echo ""
  echo "仓库地址：https://github.com/$FULL_REPO"
  echo ""
  echo "【下一步提醒】建议回到 GitHub 设置页，把刚才的 Token 删除："
  echo "  https://github.com/settings/tokens"
else
  log_error "校验不一致！本地 $LOCAL_HEAD / 远端 $REMOTE_HEAD，请人工确认。"
  exit 1
fi
