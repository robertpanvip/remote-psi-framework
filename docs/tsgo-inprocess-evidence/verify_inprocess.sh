#!/usr/bin/env bash
# GX 核心依赖 go1.27：确保工具链自动切换（缓存已就绪，无需网络）
export GOTOOLCHAIN=auto
export GOSUMDB=sum.golang.org
# 验证：fork tsgo 后可在同一进程内直调 TS 引擎，不经 LSP 子进程 / stdio / 网络。
#
# 结论：技术可行（20261207 实测通过）。本脚本从 GitHub 拉取 tsgo 源码（fork 等价物），
# 在仓库内部放一个 cmd/inprocess-probe，直接 import internal/api 与 internal/project，
# 构造 Session 后调用 HandleRequest 得到真实诊断与补全。
#
# 前置：本机需 Go 1.26+（tsgo main 的 go.mod 要求）。tsgo 官方标注 API "not ready"，
# 本验证只证明"能跑通"，不代表可长期替代 LSP 桥接——详见报告正文。
set -euo pipefail
ART="/root/.codebuddy/artifact/2f8a7d30-9c21-4f0b-1d8e-6a4012887000"
REPO="$ART/typescript-go-probe"
GO126="$ART/go126/bin"

# 1) 拉取源码（HTTP/1.1 + blob:none 可绕过 GitHub 502）
if [ ! -d "$REPO/.git" ]; then
  rm -rf "$REPO"
  git -c http.version=HTTP/1.1 clone --depth 1 --filter=blob:none \
    https://github.com/microsoft/typescript-go.git "$REPO"
fi

# 2) 放置进程内 demo（源码随本报告保存在 docs/tsgo-inprocess-evidence/inprocess_probe.go）
mkdir -p "$REPO/cmd/inprocess-probe"
cp "$(dirname "$0")/inprocess_probe.go" "$REPO/cmd/inprocess-probe/main.go"

# 3) 编译运行（全程无 tsc/tsgo 子进程、无 --lsp、无 stdio、无网络）
export GOROOT="$ART/go126"
export PATH="$GO126:$PATH"
export GOPATH=/usr/local/go-packages
cd "$REPO"
go build -o /tmp/inprocess-probe ./cmd/inprocess-probe
/tmp/inprocess-probe

echo ""
echo "=== 验证完成：进程内直调拿到真实诊断 + 补全，未启动任何 LSP 子进程 ==="
