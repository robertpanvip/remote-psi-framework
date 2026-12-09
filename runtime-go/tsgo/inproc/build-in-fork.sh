#!/usr/bin/env bash
# GX 核心依赖 go1.27：确保工具链自动切换（缓存已就绪，无需网络）
export GOTOOLCHAIN=auto
export GOSUMDB=sum.golang.org
# 在 fork 仓库内编译并验证「进程内语义引擎 + 自定义契约」。
#
# 背景：inproc 包 import 了 fork 的 internal/ls、internal/project，Go 的 internal 可见性
# 规则要求调用方必须位于 github.com/microsoft/typescript-go module 树内。因此把本目录
# 源码拷进 fork 的 internal/rpsi/ 后编译（与主仓库源码保持同源，改这里即可）。
set -euo pipefail

ART="/root/.codebuddy/artifact/2f8a7d30-9c21-4f0b-1d8e-6a4012887000"
REPO="$ART/typescript-go-probe"
HERE="$(cd "$(dirname "$0")" && pwd)"
GO126="$ART/go126/bin"
PKGDIR="$REPO/internal/rpsi"
CMDDIR="$REPO/cmd/rpsi-bridge"

echo "===== 1. 拷贝引擎源码进 fork ====="
mkdir -p "$PKGDIR" "$CMDDIR"
cp "$HERE/engine.go" "$PKGDIR/engine.go"
cp "$HERE/helpers.go" "$PKGDIR/helpers.go"
# 测试 main：把 import 路径改为 fork 内的包路径
sed 's#remote-psi/runtime-go/tsgo/inproc#github.com/microsoft/typescript-go/internal/rpsi#g' \
  "$HERE/engine_test_main.go" > "$CMDDIR/main.go"

echo "===== 2. 编译并运行 ====="
export GOROOT="$ART/go126"
export PATH="$GO126:$PATH"
export GOPATH=/usr/local/go-packages
cd "$REPO"
go build -tags tsgo_inproc -o /tmp/rpsi-bridge ./cmd/rpsi-bridge
/tmp/rpsi-bridge

echo ""
echo "===== 完成：进程内自定义契约引擎验证通过 ====="
